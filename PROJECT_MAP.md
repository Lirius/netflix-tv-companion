# Project Map — `netflix-tv-companion`

## Current Status
- **Mode**: Maintenance
- **Goal**: Maintain the clean, privacy-sanitized, multi-ABI open-source release of **Netflix Companion for Non-Certified Android TV & Projectors (with Built-in Per-App Proxy)**.
- **Current**: Maintenance (`P1` verified & released as `v1.0.0`)
- **Next**: None (`P2` & `P3` are Deferred)
- **Authorized Scope**: Maintenance only.

## Phase Roadmap

| ID | Phase | DependsOn | Status | Acceptance / Evidence |
| :--- | :--- | :--- | :--- | :--- |
| `P1` | Open-source sanitization, dual-ABI packaging, CI & `v1.0.0` public release | — | Done | Privacy scan 0 leaks; `armeabi-v7a` (24.0 MB), `arm64-v8a` (23.7 MB), `universal` (47.1 MB) Release APKs built cleanly; public repo + CI + `v1.0.0` tag published. |
| `P2` | Zero-ADB LAN QR/Web config uploader & visual per-app proxy selector | `P1` | Deferred | Resume when user authorizes zero-ADB phone-QR onboarding & multi-app checklist. |
| `P3` | Customizable TV remote keybindings (for ROMs hijacking Menu key) | `P1` | Deferred | Resume when user authorizes per-brand key remapping UI. |

## Module Inventory

| Module | Path | Responsibility | Dependencies |
| :--- | :--- | :--- | :--- |
| Tunnel Core | `app/src/main/java/com/z7x/netflixcompanion/Z7xVpnService.java`, `VpnConfigManager.java`, `MihomoApiClient.java`, `hev/htproxy/TProxyService.java` | Per-App VPN (`tun0` + `hev-socks5-tunnel 2.18.0` + `mihomo`), low-RAM keepalive, sleep/STR wake flush | Android `VpnService`, native `.so` fetched at build time |
| Remote Exoskeleton | `app/src/main/java/com/z7x/netflixcompanion/NetflixRemoteService.java` | Compose deep-focus highlight frame, Home bar trap rescue, Player playback/subtitle/episode/Interrupter mapping, dynamic `FLAG_KEEP_SCREEN_ON` | Android `AccessibilityService` |
| TV Dashboard UI | `app/src/main/java/com/z7x/netflixcompanion/MainActivity.java`, `BootReceiver.java` | D-pad TV launcher, remote keyboard search, node switcher/speedtest, status telemetry | `VpnConfigManager`, `MihomoApiClient` |
| Generic Tooling & CI | `scripts/*`, `docs/ci/build-apk.yml.example` | Cross-platform dual-ABI dep fetcher, generic ADB deployer, Clash node sync, optional CI template | PowerShell / Bash / Python 3 / Gradle |

## Scope Changes
- Initialized from verified personal Z7X build into a fresh public repository (`netflix-tv-companion`) with zero inherited private git history.
