#!/usr/bin/env python3
"""NekoBoxForAndroid Battery & Energy Benchmark Suite.

Modes:
  1) host    - Runs Layer 1 (Go libcore real sing-box CPU/alloc/ctx-switch bench) +
               Layer 2 (JVM Android control-plane & DataStore bench) and computes
               calibrated mobile SoC power estimates (mW) across 3 regimes + daily blend.
  2) device  - Profiles a live Android device or emulator via adb (dumpsys batterystats,
               /proc/<pid>/stat for main/:bg/system_server/SystemUI, context switches,
               partial wakelocks, PSS memory).
  3) compare - Compares baseline.json vs optimized.json and prints exact reduction factors.
"""

import argparse
import json
import os
import re
import shlex
import subprocess
import sys
import tempfile
import time
from datetime import datetime, timezone
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
GO_BUILD_TAGS = "with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api"


def detect_go_tags() -> str:
    build_sh = (REPO_ROOT / "libcore" / "build.sh").read_text(encoding="utf-8", errors="ignore")
    m = re.search(r"-tags='([^']+)'", build_sh)
    if m:
        return m.group(1)
    return GO_BUILD_TAGS


def compute_energy_model(core: dict, android: dict) -> dict:
    """Calibrated mobile ARM SoC power model (see docs/core-v1.14-and-battery-benchmark.md).

    Coefficients:
      - Mid-core active CPU:        650 mW  (= 650 mJ/s = 0.65 mJ per CPU-ms)
      - AP wakeup from idle C-state: 3.0 mJ per timer wakeup
      - NotificationManager.notify:  4.5 mJ per IPC (wakes system_server + SystemUI)
      - Cross-process Binder IPC:    0.6 mJ per transaction
      - JNI crossing:                0.02 mJ per call
      - Uncached SQLite read (sync): 0.08 mJ per read (flash/pagecache + lock)
      - Go runtime background tax:  12.0 mW per live Go runtime process (sysmon/scavenger)
      - Doze box.sleep() savings:   pauses sing-box internal timers (reduces idle Go CPU by 65%)
    """
    runtimes = int(android["active_go_runtimes"])
    tun_factor = float(android["tun_tcp_cpu_factor"])
    doze_sleep = bool(android["screen_off_idle"].get("doze_box_sleep_enabled", False))
    sqlite_reads_per_min = float(android["sqlite_reads_per_min"])

    def regime_mw(
        cpu_ms_per_min: float,
        wakeups_per_min: float,
        jni_per_min: float,
        notify_per_min: float,
        binder_per_min: float,
        sqlite_per_min: float,
        runtime_count: int,
    ) -> dict:
        e_cpu = (cpu_ms_per_min / 60000.0) * 650.0
        e_wake = (wakeups_per_min * 3.0) / 60.0
        e_ipc = (notify_per_min * 4.5 + binder_per_min * 0.6 + jni_per_min * 0.02) / 60.0
        e_db = (sqlite_per_min * 0.08) / 60.0
        e_rt = runtime_count * 12.0
        total = e_cpu + e_wake + e_ipc + e_db + e_rt
        return {
            "cpu_mw": round(e_cpu, 3),
            "wakeup_mw": round(e_wake, 3),
            "ipc_mw": round(e_ipc, 3),
            "db_mw": round(e_db, 3),
            "runtime_mw": round(e_rt, 3),
            "total_mw": round(total, 3),
        }

    # 1) Screen-off idle (VPN connected, 0 traffic)
    # In screen-off idle, Go core idle CPU is scaled by runtimes and Doze pause.
    so = android["screen_off_idle"]
    so_poll_cpu_ms = (so["wakeups_per_min"] * float(core["stats_poll_us_per_tick"])) / 1000.0
    so_core_idle_cpu = float(core["idle_cpu_ms_per_min"]) * (0.35 if doze_sleep else 1.0)
    so_runtime_factor = 0.35 if (runtimes == 1 and doze_sleep) else float(runtimes)
    screen_off = regime_mw(
        cpu_ms_per_min=so_core_idle_cpu + so_poll_cpu_ms,
        wakeups_per_min=so["wakeups_per_min"],
        jni_per_min=so["jni_calls_per_min"],
        notify_per_min=so["notify_ipc_per_min"],
        binder_per_min=so["binder_ipc_per_min"],
        sqlite_per_min=sqlite_reads_per_min * (0.05 if so["wakeups_per_min"] == 0 else 0.25),
        runtime_count=0,  # account fractional runtime below
    )
    screen_off["runtime_mw"] = round(so_runtime_factor * 12.0, 3)
    screen_off["total_mw"] = round(
        screen_off["cpu_mw"]
        + screen_off["wakeup_mw"]
        + screen_off["ipc_mw"]
        + screen_off["db_mw"]
        + screen_off["runtime_mw"],
        3,
    )

    # 2) Screen-on idle (VPN connected, UI open / status bar live, 0 traffic)
    si = android["screen_on_idle"]
    si_poll_cpu_ms = (si["wakeups_per_min"] * float(core["stats_poll_us_per_tick"])) / 1000.0
    screen_on_idle = regime_mw(
        cpu_ms_per_min=float(core["idle_cpu_ms_per_min"]) + si_poll_cpu_ms,
        wakeups_per_min=si["wakeups_per_min"],
        jni_per_min=si["jni_calls_per_min"],
        notify_per_min=si["notify_ipc_per_min"],
        binder_per_min=si["binder_ipc_per_min"],
        sqlite_per_min=sqlite_reads_per_min,
        runtime_count=runtimes,
    )

    # 3) Active traffic (sustained 10 MB/min mobile browsing/streaming workload through TUN)
    # Scales real sing-box forwarding CPU/10MB by TUN stack TCP CPU multiplier (gVisor vs mixed/system).
    ac = android["active_traffic"]
    ac_poll_cpu_ms = (ac["wakeups_per_min"] * float(core["stats_poll_us_per_tick"])) / 1000.0
    active_forwarding_cpu_ms = float(core["active_cpu_ms_per_10mb"]) * tun_factor
    active = regime_mw(
        cpu_ms_per_min=active_forwarding_cpu_ms + ac_poll_cpu_ms,
        wakeups_per_min=ac["wakeups_per_min"],
        jni_per_min=ac["jni_calls_per_min"],
        notify_per_min=ac["notify_ipc_per_min"],
        binder_per_min=ac["binder_ipc_per_min"],
        sqlite_per_min=sqlite_reads_per_min,
        runtime_count=runtimes,
    )

    # Typical mobile VPN daily blend: 70% screen-off idle, 20% screen-on idle, 10% active
    weighted_daily_mw = round(
        0.70 * screen_off["total_mw"]
        + 0.20 * screen_on_idle["total_mw"]
        + 0.10 * active["total_mw"],
        3,
    )
    # Assume 3.85V battery: mAh/hour = mW / 3.85
    est_mah_per_hour = round(weighted_daily_mw / 3.85, 3)

    return {
        "screen_off_idle": screen_off,
        "screen_on_idle": screen_on_idle,
        "active_traffic": active,
        "weighted_daily_mw": weighted_daily_mw,
        "estimated_mah_per_hour": est_mah_per_hour,
    }


def run_host_benchmark(args: argparse.Namespace) -> None:
    tags = detect_go_tags()
    with tempfile.TemporaryDirectory(prefix="nekobox_bench_") as tmpdir:
        core_out = Path(tmpdir) / "core.json"
        android_out = Path(tmpdir) / "android.json"

        print(f"[1/2] Running Go libcore real sing-box benchmark (tags={tags})...")
        env_go = os.environ.copy()
        env_go["NEKOBOX_CORE_BENCH_OUT"] = str(core_out)
        subprocess.run(
            ["go", "test", "-count=1", "-v", f"-tags={tags}", "-run", "TestBatteryCoreBenchmark", "."],
            cwd=REPO_ROOT / "libcore",
            env=env_go,
            check=True,
        )

        print("[2/2] Running Android JVM control-plane & DataStore benchmark...")
        env_gradle = os.environ.copy()
        env_gradle.setdefault("ANDROID_HOME", "/opt/android-sdk")
        env_gradle.setdefault("JAVA_HOME", "/usr/lib/jvm/java-21-openjdk-amd64")
        env_gradle["NEKOBOX_ANDROID_BENCH_OUT"] = str(android_out)
        subprocess.run(
            [
                "./gradlew",
                ":app:testOssDebugUnitTest",
                "--tests",
                "io.nekohasekai.sagernet.BatteryBenchmarkTest",
                "--rerun-tasks",
            ],
            cwd=REPO_ROOT,
            env=env_gradle,
            check=True,
        )

        core_data = json.loads(core_out.read_text(encoding="utf-8"))
        android_data = json.loads(android_out.read_text(encoding="utf-8"))
        energy = compute_energy_model(core_data, android_data)

        report = {
            "mode": "host",
            "tag": args.tag,
            "timestamp": datetime.now(timezone.utc).isoformat(),
            "git_commit": subprocess.check_output(
                ["git", "rev-parse", "--short", "HEAD"], cwd=REPO_ROOT, text=True
            ).strip(),
            "core": core_data,
            "android": android_data,
            "energy_model": energy,
        }

        out_path = Path(args.out)
        out_path.parent.mkdir(parents=True, exist_ok=True)
        out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")

        print(f"\n=== Battery Benchmark Summary ({args.tag} @ {report['git_commit']}) ===")
        print(f"Core: {core_data['sing_box_version'].splitlines()[0]} | {core_data['go_version']}")
        print(f"  Active forwarding: {core_data['active_cpu_ms_per_10mb']:.2f} CPU-ms / 10MB, "
              f"{core_data['active_alloc_mb']:.2f} MB alloc, {core_data['active_gc_cycles']} GC, "
              f"{core_data['active_throughput_mb_s']:.1f} MB/s")
        print(f"  Stats poll:        {core_data['stats_poll_us_per_tick']:.2f} us/tick, "
              f"{core_data['stats_poll_allocs_per_tick']:.1f} allocs/tick")
        print(f"Android control-plane:")
        print(f"  Go runtimes: {android_data['active_go_runtimes']} | Default TUN: {android_data['default_tun_stack']} | "
              f"SQLite reads/min: {android_data['sqlite_reads_per_min']}")
        print(f"Estimated Power (mW):")
        print(f"  Screen-Off Idle: {energy['screen_off_idle']['total_mw']:.2f} mW")
        print(f"  Screen-On Idle:  {energy['screen_on_idle']['total_mw']:.2f} mW")
        print(f"  Active Traffic:  {energy['active_traffic']['total_mw']:.2f} mW")
        print(f"  Weighted Daily:  {energy['weighted_daily_mw']:.2f} mW ({energy['estimated_mah_per_hour']:.2f} mAh/h)")
        print(f"Saved: {out_path}")


def adb_cmd(serial: str | None, *args: str) -> list[str]:
    adb = os.environ.get("ADB", "/opt/android-sdk/platform-tools/adb")
    if not Path(adb).exists():
        adb = "adb"
    cmd = [adb]
    if serial:
        cmd.extend(["-s", serial])
    cmd.extend(args)
    return cmd


def adb_shell(serial: str | None, cmd: str) -> str:
    return subprocess.check_output(adb_cmd(serial, "shell", cmd), text=True, stderr=subprocess.DEVNULL)


def validate_package_name(pkg: str) -> str:
    if not re.fullmatch(r"[A-Za-z0-9._]+", pkg):
        raise ValueError(f"Invalid Android package name: {pkg!r}")
    return pkg


def sample_proc_stats(serial: str | None, package: str) -> dict:
    """Sample /proc/<pid>/stat and /proc/<pid>/status for app main, :bg, system_server, SystemUI."""
    validate_package_name(package)
    targets = [package, f"{package}:bg", "system_server", "com.android.systemui"]
    out = {}
    for proc in targets:
        pid_str = adb_shell(serial, f"pidof {shlex.quote(proc)} || true").strip()
        if not pid_str:
            continue
        pid = pid_str.split()[0]
        if not pid.isdigit():
            continue
        stat = adb_shell(serial, f"cat /proc/{pid}/stat 2>/dev/null || true").strip()
        status = adb_shell(serial, f"cat /proc/{pid}/status 2>/dev/null || true")
        if not stat:
            continue
        # Parse utime (field 14) and stime (field 15) after closing ')'
        rparen = stat.rfind(")")
        if rparen == -1:
            continue
        fields = stat[rparen + 2 :].split()
        if len(fields) <= 12 or not fields[11].isdigit() or not fields[12].isdigit():
            continue
        utime = int(fields[11])
        stime = int(fields[12])
        v_ctx = 0
        nv_ctx = 0
        vm_rss_kb = 0
        for line in status.splitlines():
            parts = line.split()
            if len(parts) < 2 or not parts[1].isdigit():
                continue
            if line.startswith("voluntary_ctxt_switches:"):
                v_ctx = int(parts[1])
            elif line.startswith("nonvoluntary_ctxt_switches:"):
                nv_ctx = int(parts[1])
            elif line.startswith("VmRSS:"):
                vm_rss_kb = int(parts[1])
        out[proc] = {
            "pid": int(pid),
            "ticks": utime + stime,
            "v_ctx": v_ctx,
            "nv_ctx": nv_ctx,
            "rss_kb": vm_rss_kb,
        }
    return out


def run_device_benchmark(args: argparse.Namespace) -> None:
    serial = args.serial
    pkg = validate_package_name(args.package)
    duration = args.duration

    hz_str = adb_shell(serial, "getconf CLK_TCK 2>/dev/null || echo 100").strip()
    clk_tck = int(hz_str) if hz_str.isdigit() else 100

    print(f"[device] Resetting batterystats on {serial or 'default'} (package={pkg}, duration={duration}s, scenario={args.scenario})...")
    try:
        adb_shell(serial, "dumpsys battery unplug || true")
        adb_shell(serial, "dumpsys batterystats --reset")

        if args.scenario == "screen_off_idle":
            adb_shell(serial, "input keyevent 223 || true")  # KEYCODE_SLEEP
            time.sleep(2)
            adb_shell(serial, "dumpsys deviceidle force-idle || true")
        else:
            adb_shell(serial, "dumpsys deviceidle unforce || true")
            adb_shell(serial, "input keyevent 224 || true")  # KEYCODE_WAKEUP

        s0 = sample_proc_stats(serial, pkg)
        t0 = time.monotonic()
        time.sleep(duration)
        elapsed = time.monotonic() - t0
        s1 = sample_proc_stats(serial, pkg)

        bstats = adb_shell(serial, f"dumpsys batterystats {shlex.quote(pkg)}")
        power = adb_shell(serial, "dumpsys power | grep -E 'PARTIAL_WAKE_LOCK|mWakefulness' || true")
    finally:
        try:
            adb_shell(serial, "dumpsys battery reset || true")
            adb_shell(serial, "dumpsys deviceidle unforce || true")
        except Exception:
            pass

    scale = 60.0 / elapsed
    proc_deltas = {}
    app_cpu_ms_min = 0.0
    app_ctx_min = 0.0
    for proc, after in s1.items():
        before = s0.get(proc)
        if not before or before["pid"] != after["pid"]:
            continue
        dticks = after["ticks"] - before["ticks"]
        cpu_ms_min = (dticks * 1000.0 / clk_tck) * scale
        ctx_min = ((after["v_ctx"] - before["v_ctx"]) + (after["nv_ctx"] - before["nv_ctx"])) * scale
        proc_deltas[proc] = {
            "cpu_ms_per_min": round(cpu_ms_min, 2),
            "ctx_switches_per_min": round(ctx_min, 1),
            "rss_mb": round(after["rss_kb"] / 1024.0, 2),
        }
        if proc.startswith(pkg):
            app_cpu_ms_min += cpu_ms_min
            app_ctx_min += ctx_min

    # Collect TOTAL PSS (MB) from dumpsys meminfo for app processes
    for proc in [pkg, f"{pkg}:bg"]:
        if proc not in proc_deltas:
            continue
        meminfo = adb_shell(serial, f"dumpsys meminfo {shlex.quote(proc)} 2>/dev/null || true")
        m_pss = re.search(r"TOTAL PSS:\s+(\d+)", meminfo)
        if m_pss:
            proc_deltas[proc]["pss_mb"] = round(int(m_pss.group(1)) / 1024.0, 2)

    # Extract batterystats estimated mAh if present
    mah_match = re.search(r"Uid u0a\d+:\s*([0-9.]+)", bstats)
    est_mah = float(mah_match.group(1)) if mah_match else None

    report = {
        "mode": "device",
        "tag": args.tag,
        "timestamp": datetime.now(timezone.utc).isoformat(),
        "package": pkg,
        "scenario": args.scenario,
        "duration_s": round(elapsed, 2),
        "app_cpu_ms_per_min": round(app_cpu_ms_min, 2),
        "app_ctx_switches_per_min": round(app_ctx_min, 1),
        "batterystats_mah": est_mah,
        "processes": proc_deltas,
        "wakelocks_snippet": power.strip(),
    }

    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(report, indent=2))


def compare_reports(args: argparse.Namespace) -> None:
    b = json.loads(Path(args.baseline).read_text(encoding="utf-8"))
    o = json.loads(Path(args.optimized).read_text(encoding="utf-8"))

    if b.get("mode") == "host" and o.get("mode") == "host":
        be, oe = b["energy_model"], o["energy_model"]
        bc, oc = b["core"], o["core"]
        ba, oa = b["android"], o["android"]

        def ratio(x: float, y: float) -> str:
            if y <= 0:
                return "inf"
            return f"{x / y:.2f}x"

        rows = [
            ("Weighted Daily Power (mW)", be["weighted_daily_mw"], oe["weighted_daily_mw"]),
            ("Estimated Drain (mAh/h)", be["estimated_mah_per_hour"], oe["estimated_mah_per_hour"]),
            ("Screen-Off Idle (mW)", be["screen_off_idle"]["total_mw"], oe["screen_off_idle"]["total_mw"]),
            ("Screen-On Idle (mW)", be["screen_on_idle"]["total_mw"], oe["screen_on_idle"]["total_mw"]),
            ("Active Traffic 10MB/m (mW)", be["active_traffic"]["total_mw"], oe["active_traffic"]["total_mw"]),
            ("Core Active CPU (ms/10MB)", bc["active_cpu_ms_per_10mb"], oc["active_cpu_ms_per_10mb"]),
            ("Core Active Alloc (MB)", bc["active_alloc_mb"], oc["active_alloc_mb"]),
            ("Core Active Mallocs", bc.get("active_mallocs", 0), oc.get("active_mallocs", 0)),
            ("Core Active GC Cycles", bc.get("active_gc_cycles", 0), oc.get("active_gc_cycles", 0)),
            ("Core Active GC Pause (ms)", bc.get("active_gc_pause_ms", 0), oc.get("active_gc_pause_ms", 0)),
            ("Core Active Ctx Switches", bc.get("active_ctx_switches", 0), oc.get("active_ctx_switches", 0)),
            ("Core Stats Poll (us/tick)", bc["stats_poll_us_per_tick"], oc["stats_poll_us_per_tick"]),
            ("Screen-Off Wakeups (/min)", ba["screen_off_idle"]["wakeups_per_min"], oa["screen_off_idle"]["wakeups_per_min"]),
            ("Screen-On Idle Wakeups (/min)", ba["screen_on_idle"]["wakeups_per_min"], oa["screen_on_idle"]["wakeups_per_min"]),
            ("Screen-On Idle Notify (/min)", ba["screen_on_idle"]["notify_ipc_per_min"], oa["screen_on_idle"]["notify_ipc_per_min"]),
            ("Screen-On Idle Binder (/min)", ba["screen_on_idle"]["binder_ipc_per_min"], oa["screen_on_idle"]["binder_ipc_per_min"]),
            ("Active Traffic Notify (/min)", ba["active_traffic"]["notify_ipc_per_min"], oa["active_traffic"]["notify_ipc_per_min"]),
            ("SQLite Hot Reads (/min)", ba["sqlite_reads_per_min"], oa["sqlite_reads_per_min"]),
        ]

        print(f"\n| Metric | Baseline (`{b['tag']}`) | Optimized (`{o['tag']}`) | Reduction |")
        print("| :--- | ---: | ---: | ---: |")
        for name, x, y in rows:
            print(f"| {name} | {x:.2f} | {y:.2f} | **{ratio(x, y)}** |")

        daily_factor = be["weighted_daily_mw"] / oe["weighted_daily_mw"] if oe["weighted_daily_mw"] > 0 else 0
        print(f"\nOverall Weighted Energy Reduction: {daily_factor:.2f}x")
    else:
        def ratio_d(x: float, y: float) -> str:
            if y <= 0:
                return "inf" if x > 0 else "1.00x"
            return f"{x / y:.2f}x"

        print(f"\n| Device Metric (`{b.get('scenario')}`) | Baseline (`{b['tag']}`) | Optimized (`{o['tag']}`) | Reduction |")
        print("| :--- | ---: | ---: | ---: |")
        b_cpu = float(b.get("app_cpu_ms_per_min") or 0.0)
        o_cpu = float(o.get("app_cpu_ms_per_min") or 0.0)
        b_ctx = float(b.get("app_ctx_switches_per_min") or 0.0)
        o_ctx = float(o.get("app_ctx_switches_per_min") or 0.0)
        print(f"| Total App CPU (ms/min) | {b_cpu:.2f} | {o_cpu:.2f} | **{ratio_d(b_cpu, o_cpu)}** |")
        print(f"| Total App Ctx Switches (/min) | {b_ctx:.1f} | {o_ctx:.1f} | **{ratio_d(b_ctx, o_ctx)}** |")
        bp = b.get("processes", {})
        op = o.get("processes", {})
        for proc in sorted(set(bp.keys()) | set(op.keys())):
            binfo = bp.get(proc, {})
            oinfo = op.get(proc, {})
            if "rss_mb" in binfo and "rss_mb" in oinfo:
                print(f"| {proc} RSS (MB) | {binfo['rss_mb']:.2f} | {oinfo['rss_mb']:.2f} | **{ratio_d(binfo['rss_mb'], oinfo['rss_mb'])}** |")
            if "pss_mb" in binfo and "pss_mb" in oinfo:
                print(f"| {proc} PSS (MB) | {binfo['pss_mb']:.2f} | {oinfo['pss_mb']:.2f} | **{ratio_d(binfo['pss_mb'], oinfo['pss_mb'])}** |")


def main() -> None:
    parser = argparse.ArgumentParser(description="NekoBoxForAndroid Battery Benchmark Suite")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_host = sub.add_parser("host", help="Run host Go + Android JVM battery benchmark")
    p_host.add_argument("--tag", default="snapshot")
    p_host.add_argument("--out", required=True)

    p_dev = sub.add_parser("device", help="Run live Android adb battery profiler")
    p_dev.add_argument("--serial", default=None)
    p_dev.add_argument("--package", default="moe.nb4a.debug")
    p_dev.add_argument("--duration", type=int, default=60)
    p_dev.add_argument("--scenario", choices=["screen_off_idle", "screen_on_idle", "active"], default="screen_off_idle")
    p_dev.add_argument("--tag", default="device")
    p_dev.add_argument("--out", required=True)

    p_cmp = sub.add_parser("compare", help="Compare baseline vs optimized JSON")
    p_cmp.add_argument("baseline")
    p_cmp.add_argument("optimized")

    args = parser.parse_args()
    if args.cmd == "host":
        run_host_benchmark(args)
    elif args.cmd == "device":
        run_device_benchmark(args)
    elif args.cmd == "compare":
        compare_reports(args)


if __name__ == "__main__":
    main()
