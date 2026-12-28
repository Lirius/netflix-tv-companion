#!/usr/bin/env python3
"""
Extracts clean proxy nodes from local Clash / Mihomo YAML profiles,
builds an ultra-minimal zero-GeoIP mihomo.yaml tailored for low-RAM Android TVs & projectors,
and pushes it securely into Netflix TV Companion private storage via ADB.

Security guarantee:
- Never prints server addresses, passwords, UUIDs, or subscription URLs.
- Cleans up all temporary local and device staging files immediately after import.
"""

import argparse
import os
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

try:
    import yaml
except ImportError:
    yaml = None

SUPPORTED_TYPES = {
    "ss", "ssr", "vmess", "vless", "trojan",
    "hysteria", "hysteria2", "tuic", "wireguard", "anytls", "socks5", "http"
}

INFO_KEYWORDS = (
    "剩余流量", "套餐到期", "到期", "官网", "网址", "群组", "公告",
    "重置", "备用", "失联", "expire", "traffic", "website"
)


def resolve_adb(explicit_adb: str) -> str:
    if explicit_adb:
        return explicit_adb
    found = shutil.which("adb")
    if found:
        return found
    for env_var in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        sdk = os.environ.get(env_var, "")
        if sdk:
            exe = "adb.exe" if os.name == "nt" else "adb"
            cand = Path(sdk) / "platform-tools" / exe
            if cand.is_file():
                return str(cand)
    return "adb"


def find_clash_profiles() -> list[Path]:
    appdata = os.environ.get("APPDATA", "")
    home = Path.home()
    dirs = [
        Path(appdata) / "io.github.clash-verge-rev.clash-verge-rev" / "profiles" if appdata else None,
        Path(appdata) / "clash-verge" / "profiles" if appdata else None,
        home / ".config" / "clash-verge" / "profiles",
        home / ".config" / "io.github.clash-verge-rev.clash-verge-rev" / "profiles",
        home / "Library" / "Application Support" / "io.github.clash-verge-rev.clash-verge-rev" / "profiles",
        home / ".config" / "clash" / "profiles",
    ]
    candidates = []
    for d in dirs:
        if d and d.is_dir():
            for f in d.glob("*.yaml"):
                if f.stat().st_size > 200:
                    candidates.append(f)
    candidates.sort(key=lambda p: p.stat().st_mtime, reverse=True)
    return candidates


def load_proxies_with_pyyaml(paths: list[Path]) -> list[dict]:
    for p in paths:
        try:
            data = yaml.safe_load(p.read_text(encoding="utf-8", errors="ignore"))
            if isinstance(data, dict) and isinstance(data.get("proxies"), list):
                valid = []
                for item in data["proxies"]:
                    if not isinstance(item, dict):
                        continue
                    ptype = str(item.get("type", "")).lower()
                    name = str(item.get("name", "")).strip()
                    if ptype not in SUPPORTED_TYPES or not name:
                        continue
                    if any(k in name.lower() for k in INFO_KEYWORDS):
                        continue
                    valid.append(item)
                if valid:
                    return valid
        except Exception:
            continue
    return []


def extract_proxies_block_fallback(paths: list[Path]) -> tuple[str, list[str]]:
    """Pure-stdlib YAML block extractor if PyYAML is unavailable."""
    for p in paths:
        text = p.read_text(encoding="utf-8", errors="ignore")
        lines = text.splitlines()
        in_proxies = False
        proxy_lines = []
        names = []
        for line in lines:
            if re.match(r"^proxies:\s*$", line):
                in_proxies = True
                continue
            if in_proxies:
                if re.match(r"^[A-Za-z0-9_-]+:\s*", line):
                    break
                m_name = re.search(r"name:\s*['\"]?([^,'\"}\n]+)['\"]?", line)
                if m_name:
                    n = m_name.group(1).strip()
                    if any(k in n.lower() for k in INFO_KEYWORDS):
                        continue
                    names.append(n)
                proxy_lines.append(line)
        if names:
            return "\n".join(proxy_lines), names
    return "", []


def sort_streaming_priority(names: list[str]) -> list[str]:
    """Prioritize Netflix-friendly regions (SG/TW/HK/JP/US) at top of selector."""
    def score(n: str) -> int:
        low = n.lower()
        if any(k in low for k in ("新加坡", "狮城", "sg", "singapore")):
            return 0
        if any(k in low for k in ("台湾", "台北", "tw", "taiwan")):
            return 1
        if any(k in low for k in ("香港", "hk", "hong")):
            return 2
        if any(k in low for k in ("日本", "东京", "大阪", "jp", "japan")):
            return 3
        if any(k in low for k in ("美国", "洛杉矶", "圣何塞", "us", "united states")):
            return 4
        return 5

    return sorted(names, key=score)


def build_minimal_mihomo_yaml(paths: list[Path]) -> tuple[str, int]:
    if yaml is not None:
        proxies = load_proxies_with_pyyaml(paths)
        if not proxies:
            raise RuntimeError("No valid proxy entries found in Clash YAML profile.")
        ordered_names = sort_streaming_priority([str(x["name"]) for x in proxies])
        cfg = {
            "mixed-port": 18798,
            "allow-lan": False,
            "bind-address": "127.0.0.1",
            "mode": "rule",
            "ipv6": False,
            "log-level": "warning",
            "external-controller": "127.0.0.1:18799",
            "profile": {"store-selected": True, "store-fake-ip": False},
            "dns": {"enable": False},
            "proxies": proxies,
            "proxy-groups": [
                {
                    "name": "PROXY",
                    "type": "select",
                    "proxies": ["⚡ 自动优选"] + ordered_names,
                },
                {
                    "name": "⚡ 自动优选",
                    "type": "url-test",
                    "url": "https://www.netflix.com/title/80057281",
                    "interval": 180,
                    "tolerance": 80,
                    "lazy": False,
                    "proxies": ordered_names,
                },
            ],
            "rules": [
                "NETWORK,UDP,REJECT",
                "DOMAIN-KEYWORD,ipv6-,REJECT",
                "MATCH,PROXY",
            ],
        }
        out = yaml.safe_dump(cfg, allow_unicode=True, sort_keys=False)
        return out, len(ordered_names)

    raw_block, names = extract_proxies_block_fallback(paths)
    if not names:
        raise RuntimeError("No valid proxy entries found (and PyYAML is not installed).")
    ordered = sort_streaming_priority(list(dict.fromkeys(names)))
    quoted = "\n".join(f'      - "{n}"' for n in ordered)
    out = (
        "mixed-port: 18798\n"
        "allow-lan: false\n"
        "bind-address: 127.0.0.1\n"
        "mode: rule\n"
        "ipv6: false\n"
        "log-level: warning\n"
        "external-controller: 127.0.0.1:18799\n"
        "profile:\n"
        "  store-selected: true\n"
        "  store-fake-ip: false\n"
        "dns:\n"
        "  enable: false\n"
        "proxies:\n"
        f"{raw_block}\n"
        "proxy-groups:\n"
        "  - name: PROXY\n"
        "    type: select\n"
        "    proxies:\n"
        '      - "⚡ 自动优选"\n'
        f"{quoted}\n"
        '  - name: "⚡ 自动优选"\n'
        "    type: url-test\n"
        "    url: http://www.gstatic.com/generate_204\n"
        "    interval: 180\n"
        "    tolerance: 80\n"
        "    lazy: false\n"
        "    proxies:\n"
        f"{quoted}\n"
        "rules:\n"
        "  - NETWORK,UDP,REJECT\n"
        "  - DOMAIN-KEYWORD,ipv6-,REJECT\n"
        "  - MATCH,PROXY\n"
    )
    return out, len(ordered)


def run_adb(adb_path: str, device: str, *args: str) -> subprocess.CompletedProcess:
    cmd = [adb_path]
    if device:
        cmd.extend(["-s", device])
    cmd.extend(args)
    return subprocess.run(cmd, capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=20)


def main() -> int:
    parser = argparse.ArgumentParser(description="Push local Clash nodes to Netflix TV Companion via ADB")
    parser.add_argument("--device", required=True, help="Target ADB device (e.g. <TV_IP>:5555)")
    parser.add_argument("--adb", default="", help="Optional explicit path to adb executable (auto-detected if omitted)")
    parser.add_argument("--profile", default="", help="Optional explicit path to a Clash YAML profile file")
    args = parser.parse_args()

    adb_bin = resolve_adb(args.adb)
    paths = [Path(args.profile)] if args.profile else find_clash_profiles()
    if not paths:
        print("ERROR: Could not locate any local Clash YAML profile. Pass --profile <path-to-clash.yaml>.", file=sys.stderr)
        return 1

    yaml_text, count = build_minimal_mihomo_yaml(paths)

    with tempfile.TemporaryDirectory(prefix="netflix_tv_companion_") as tmpdir:
        local_tmp = Path(tmpdir) / "_mihomo_generated.yaml"
        local_tmp.write_text(yaml_text, encoding="utf-8")

        if ":" in args.device:
            run_adb(adb_bin, "", "connect", args.device)

        remote_tmp = "/data/local/tmp/_z7x_import.yaml"
        import hashlib, time

        expected_sha = hashlib.sha256(local_tmp.read_bytes()).hexdigest()
        push_res = run_adb(adb_bin, args.device, "push", str(local_tmp), remote_tmp)
        if push_res.returncode != 0:
            print(f"ERROR: adb push failed: {push_res.stderr}", file=sys.stderr)
            return 2

        try:
            # Set world-readable permissions & refresh device-side mtime so intentional re-pushes
            # of an earlier config always produce a fresh import stamp inside VpnConfigManager.
            prep_res = run_adb(adb_bin, args.device, "shell", f"chmod 644 {remote_tmp} && touch {remote_tmp}")
            if prep_res.returncode != 0:
                print(f"ERROR: Failed preparing staging file on device: {prep_res.stderr}", file=sys.stderr)
                return 3

            # Clear Z7xVpnCfg log buffer so we can confirm receipt of THIS exact import
            run_adb(adb_bin, args.device, "logcat", "-c")

            # Unified import flow for BOTH Debug and Release builds: let MainActivity / VpnConfigManager
            # handle cross-process locking, LKG backup, generation tracking, and local controller secret injection.
            start_res = run_adb(
                adb_bin,
                args.device,
                "shell",
                "am start -W -n com.z7x.netflixcompanion/.MainActivity --ez reload_vpn true",
            )
            if start_res.returncode != 0:
                print(f"ERROR: Failed to trigger companion import: {start_res.stderr}", file=sys.stderr)
                return 4

            # Poll logcat up to 10s for explicit ADB_IMPORT_OK receipt matching this SHA-256
            confirmed = False
            deadline = time.time() + 10.0
            while time.time() < deadline:
                log_res = run_adb(adb_bin, args.device, "logcat", "-d", "-s", "Z7xVpnCfg:I")
                if log_res.returncode == 0 and "ADB_IMPORT_OK" in log_res.stdout and expected_sha in log_res.stdout:
                    confirmed = True
                    break
                time.sleep(0.5)

            if not confirmed:
                print("ERROR: Timed out waiting for TV app to confirm node import (check device screen or logcat).", file=sys.stderr)
                return 5

            print(f"SUCCESS: Confirmed import of {count} streaming proxy nodes to {args.device}.")
            return 0
        finally:
            rm_res = run_adb(adb_bin, args.device, "shell", f"rm -f {remote_tmp}")
            if rm_res.returncode != 0:
                print(f"WARNING: Could not remove temp staging file {remote_tmp}: {rm_res.stderr}", file=sys.stderr)


if __name__ == "__main__":
    sys.exit(main())
