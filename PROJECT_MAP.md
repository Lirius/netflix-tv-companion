# Project Map — `netflix-tv-companion`

## Current Status
- **Mode**: Maintenance
- **Goal**: Maintain public open-source `netflix-tv-companion` (`v1.1.0`) for non-certified Android TVs & projectors.
- **Current**: Maintenance (`P1`, `P2`, `P3` all completed and verified)
- **Next**: None (awaiting future user-authorized roadmap items)
- **Authorized Scope**: Maintenance.

## Phase Roadmap

| ID | Phase | DependsOn | Status | Acceptance / Evidence |
| :--- | :--- | :--- | :--- | :--- |
| `P1` | Open-source sanitization, dual-ABI packaging, CI & `v1.0.0` public release | — | Done | Published public repo & `v1.0.0` release with 3 split APKs. |
| `P2` | Zero-ADB LAN QR/Web config uploader & visual per-app proxy selector | `P1` | Done | `QrCodeGenerator` (108/108 ZXing + BCH/RS), `ClashYamlConverter` edge-case unit tests, lock-free `-t` dry-run validation & generation-versioned LKG rollback, `LanConfigServer` single-use token + concurrency/lifecycle hardening, `ListView` full app whitelist & honest `applied_allowed_sig` status; passed dual-ABI `assembleRelease` + lint & dual external audit. |
| `P3` | Customizable TV remote keybindings (for ROMs hijacking Menu key) | `P1` | Done | Interactive key-capture dialog + presets, protected core-key guard, bidirectional conflict cleanup, cross-process `.prefs.lock` + monotonic `prefs_ver`, O(1) `Os.stat` hot-path sync in `NetflixRemoteService`, Companion foreground guard; passed unit tests & dual external audit. |

## Module Inventory

| Module | Path | Responsibility | Dependencies |
| :--- | :--- | :--- | :--- |
| Tunnel Core | `Z7xVpnService.java`, `VpnConfigManager.java`, `MihomoApiClient.java`, `TProxyService.java` | Per-App VPN (`tun0` + `hev-socks5-tunnel 2.18.0` + `mihomo`), Bearer-authenticated local controller, generation-versioned rollback, dynamic allowed-app list, STR wake flush | Android `VpnService` |
| LAN QR Config Importer | `QrCodeGenerator.java`, `ClashYamlConverter.java`, `LanConfigServer.java` | Zero-dep ISO-18004 QR renderer, Clash YAML/URL-to-minimal-Mihomo converter, ephemeral token-authenticated LAN HTTP server with isolated `-t` validation | Pure Java `ServerSocket` + `HttpURLConnection` |
| Remote Exoskeleton | `NetflixRemoteService.java` | Compose deep-focus highlight frame, Home bar trap rescue, Interrupter prompt support, customizable keycodes with O(1) `Os.stat` sync | Android `AccessibilityService` |
| TV Dashboard UI | `MainActivity.java`, `BootReceiver.java` | D-pad launcher, QR config dialog, recycled `ListView` app checklist, interactive remote key-capture dialog | `VpnConfigManager`, `LanConfigServer` |

## Scope Changes
- Completed `P2` + `P3` + multi-round dual third-party review (Codex GPT-6.3 Astra High + DeepSeek) and transitioned back to `Mode: Maintenance` for `v1.1.0` public release.
