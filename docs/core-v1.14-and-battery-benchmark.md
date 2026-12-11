# Core Upgrade (`sing-box v1.14.9`) & 4× Battery Reduction Contract

## 1. Goals & Invariants
1. **Decouple from archived `MatsuriDayo/sing-box` fork:** Depend directly on upstream `github.com/sagernet/sing-box v1.14.9` compiled with Go 1.27+ (Green Tea GC).
2. **Preserve full backward compatibility for existing user configs & assets:**
   - Existing `geoip.db` / `geosite.db` assets continue working via in-memory `inline` rule-set materialization in `libcore` (reading each DB once per startup instead of once per rule), while `.srs` rule-sets remain natively supported.
   - All existing profile types (`VLESS`, `VMess`, `Trojan`, `Shadowsocks`, `ShadowTLS`, `AnyTLS`, `Hysteria`/`Hysteria2`, `TUIC`, `WireGuard`, `SSH`, `SOCKS`, `HTTP`, `Chain`, `Config`) generate strictly valid `sing-box v1.14.9` JSON (zero removed/legacy fields).
   - Selector switching from both Android UI and Clash API triggers `Selector_OnProxySelected`.
3. **Quantifiable ≥4× Energy Reduction during operation:**
   - Measured reproducibly with an automated 3-layer Battery & Energy Benchmark suite **before** any core/power changes (`baseline-v1.12`), **after** upgrading the core (`after-core-v1.14.9`), and **after** power optimizations (`after-battery-4x`).
   - Preserve all 7 user-excluded P0 areas (`release.keystore`, `SendLog`/logging, `allowBackup`, exported shortcuts/`BootReceiver`, Clash API/WebView/`network_security_config`/`lint.xml`, plugin sig/password mask/clipboard, Predictive Back/Edge-to-Edge).

---

## 2. Three-Layer Battery & Energy Benchmark Suite

### Energy Model (Why These Metrics Predict Real Phone Battery Drain)
On Android SoCs (ARM big.LITTLE), continuous VPN power draw `P_total` is dominated by four additive components:
1. **Active CPU execution (`cpu_ms/min`)** — measured via Linux `getrusage(RUSAGE_SELF)` (`ru_utime + ru_stime`) in Go and `/proc/<pid>/stat` ticks on Android.
2. **CPU wakeups & idle-state exits (`wakeups/min`, `ctx_switches/min`)** — every 1 Hz timer wakeup pulls the AP out of deep idle (`C-state`/Doze) and burns ~2–5 mJ even when doing negligible work.
3. **Cross-process IPC (`jni_calls/min`, `binder_ipc/min`, `notify_ipc/min`, `sqlite_reads/min`)** — every `NotificationManager.notify()` wakes `system_server` + `SystemUI`; every `cbTrafficUpdate()` wakes the UI process.
4. **GC & memory churn (`alloc_mb/min`, `gc_cycles/min`, `gc_cpu_ms/min`, `rss_mb`)** — heap allocations in packet paths and dual Go runtimes (`main` + `:bg`) drive GC CPU and LMKD churn.

Composite **Estimated Energy Index (mW)** (standardized mobile ARM reference coefficients, used strictly for apples-to-apples before/after comparison):
- `E_cpu_mW = (cpu_ms_per_min / 60000) * 650 mW` (mid-core active power)
- `E_wakeup_mW = (wakeups_per_min * 3.0 mJ) / 60 s` (AP wake-from-idle rail cost)
- `E_ipc_mW = (notify_ipc_per_min * 4.5 mJ + binder_ipc_per_min * 0.6 mJ + jni_calls_per_min * 0.02 mJ) / 60 s` (`system_server` + `SystemUI` + UI process wakeup)
- `E_runtime_mW = active_go_runtimes * 12.0 mW` (`sysmon` / timer / scavenger background residency per Go runtime process)
- **Daily Weighted Blend** (typical mobile VPN usage): `70% Screen-Off Idle + 20% Screen-On Idle + 10% Active Traffic`.

### Benchmark Layers
1. **Layer 1 — Go/Core Runtime Benchmark ([libcore/battery_bench_test.go](file:///root/projects/NekoBoxForAndroid/libcore/battery_bench_test.go)):**
   - Runs real `sing-box` instances (`NewSingBoxInstance` -> `Start` -> workload -> `Close`) on Linux and reports JSON + human table:
     - `idle_screen_off`: connected box with idle polling vs paused (`Sleep()` + 0 polling).
     - `idle_screen_on`: connected box with 1 Hz `QueryStats` per-tag polling vs batched adaptive polling.
     - `active_data_plane`: real TCP/SOCKS5 traffic forwarding through `sing-box` (e.g. 64 concurrent streams / multi-MB transfer) measuring CPU ms/MB, allocs/MB, GC cycles, context switches, and `V2RayStats` overhead.
2. **Layer 2 — Android Control-Plane Benchmark ([app/src/test/java/io/nekohasekai/sagernet/BatteryBenchmarkTest.kt](file:///root/projects/NekoBoxForAndroid/app/src/test/java/io/nekohasekai/sagernet/BatteryBenchmarkTest.kt)):**
   - Exercises real `TrafficLooper` / `TrafficUpdater` / `RoomPreferenceDataStore` / notification dispatch cadence across 60-second simulated windows (accelerated clock / virtual time) for Screen-Off Idle, Screen-On Idle, and Active Traffic, counting exact wakeups, JNI calls, Notification IPCs, Binder transactions, and SQLite reads, and computing the composite mW estimate.
3. **Layer 3 — Live Android Device/Emulator Profiler ([scripts/battery_bench.py](file:///root/projects/NekoBoxForAndroid/scripts/battery_bench.py)):**
   - Runs via `adb` against any connected Android device or emulator (`--serial`, `--duration`, `--scenario`, `--output`).
   - Collects `dumpsys batterystats --reset` / `--checkin`, `/proc/<pid>/stat` (`utime+stime` for app `main`, `:bg`, `system_server`, `com.android.systemui`), `/proc/<pid>/status` (`voluntary_ctxt_switches`, `nonvoluntary_ctxt_switches`), `dumpsys power` partial wakelocks, `dumpsys meminfo`, and compares two JSON snapshots (`--compare baseline.json optimized.json`) with exact reduction multipliers (`baseline / optimized`).

---

## 3. Core Upgrade Contract (`sing-box 1.12.19-neko-1` → `v1.14.9`)

| Area | Old (`1.12.19-neko-1` fork) | New (`v1.14.9` upstream, zero fork) |
| :--- | :--- | :--- |
| Dependency | `replace github.com/sagernet/sing-box => ../../sing-box` | `require github.com/sagernet/sing-box v1.14.9`, `go 1.26.0` (built with Go 1.27.4) |
| `boxapi` & `geosite` | Patched inside `sing-box` fork | Self-contained `libcore/boxapi` (lock-free atomic stats) + `libcore/geosite` |
| `geoip:*`/`geosite:*` | `nekoutils.GetGeoIPHeadlessRules` hook in `rule_set_local.go` | Pre-resolved into vanilla `option.RuleSet{Type: "inline"}` in `NewSingBoxInstance` with single-pass MaxMind cache |
| Selector callback | `nekoutils.Selector_OnProxySelected` patch in `group/selector.go` | Thin `nekoboxSelector` wrapper registered in `nekoboxAndroidOutboundRegistry()` |
| `PlatformInterface` | `experimental/libbox/platform.Interface` | `adapter.PlatformInterface` (`v1.14.9`) + `box.Context` 6 registries |
| `tor` outbound | Compiled in (`cretz/bine`) but unused | Removed from `box_include.go` |
| Inbound fields | `tun.inet4_address`/`inet6_address`, `endpoint_independent_nat`, `sniff`, `domain_strategy` | `tun.address`, route rule actions `{"action":"sniff"}` + `{"action":"resolve","strategy":...}` |
| DNS schema | Legacy `address: "https://..."`, `"local"`, `"rcode://success"`, `dns.fakeip`, `dns.rules[].outbound` | Typed DNS servers (`local`/`udp`/`tcp`/`tls`/`https`/`quic`/`h3`/`fakeip`), `domain_resolver`, `route.default_domain_resolver`, DNS rule `action: "predefined", rcode: "NOERROR"`, removed `independent_cache` |
| WireGuard | `outbounds[]` `type: "wireguard"` (removed in 1.13) | `endpoints[]` `type: "wireguard"` (`address`, `private_key`, `peers[]`) |
| VLESS + Mux | Fork patch `d294d39b` | Clear `flow` when `multiplex.enabled == true` in `ConfigBuilder.kt` |
| ECH | Legacy fields `pq_signature_schemes_enabled` / `dynamic_record_sizing_disabled`, no `with_ech` | Remove legacy ECH fields, compile with `-tags ...,with_ech` |

---

## 4. 4× Battery Optimization Contract

1. **Deep Idle Sleep (`TrafficLooper` + `BaseService` + `ServiceNotification`):**
   - Listen to `ACTION_SCREEN_ON`, `ACTION_SCREEN_OFF`, `PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED` (Doze) and foreground Binder attachment (`CONNECTION_ID_MAIN_ACTIVITY_FOREGROUND`).
   - When screen is OFF or Doze is active AND no foreground UI is attached: **suspend `TrafficLooper` completely** (0 wakeups/min, 0 JNI/min, 0 Notification IPC/min) and call `box.sleep()` on Doze / `box.wake()` on exit.
2. **Adaptive Idle Backoff & Zero-Delta Notification Suppression:**
   - When screen is ON and traffic delta is `0` for consecutive ticks: post `0 B/s` once, then **suppress redundant `NotificationManager.notify()` calls** until traffic resumes or title/wakelock changes, and back off poll interval (`speedInterval -> 2x -> 5x`, capped at `5000ms`), snapping back to `speedInterval` immediately on traffic or foreground attach.
3. **Batched Stats JNI & Delta-Only Binder IPC:**
   - Add `BoxInstance.QueryStatsBatch(tags string) string` (1 JNI call instead of `2*N` per tick) backed by lock-free pre-allocated atomic counters in `libcore/boxapi` (0 mutex / 0 heap alloc per routed connection).
   - Broadcast `cbTrafficUpdate` only for profiles whose `rx`/`tx` actually changed.
4. **Single Go Runtime by Default (Lazy UI `Libcore` Init) + GC Tuning:**
   - Do not eagerly initialize `Libcore.initCore()` or `PackageCache.register()` in the UI (`main`) process at startup when only `:bg` runs the VPN; initialize `Libcore` lazily in UI process only when an in-process Go call is invoked (URL test, STUN, subscription HTTP).
   - Tune Go runtime in `:bg`: `debug.SetMemoryLimit` (soft cap ~48 MiB) + `debug.SetGCPercent(100)` + ignore non-critical `TRIM_MEMORY_UI_HIDDEN` in `onTrimMemory()` (only trigger `FreeOSMemory()` on `TRIM_MEMORY_RUNNING_CRITICAL` / `TRIM_MEMORY_COMPLETE` with cooldown).
5. **Efficient TUN Stack Default & DataStore Read Cache:**
   - Switch default `DataStore.tunImplementation` from userspace `TunImplementation.GVISOR` to `TunImplementation.MIXED` (kernel TCP + gVisor UDP — dramatically lower CPU/GC on TCP traffic while preserving explicit user choice).
   - Add in-memory read-through cache in `RoomPreferenceDataStore` + `JournalMode.WRITE_AHEAD_LOGGING` to eliminate repeated synchronous SQLite disk reads on hot loops.
   - Fix `StatsBar` 1 Hz `CoordinatorLayout` relayout (skip identical text updates and avoid `wrap_content` relayout churn).
