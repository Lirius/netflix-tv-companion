# Agent Instructions

Read `PROJECT_MAP.md` when resuming phased work or planning upgrades.

## Project Hygiene Rules
- Never commit personal proxy configs (`mihomo.yaml`), local LAN IPs, local PC paths, or compiled `.so` binaries.
- Keep `hev-socks5-tunnel` pinned to `2.18.0` for `armeabi-v7a` Android 9 API-28 compatibility (no ELF TLS reloc 17, no 65KB jumbo GSO `ENOBUFS` kernel spin).
- Always run a secret/path scan before pushing to the public GitHub repository.
