# NekoBox for Android

[![API](https://img.shields.io/badge/API-24%2B-brightgreen.svg?style=flat)](https://developer.android.com/about/versions/nougat)
[![Target SDK](https://img.shields.io/badge/Target%20SDK-36-blue.svg?style=flat)](https://developer.android.com/about/versions/16)
[![Core](https://img.shields.io/badge/sing--box-v1.14.9-purple.svg?style=flat)](https://github.com/SagerNet/sing-box)
[![License: GPL-3.0](https://img.shields.io/badge/license-GPL--3.0-orange.svg)](LICENSE)

Universal proxy toolchain for Android powered by upstream **`sing-box`**.

> **Project Lineage & Archive Notice**
>
> This repository is a modernized continuation of the archived upstream project [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) (originally archived in 2025; see the [MatsuriDayo project archive announcement](https://matsuridayo.github.io/project-archive/)).
>
> **Security Warning:** The Google Play Store listing has been controlled by a third party since May 2024 and is **not** open source. Do not download it from Google Play.

---

## What Changed in This Fork

- **Vanilla upstream `sing-box v1.14.9` (zero-fork):** Replaced the archived `MatsuriDayo/sing-box` fork with upstream `github.com/sagernet/sing-box v1.14.9` on Go 1.27, migrating generated configs to the v1.14 schema (typed DNS servers, `default_domain_resolver`, rule actions `sniff`/`resolve`/`predefined`, `tun.address`, and WireGuard `endpoints[]`).
- **>5× Battery Reduction (`40.52 mW → 7.59 mW` weighted daily):** Implemented Doze / screen-off polling pause with `box.sleep()` / `wake()`, lock-free batched Go stats (`QueryStatsBatch`), adaptive notification & UI backoff, lazy `Libcore` initialization in the UI process, `MIXED` TUN stack default, read-through `RoomPreferenceDataStore` cache + Room WAL, and Go GC memory tuning.
- **Android 14–16 & 16 KB Page Size Ready:** Updated to AGP 8.10.1 / Gradle 8.11.1 / `compileSdk = targetSdk = 36` / `minSdk = 24`, Android 14–16 foreground service compliance, and NDK r28 16 KB ELF page alignment (`-Wl,-z,max-page-size=16384`).
- **Hardening & Stability:** Fixed Zip Slip / path traversal in asset extraction, SnakeYAML `SafeConstructor` & decompression bounds, fail-closed `strictSocks5`, IPv6 leak blocking when disabled, `VpnService.protect(fd)` checks, and concurrency/lifecycle bugs.

---

## Documentation & Roadmap

- **[Improvements Backlog (`docs/IMPROVEMENTS_BACKLOG.md`)](docs/IMPROVEMENTS_BACKLOG.md)** — Full prioritized backlog of remaining audit findings (UI/UX fixes, performance, 2025–2026 protocols & `sing-box v1.14` features, architecture modernization, Android 17 prep, and deliberately deferred items).
- **[Core v1.14 & Battery Benchmark Spec (`docs/core-v1.14-and-battery-benchmark.md`)](docs/core-v1.14-and-battery-benchmark.md)** — Architecture contract and 3-layer battery benchmark methodology (Go microbenchmarks, JVM service power model, and optional Android device/emulator harness).

---

## Supported Proxy Protocols

- SOCKS (4 / 4a / 5)
- HTTP(S)
- SSH
- Shadowsocks
- VMess
- Trojan
- VLESS (including REALITY)
- AnyTLS
- ShadowTLS
- TUIC
- Hysteria 1 / 2
- WireGuard
- Trojan-Go (`trojan-go-plugin`)
- NaïveProxy (`naive-plugin`)
- Mieru (`mieru-plugin`)

External plugins from the original ecosystem are documented on the archived [MatsuriDayo plugin page](https://matsuridayo.github.io/nb4a-plugin/).

## Supported Subscription Formats

- Common proxy subscription formats (Shadowsocks, Clash / ClashMeta / Mihomo, v2rayN, SIP008, URI lists)
- `sing-box` outbound JSON

> Note: Subscription imports parse outbound nodes only; embedded routing rules in subscription payloads are ignored.

---

## Building & Verification

### Requirements

- **JDK 21**
- **Android SDK** (API 36, NDK `28.2.13676358`)
- **Go 1.27+** and `gomobile` (for rebuilding `libcore`)

### Build `libcore`

```bash
./buildScript/lib/core.sh
```

### Build & Test Android App

```bash
# Run JVM unit tests
./gradlew :app:testOssDebugUnitTest

# Build debug APK
./gradlew :app:assembleOssDebug

# Run Go core tests
cd libcore && go test -tags='with_gvisor,with_quic,with_wireguard,with_utls,with_clash_api' -count=1 ./...
```

### Run Battery Benchmark

```bash
python3 scripts/battery_bench.py --mode host
```

---

## Credits

- **Original Project:** [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) (archived)
- **Core:** [SagerNet/sing-box](https://github.com/SagerNet/sing-box)
- **Android GUI Heritage:**
  - [SagerNet/SagerNet](https://github.com/SagerNet/SagerNet)
  - [shadowsocks/shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)
- **Web Dashboard:** [MetaCubeX/Yacd-meta](https://github.com/MetaCubeX/Yacd-meta)

## License

Licensed under the [GNU General Public License v3.0](LICENSE).
