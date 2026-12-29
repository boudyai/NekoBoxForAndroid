# Universal Xray & Multi-Format Subscription Support

## Goals
Enable NekoBoxForAndroid (`sing-box v1.14.9` core) to import, update, and run **any** subscription format used by Xray, V2Ray, Clash/Mihomo, sing-box, WireGuard, and SIP008 panels without manual conversion or User-Agent tweaks.

## 1. Universal Subscription Link & Deep-Link Normalization (`SubscriptionLinkParser`)
All subscription entry points (Android `ACTION_VIEW` intents, clipboard import, QR scanner, file import, and direct paste in Group Settings) normalize subscription wrapper links into `(url, optionalName)`:

| Scheme / Format | Example | Extracted URL |
| :--- | :--- | :--- |
| `sn://subscription` | `sn://subscription?url=https://...&name=MySub` or legacy Kryo base64 | `url` query or Kryo payload |
| `clash://` / `clashmeta://` / `mihomo://` | `clash://install-config?url=https://...&name=...` | `url` query |
| `sing-box://` | `sing-box://import-remote-profile?url=https://...#MySub` | `url` query, fragment/query `name` |
| `v2raytun://` | `v2raytun://import/https://...` or `?url=...` | path/query URL |
| `happ://` | `happ://add/https://...` or `?url=...` | path/query URL |
| `hiddify://` | `hiddify://import/https://...` or `hiddify://install-config?url=...` | path/query URL |
| `streisand://` | `streisand://import/https://...` | path/query URL |
| `v2box://` | `v2box://install-sub?url=https://...&name=...` | `url` query |
| `v2rayng://` | `v2rayng://install-sub?url=https://...` / `install-config?url=...` | `url` query |
| `shadowrocket://` | `shadowrocket://add/sub://<base64>` | base64-decoded URL |
| `sub://` | `sub://<base64>#name` | base64-decoded URL |
| Plain `http(s)://` | `https://panel.example.com/sub/token` or `https://sub.example.com/?token=abc` | treated as subscription unless valid bare HTTP proxy (`/` path with no non-`sni` query params) |

**Security invariant:** Every unwrapped subscription URL MUST pass `isAllowedSubscriptionUrl` (`http` or `https` scheme with non-blank host). Local `file://` / `content://` / `javascript:` schemes from untrusted deep links are rejected.

`AndroidManifest.xml` registers all subscription deep-link schemes above plus missing profile schemes (`vless`, `hysteria2`, `hy2`, `tuic`, `anytls`, `wireguard`, `wg`, and fixed `socks4a`/`socks5`).

## 2. Xray / V2Ray JSON & Multi-Format Payload Parsing (`XrayJsonParser`, `RawUpdater`)
`RawUpdater.parseRawWithMeta()` strips UTF-8 BOM, extracts inline `#` metadata comments (`#profile-title:`, `#subscription-userinfo:`, `#profile-update-interval:`, supporting `base64:<encoded>` values), and parses any of the following (both plain and recursively Base64-encoded up to depth 2):

1. **Clash / ClashMeta / Mihomo YAML** (`proxies:` list) — null-safe parsing for `vmess`, `vless`, `trojan`, `ss`, `socks5`, `http`, `anytls`, `hysteria`, `hysteria2` (incl. `alpn`), `tuic`, and `wireguard`. Only claims payload if `proxies` yields ≥1 valid entry; otherwise falls through cleanly.
2. **WireGuard INI** (`[Interface]` + `[Peer]`).
3. **JSON payloads (`XrayJsonParser` via Gson)**:
   - **Xray / V2Ray full config** (`{ "remarks": "...", "outbounds": [ { "protocol": "...", "settings": {...}, "streamSettings": {...} } ] }`) — supports both classic nested (`vnext[]` / `servers[]`) and **Xray-core v25+ flat `settings`** (`address`, `port`, `id`/`password`/`method` directly on `settings`). Xray's `v1.mux.cool` `mux` is intentionally NOT mapped to incompatible `sing-mux` (`h2mux`).
   - **Native XHTTP / SplitHTTP transport (`libcore/xhttp`, zero sing-box fork):** registers `xhttp-vless`, `xhttp-vmess`, and `xhttp-trojan` outbounds in `nekoboxAndroidOutboundRegistry()` supporting `stream-one`, `packet-up`, `stream-up`, and `auto` modes with Xray's `Referer` `x_padding` (`xPaddingBytes`), `noGRPCHeader`, `scMaxEachPostBytes`, `scMinPostsIntervalMs`, and full upstream `sing-box v1.14.9` TLS/uTLS/REALITY/ECH.
   - **Xray / V2Ray config array** (`[ { "remarks": "...", "outbounds": [...] }, ... ]` — used by Happ, v2RayTun, Marzban, Remnawave, v2rayNG)
   - **Single Xray outbound** (`{ "protocol": "vless"|"vmess"|"trojan"|"shadowsocks"|"socks"|"http"|"wireguard", ... }`)
   - **sing-box JSON (v1.12–v1.14)** (`outbounds[]` + `endpoints[]` for v1.13+ WireGuard endpoints)
   - **SIP008 Shadowsocks JSON** (`{ "version": 1, "servers": [...] }`)
   - **Legacy single-node JSON** (Hysteria1, Shadowsocks, Trojan-Go, sing-box single outbound)
4. **URI Lists** (plain or Base64, newline or space separated): `vless://`, `vmess://`, `trojan://`, `trojan-go://`, `ss://`, `socks://`/`socks4://`/`socks4a://`/`socks5://`, `http://`/`https://`, `hysteria://`, `hysteria2://`/`hy2://`, `tuic://`, `anytls://`, `naive+...`, `wireguard://`/`wg://`, `sn://`.

**Zero-wipe invariant:** `parseRaw()` returns `null` (never an empty `List`) when 0 proxies are extracted, so an HTML error page or unrecognized response never wipes existing profiles in a subscription group.

## 3. Xray Panel HTTP Negotiation & Headers (`RawUpdater.doUpdate`)
- Always closes `Libcore.newHttpClient()` in `finally` to avoid leaking sockets/goroutines.
- When `subscription.customUserAgent` is blank: tries default `USER_AGENT` first; if the request returns HTTP 200 with an unparseable/HTML body OR a UA-sensitive 4xx rejection (`400`, `403`, `406`, `418`, `451`), retries once with an Xray-compatible User-Agent (`v2rayNG/1.9.30`). Offline/DNS/TLS/SOCKS5/timeout/5xx/401/404 errors never trigger a wasted second request.
- Applies metadata from HTTP response headers (with inline `#` body comments as fallback):
  - `Subscription-Userinfo`
  - `Profile-Title` (plain or `base64:<value>`) → updates default group name (`Subscription #...`)
  - `Content-Disposition` → fallback for default group name
  - `Profile-Update-Interval` (hours, clamped `1..720`) → sets initial `autoUpdateDelay` on first update when user has not customized it.

## 4. Protocol URI Fixes & Performance / Battery Improvements
- **Xray URI parity:** `type=raw` → `"tcp"`, `insecure=1|true`, `ech=` (with raw Base64 PEM-wrapping and Xray v25 `domain+https://...` → `query_server_name`), `packetEncoding=packetaddr`, Trojan passwords containing `:`, non-v2fly `vless://` colon guard, `wireguard://`/`wg://` URI support (preserving Curve25519 `+`/`/` keys and normalizing bare IPs to `/32`/`/128`), null-safe `VmessQRCode`, `SOCKSFmt` plain-username preservation, `HysteriaFmt.hopPortsToSingboxList` single-port preservation, `ScannerActivity` async-import completion before `finish()`, and 5 host-scoped `<intent-filter>` blocks in `AndroidManifest.xml` (zero unintended scheme×host Cartesian matches).
- **Concurrency & Battery:**
  - `AbstractBean`: `ThreadLocal` `serializeWithoutName` eliminates race condition in `equals()`/`hashCode()`.
  - `SubscriptionUpdater`: require `NetworkType.CONNECTED` on `PeriodicWorkRequest` to prevent offline WorkManager wakeups.
  - `TrafficUpdater`: zero-allocation fast path in `buildActiveTagsQuery()` on unchanged tag sets.
  - `BaseService.canReloadSelector()`: O(1) connected-state selector check without synchronous full sing-box JSON serialization on the Main thread.
  - `QRCodeDialog`: off-main-thread bulk `IntArray` + `Bitmap.setPixels()` instead of ~1.33M main-thread `setPixel()` calls.
  - `FixedLinearLayoutManager`: reuse `Rect` instances across scroll frames instead of allocating 2 `Rect` objects per frame.
