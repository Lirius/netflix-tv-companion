# Third-Party Notices & Disclaimer

## Third-Party Native Components (Fetched at Build Time)

This repository contains **only** the companion Android application source code and build/deployment scripts. Prebuilt native binaries are **not** stored in Git and are downloaded from their official upstream GitHub Releases during build:

1. **hev-socks5-tunnel (`v2.18.0`)**
   - Upstream: https://github.com/heiher/hev-socks5-tunnel
   - License: **MIT License**
   - Why `v2.18.0` is pinned:
     - Full 32-bit Android 9 (API 28) Bionic compatibility (no Android 10+ ELF TLS reloc type 17).
     - Pre-`2.19.0` (no 65KB jumbo GSO/TSO writes to `/dev/net/tun`), preventing `ENOBUFS` kernel-mode busy loops on low-RAM Linux 4.9 projectors/TVs.

2. **mihomo (`v1.19.36`)**
   - Upstream: https://github.com/MetaCubeX/mihomo
   - License: **GNU General Public License v3.0 (GPL-3.0)**
   - Executed as an isolated child binary (`libmihomo.so`) over loopback SOCKS5/REST API. When redistributing compiled APKs bundling `libmihomo.so`, ensure compliance with GPL-3.0 obligations (including providing corresponding upstream source links).

## Legal & Compliance Notice

- This project is **not** affiliated with, endorsed by, or sponsored by Netflix, Inc. or any projector/TV manufacturer.
- This project does **not** modify, patch, crack, or redistribute any Netflix application binaries. Users must install the authentic, unmodified official Netflix client signed by Netflix, Inc. and use their own valid subscription.
- This project does **not** bundle or provide any proxy servers, VPN nodes, or subscription links. Users are solely responsible for ensuring their network configuration complies with local laws and service terms.
