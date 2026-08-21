"""
wifi_helper.py — Windows 下帮助电脑接入无人机 WiFi（RMTT-xxx / TELLO-xxx）

原理:
  1. netsh wlan show networks mode=bssid 扫描周边 SSID
  2. 匹配 RMTT-*/TELLO-* 的开放网络
  3. 自动生成开放网络 profile 并 netsh wlan add + connect
"""
from __future__ import annotations

import os
import re
import subprocess
import tempfile
import xml.sax.saxutils as sx

SSID_RE = re.compile(r"RMTT-[A-Za-z0-9]+|TELLO-[A-Za-z0-9]+", re.IGNORECASE)


def _run(args: list[str]) -> tuple[int, str]:
    try:
        p = subprocess.run(args, capture_output=True, text=True,
                           encoding="utf-8", errors="replace", timeout=20)
        return p.returncode, (p.stdout or "") + (p.stderr or "")
    except Exception as exc:                      # noqa: BLE001
        return -1, str(exc)


def scan_networks() -> list[str]:
    """返回当前网卡扫描到的全部 SSID。"""
    code, out = _run(["netsh", "wlan", "show", "networks", "mode=bssid"])
    if code != 0:
        return []
    ssids = []
    for line in out.splitlines():
        m = re.search(r"SSID\s+\d+\s*:\s*(.+)$", line)
        if m:
            s = m.group(1).strip()
            if s and s not in ssids:
                ssids.append(s)
    return ssids


def find_drone_ssids(ssids: list[str] | None = None) -> list[str]:
    ssids = ssids if ssids is not None else scan_networks()
    seen, found = set(), []
    for s in ssids:
        if SSID_RE.fullmatch(s) and s not in seen:
            seen.add(s)
            found.append(s)
    return found


def _open_profile_xml(ssid: str) -> str:
    name = sx.escape(ssid)
    hexd = ssid.encode("utf-8").hex()
    return f"""<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
  <name>{name}</name>
  <SSIDConfig>
    <SSID><name>{name}</name><hex>{hexd}</hex></SSID>
    <nonBroadcast>false</nonBroadcast>
  </SSIDConfig>
  <connectionType>ESS</connectionType>
  <connectionMode>manual</connectionMode>
  <MSM><security>
    <authEncryption><authentication>open</authentication><encryption>none</encryption><useOneX>false</useOneX></authEncryption>
  </security></MSM>
</WLANProfile>"""


def connect_ssid(ssid: str) -> tuple[bool, str]:
    """连接到指定开放网络；返回 (是否成功, 消息)。需要管理员权限时给出提示。"""
    with tempfile.NamedTemporaryFile("w", suffix=".xml", delete=False, encoding="utf-8") as f:
        f.write(_open_profile_xml(ssid))
        path = f.name
    try:
        code, out = _run(["netsh", "wlan", "add", "profile", f"filename={path}", "user=current"])
        if code != 0:
            return False, f"添加WiFi配置失败: {out.strip()[:300]}"
        code, out = _run(["netsh", "wlan", "connect", f"name={ssid}"])
        if code != 0:
            return False, f"发起连接失败: {out.strip()[:300]}"
        return True, f"已发起连接 {ssid}（几秒后生效）"
    finally:
        try:
            os.unlink(path)
        except OSError:
            pass


def current_ssid() -> str:
    code, out = _run(["netsh", "wlan", "show", "interfaces"])
    if code == 0:
        for line in out.splitlines():
            if "SSID" in line and "BSSID" not in line:
                m = re.search(r":\s*(.+)$", line)
                if m:
                    return m.group(1).strip()
    return ""


def disconnect_all() -> tuple[bool, str]:
    code, out = _run(["netsh", "wlan", "disconnect"])
    return code == 0, out.strip()[:300]
