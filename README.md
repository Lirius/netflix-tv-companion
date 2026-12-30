# Netflix Companion for Non-Certified Android TV & Projectors (with Built-in Per-App Proxy)

**非网飞原生 TV / 投影仪网飞播放伴侣（内置极简分应用代理）**

[![Release](https://img.shields.io/github/v/release/Lirius/netflix-tv-companion)](https://github.com/Lirius/netflix-tv-companion/releases)
[![License: MIT](https://img.shields.io/badge/License-MIT-yellow.svg)](./LICENSE)

An ultra-lightweight (~25–33 MB RAM) Android companion app designed for **non-certified Android projectors, TV boxes, and older smart TVs** (e.g., XGIMI Z7X / Dangbei / JMGO / Android 9–13 devices without official Netflix TV ESN certification).

It pairs the **untouched official Netflix mobile/tablet client (`com.netflix.mediaclient` 9.x)** with:
1. A rock-solid **Per-App VPN proxy tunnel** (`hev-socks5-tunnel 2.18.0` + `mihomo`) that never drops on 2 GB RAM devices; and
2. A **zero-lag TV Remote Control Exoskeleton (`AccessibilityService`)** that turns the touch-first Netflix app into a native-feeling TV experience using only your standard projector/TV remote.

专为**无官方 Netflix TV 认证的国产安卓投影仪、电视盒子及老款智能电视**（如极米 Z7X、当贝、坚果、外贸盒子等 Android 9–13 设备）打造的二合一超轻量伴侣：搭配**官方原版未修改 Netflix 客户端**，同时解决**小内存设备上代理频繁掉线/卡死**与**遥控器无法选片、搜片、换字幕**两大痛点。

---

## Key Features / 核心特性

### 1. Ultra-Lightweight Per-App Proxy Tunnel (~25–33 MB RAM) / 极简分应用内置代理
- **Zero-ADB Phone QR/Web Config Onboarding**: Open **"📱 手机扫码传节点"** on your TV to launch an ephemeral, session-token-authenticated LAN upload page with an on-screen QR code—scan with any phone to paste a Clash subscription URL or upload a `.yaml` file directly without needing a PC or ADB.
- **Visual Per-App Proxy Whitelist**: Open **"📺 分应用白名单"** on your TV to visually check/uncheck which installed apps (Netflix, Netflix TV, YouTube, TizenTube Cobalt, SmartTube, Disney+, Spotify, Max, Prime Video, or any user app) route through the tunnel while keeping domestic apps 100% direct.
- **Kernel-Level Per-App Split Routing**: Uses `VpnService.Builder.addAllowedApplication()` so all unselected domestic apps, launcher, and system traffic stay 100% direct at the Linux kernel level.
- **Anti-Deadlock `hev-socks5-tunnel v2.18.0` + `mtu: 1500`**:
  - Zero Android 10+ ELF TLS reloc-17 crashes on 32-bit Android 9 (API 28) devices.
  - Pre-`2.19.0` (no 65 KB jumbo GSO/TSO writes), eliminating `/dev/net/tun` `ENOBUFS` 100% kernel CPU spin freezes under 2 GB RAM page fragmentation.
  - Built-in `mapdns` (`10.233.233.2 -> 198.18.0.0/15`) forwards domains straight to remote nodes with zero local GeoIP/GeoSite memory bloat.
- **Memory-Capped `mihomo` Core & Zero-Bloat UI Release**: Runs `mihomo` with `GOMEMLIMIT=22MiB`, `GOGC=35` (blocking QUIC UDP and IPv6 CDN fallback via `NETWORK,UDP,REJECT`, `DOMAIN-KEYWORD,ipv6-,REJECT`) and immediately releases the ~45 MB UI process after launching Netflix—saving ~65 MB RAM during 1080p trailer bursts on 2 GB projectors.
- **Always-On + Suspend-to-RAM (STR) Wake Recovery**: Combines foreground service priority, watchdog auto-respawn, Android `always_on_vpn_app`, and `SCREEN_OFF / SCREEN_ON / xgimi.intent.action.STR_ON` + Wi-Fi reconnect hooks to automatically flush stale overnight sockets (`DELETE /connections`) after daily projector standby.

### 2. Zero-Lag TV Remote Control Exoskeleton / 电视遥控器无障碍外骨骼
- **High-Contrast Neon-Gold TV Focus Frame (`#FFD600`)**: Multi-window (`TYPE_APPLICATION`), deep R8-obfuscation-proof Jetpack Compose focus discovery (`PinotUIEntity`, billboard CTAs, episode rows) with zero background polling—immune to transient Toasts or projector OSD overlays.
- **Home & Genre Sub-Page Focus-Trap Auto-Rescue**: Deterministically fixes Netflix `9.x`'s sibling-`ComposeView` focus trap across **Home (`content_bar_chip_*`)**, **TV Shows / Movies sub-pages (`categories_selector_chip`)**, **Bottom Navigation (`tab_bar_item_*`)**, and **Show Details -> Back** transitions, snapping focus straight back onto middle-band posters.
- **Dynamic `FLAG_KEEP_SCREEN_ON`**: Holds screen awake automatically while Netflix is in the foreground (preventing 5-minute screensavers from hijacking the hardware video decoder) and releases it immediately upon exit.
- **Customizable TV Remote Keybindings**: Open **"🎮 自定义遥控快捷键"** on your TV to capture any idle hardware remote key (or pick presets like `INFO`, `GUIDE`, `CAPTIONS`, `PROG_RED`, `BOOKMARK`) for the Action Key & optional dedicated Search Key—compatible with Xiaomi/Dangbei/TCL ROMs that hijack the Menu key.
- **Built-in "Are you still watching?" (`Interrupter`) Control**: Automatically detects Netflix's `继续观看 / 从头播放 / 停止播放` prompt inside the player—press **OK** to immediately resume, or use **Up/Down + OK** with the golden highlight box to pick any option.
- **Android 9 `DEAD` Accessibility & 2 GB LMK Self-Resurrection (`:guard`)**: Pairs `Z7xVpnService` STR wake self-healing with an ultra-tiny (~3 MB, 0% CPU abstract-socket EOF watcher) `:guard` service (`NetflixKeepAliveService`)—if heavy 1080p trailer playback on a 2 GB projector triggers kernel LMK and OEM autostart blocks `START_STICKY`, `:guard` automatically resurrects both the Neon-Gold focus frame and `mihomo` tunnel within ~1.5 seconds once `WRITE_SECURE_SETTINGS` is granted via ADB.

---

## TV Remote Keymap / 遥控器按键映射

### Browsing Mode (Home / Details / Search) / 选片浏览页
| Remote Key | Action / 功能 |
| :--- | :--- |
| **D-Pad (↑ ↓ ← →)** | Move Neon-Gold focus frame across posters & buttons (auto-rescues top/bottom bar trap) |
| **OK / Enter** | Open show or click highlighted button |
| **Short Press Menu (菜单键)** | Toggle between **Smart Card Focus Frame** and **Free Pointer Cursor** (for any touch-only corner icon) |
| **Long Press Menu (长按菜单键)** | Open Companion TV Keyboard & Quick Search dialog |

### Playback Mode (`PlayerActivity` Auto-Activated) / 全屏播放页（自动切换）
| Remote Key | Action / 功能 |
| :--- | :--- |
| **Volume `+` / `-`** | Native TV/projector hardware volume (pass-through) / 极米与电视原生音量 |
| **OK / Enter** | Instant **Play / Pause** via native `MediaSession` (or confirm "Continue Watching" on prompt) |
| **Left / Right (← / →)** | **Rewind 10s / Fast-Forward 10s** |
| **Up / Down (↑ / ↓)** | **Previous Episode / Next Episode** |
| **Short Press Menu (短按菜单键)** | **Switch Subtitles**: Press once to open Audio & Subtitles with cursor poised on the Subtitles column; press **Short Menu** a 2nd time to auto-click **Apply (应用)** and resume playback! *(Falls back to Free Cursor if an unknown popup blocks the OSD)* |
| **Long Press Menu (长按菜单键)** | Open TV Search dialog / 呼出遥控器搜片 |

---

## Device Compatibility / 设备适配说明

| Device Category | Compatibility | Notes |
| :--- | :--- | :--- |
| **Non-certified Android 9–13 Projectors & Boxes** (XGIMI, Dangbei, JMGO, Fengmi, generic TV boxes) | **Full Support** | Use `armeabi-v7a` APK for 32-bit userland (most Android 9–11 projectors) or `arm64-v8a` for 64-bit boxes; pair with official `com.netflix.mediaclient` 9.x. |
| **Certified Android TV / Google TV** (Sony, Shield TV, Chromecast, etc.) | **VPN Mode Ready** | Official TV Netflix (`com.netflix.ninja`) is already included in the Per-App VPN whitelist; no accessibility exoskeleton needed. |
| **Domestic Smart TVs with Stripped Settings** (Xiaomi, Hisense, TCL) | **Supported via ADB** | Enable Accessibility & VPN permissions via ADB using `scripts/deploy_to_tv.ps1`. |

---

## Quick Start / 快速上手

### Option A: Download Prebuilt APK from GitHub Releases (Recommended)
1. Download the matching APK from the **[Releases](https://github.com/Lirius/netflix-tv-companion/releases)** page:
   - `netflix-tv-companion-armeabi-v7a.apk` (~24 MB) — for 32-bit projectors/TVs (e.g. XGIMI Z7X)
   - `netflix-tv-companion-arm64-v8a.apk` (~25 MB) — for 64-bit Android TV / boxes
   - `netflix-tv-companion-universal.apk` (~49 MB) — works on both architectures
2. Install on your TV/projector (via USB or `adb install -r <apk>`).
3. **Import your proxy nodes (2 ways)**:
   - **Zero-ADB Phone QR (Easiest)**: Launch **Netflix TV Companion** on your TV -> click **📱 手机扫码传节点** -> scan the QR code with your phone -> paste your Clash subscription URL or upload a `.yaml` file!
   - **Or via PC ADB**:
     ```bash
     python scripts/push_clash_nodes.py --device <TV_IP>:5555 --profile /path/to/your-clash-profile.yaml
     ```
4. Enable **Accessibility (`Netflix TV 遥控器外骨骼`)** and grant **VPN permission** (or run `scripts/deploy_to_tv.ps1 -Device <TV_IP>:5555 -SkipBuild -ApkPath <apk>` to configure everything automatically via ADB).

### Option B: Build from Source / 从源码编译

**Prerequisites**: JDK 17+, Android SDK (API 36), Gradle 9+, Python 3.9+ (optional `pyyaml`).

```powershell
# 1. Fetch upstream dual-ABI native binaries (hev-socks5-tunnel 2.18.0 + mihomo v1.19.36)
powershell -ExecutionPolicy Bypass -File .\scripts\fetch_native_deps.ps1 -Abi all

# 2. Build split APKs (armeabi-v7a, arm64-v8a, universal)
gradle assembleRelease --no-daemon

# 3. One-command build + deploy + auto-configure to any Android TV / projector via ADB
powershell -ExecutionPolicy Bypass -File .\scripts\deploy_to_tv.ps1 -Device <TV_IP>:5555 -ProfilePath C:\path\to\clash.yaml
```

macOS / Linux:
```bash
bash scripts/fetch_native_deps.sh all
gradle assembleRelease --no-daemon
python3 scripts/push_clash_nodes.py --device <TV_IP>:5555 --profile /path/to/clash.yaml
```

*(Optional)* Upgrading official Netflix XAPK/APK with **automatic Netflix, Inc. SHA-256 certificate verification**:
```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\upgrade_netflix_apk.ps1 -Device <TV_IP>:5555 -PackagePath .\Netflix_9.x.xapk
```

---

## Disclaimer & Third-Party Licenses / 免责声明与开源协议

- Application source code in this repository is licensed under the **[MIT License](./LICENSE)**.
- Third-party native binaries (`hev-socks5-tunnel` MIT, `mihomo` GPL-3.0) are **not** stored in this repository and are fetched from their official GitHub Releases during build. See [THIRD_PARTY_NOTICES.md](./THIRD_PARTY_NOTICES.md) for full license terms.
- This project **does not bundle any proxy nodes or modified Netflix binaries**. Please install only authentic official Netflix apps and comply with local laws and service terms.
