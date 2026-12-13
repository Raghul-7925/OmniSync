#!/usr/bin/env python3
"""
OmniSync Desktop Agent (Windows / Linux / macOS)
- Lightweight Dark Dashboard GUI (minimizes to System Tray on close, keeps running in background).
- "Send via OmniSync" / "Send to -> OmniSync" opens a Device Picker + Progress popup.
- Auto-starts on Windows boot/login (HKCU Run) & single-instance mutex.
- High-speed 256 KB chunked file transfer + WM_CLIPBOARDUPDATE (0% idle CPU) + Group Relay.
"""

from __future__ import annotations

import base64
import ctypes
import ctypes.wintypes as wintypes
import hashlib
import json
import os
import platform
import queue
import socket
import struct
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path
from typing import Any, Callable

IS_WINDOWS = sys.platform == "win32"
if IS_WINDOWS:
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass

try:
    import tkinter as tk
    from tkinter import filedialog, ttk
    import customtkinter as ctk
    HAS_TK = True
except Exception:
    HAS_TK = False

UDP_DISCOVERY_PORT = 45120
TCP_DATA_PORT = 45121
LOCAL_IPC_PORT = 45122
MAX_FRAME_BYTES = 8 * 1024 * 1024  # 8 MB
FILE_CHUNK_BYTES = 256 * 1024      # 256 KB chunks

DEVICE_ID = str(uuid.uuid5(uuid.NAMESPACE_DNS, f"{platform.node()}-omnisync"))
DEVICE_NAME = platform.node() or "OmniSync-Desktop"
APP_DATA_DIR = Path(os.environ.get("APPDATA", str(Path.home()))) / "OmniSync"
SETTINGS_FILE = APP_DATA_DIR / "settings.json"
CLIP_LOGS_FILE = APP_DATA_DIR / "clip_logs.json"

DEFAULT_SETTINGS: dict[str, Any] = {
    "theme": "dark",
    "scan_interval": 15,
    "auto_scan": True,
    "prefer_lan": True,
    "auto_sync_clipboard": True,
    "auto_accept_files": True,
    "file_notifications": True,
    "save_dir": str(Path.home() / "Downloads" / "OmniSync"),
}


def load_desktop_settings() -> dict[str, Any]:
    cfg = dict(DEFAULT_SETTINGS)
    try:
        if SETTINGS_FILE.exists():
            data = json.loads(SETTINGS_FILE.read_text(encoding="utf-8"))
            if isinstance(data, dict):
                cfg.update(data)
    except Exception:
        pass
    return cfg


def save_desktop_settings(cfg: dict[str, Any]) -> None:
    try:
        APP_DATA_DIR.mkdir(parents=True, exist_ok=True)
        SETTINGS_FILE.write_text(json.dumps(cfg, indent=2), encoding="utf-8")
    except Exception:
        pass


def load_clip_logs() -> list[dict[str, Any]]:
    try:
        if CLIP_LOGS_FILE.exists():
            data = json.loads(CLIP_LOGS_FILE.read_text(encoding="utf-8"))
            if isinstance(data, list):
                return data[:50]
    except Exception:
        pass
    return []


def save_clip_logs(logs: list[dict[str, Any]]) -> None:
    try:
        APP_DATA_DIR.mkdir(parents=True, exist_ok=True)
        CLIP_LOGS_FILE.write_text(json.dumps(logs[:50], ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass


def get_resource_path(name: str) -> str:
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, name)


def setup_logging() -> None:
    if not IS_WINDOWS:
        return
    log_dir = Path(os.environ.get("LOCALAPPDATA", ".")) / "OmniSync"
    log_dir.mkdir(parents=True, exist_ok=True)
    log_file = log_dir / "omnisync.log"
    if getattr(sys, "frozen", False) or sys.stdout is None:
        f = open(log_file, "a", encoding="utf-8", buffering=1)
        sys.stdout = f  # type: ignore[assignment]
        sys.stderr = f  # type: ignore[assignment]


def send_ipc(payload: dict[str, Any]) -> bool:
    try:
        with socket.create_connection(("127.0.0.1", LOCAL_IPC_PORT), timeout=2.0) as s:
            send_frame(s, payload)
        return True
    except OSError:
        return False


def ensure_single_instance() -> Any:
    if not IS_WINDOWS:
        return None
    k32 = ctypes.windll.kernel32
    k32.CreateMutexW.argtypes = [ctypes.c_void_p, wintypes.BOOL, wintypes.LPCWSTR]
    k32.CreateMutexW.restype = wintypes.HANDLE
    mutex = k32.CreateMutexW(None, False, "OmniSyncDesktopAgentSingleInstance")
    if k32.GetLastError() == 183:  # ERROR_ALREADY_EXISTS
        return None
    return mutex


def register_windows_integrations() -> None:
    if not IS_WINDOWS:
        return
    exe_cmd = f'"{sys.executable}"' if getattr(sys, "frozen", False) else f'"{sys.executable}" "{os.path.abspath(__file__)}"'
    try:
        import winreg
        # 1. HKCU Run fallback (starts minimized to tray on login)
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run", 0, winreg.KEY_SET_VALUE) as key:
            winreg.SetValueEx(key, "OmniSync", 0, winreg.REG_SZ, f"{exe_cmd} --minimized")

        # 2. Windows Task Scheduler ONLOGON with HIGHEST (Admin) privileges (no UAC prompt on boot!)
        subprocess.run(
            ["schtasks", "/create", "/tn", "OmniSync", "/tr", f"{exe_cmd} --minimized", "/sc", "onlogon", "/rl", "highest", "/f"],
            capture_output=True, creationflags=0x08000000,
        )

        # 3. Right-click context menu: "Share / Send via OmniSync" on all files & folders
        for base_key in (r"Software\Classes\*\shell\SendViaOmniSync", r"Software\Classes\Directory\shell\SendViaOmniSync"):
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, base_key) as k:
                winreg.SetValueEx(k, None, 0, winreg.REG_SZ, "Share / Send via OmniSync")
                if getattr(sys, "frozen", False):
                    winreg.SetValueEx(k, "Icon", 0, winreg.REG_SZ, f"{sys.executable},0")
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, base_key + r"\command") as k:
                winreg.SetValueEx(k, None, 0, winreg.REG_SZ, f'{exe_cmd} --send "%1"')

        # 4. Windows "Send to" menu shortcut (%APPDATA%\Microsoft\Windows\SendTo\OmniSync.lnk)
        sendto_lnk = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "SendTo" / "OmniSync.lnk"
        if sendto_lnk.parent.exists():
            target = sys.executable if getattr(sys, "frozen", False) else sys.executable
            args_str = "--send" if getattr(sys, "frozen", False) else f'"{os.path.abspath(__file__)}" --send'
            ps_lnk = (
                f'$ws=New-Object -ComObject WScript.Shell;'
                f'$s=$ws.CreateShortcut("{sendto_lnk}");'
                f'$s.TargetPath="{target}";'
                f'$s.Arguments=\'{args_str}\';'
                f'$s.Save()'
            )
            subprocess.run(["powershell", "-NoProfile", "-Command", ps_lnk], capture_output=True, creationflags=0x08000000)
    except Exception:
        pass

    try:
        sendto_dir = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "SendTo"
        lnk_path = sendto_dir / "OmniSync.lnk"
        if sendto_dir.exists() and not lnk_path.exists():
            target = sys.executable
            args = "--send" if getattr(sys, "frozen", False) else f'"{os.path.abspath(__file__)}" --send'
            ico = get_resource_path("omnisync.ico")
            ps = (
                f'$s=(New-Object -ComObject WScript.Shell).CreateShortcut("{lnk_path}");'
                f'$s.TargetPath="{target}";$s.Arguments=\'{args}\';'
                f'if(Test-Path "{ico}"){{$s.IconLocation="{ico}"}};$s.Save()'
            )
            subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, creationflags=0x08000000)
    except Exception:
        pass


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def get_local_ips() -> list[str]:
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
                ips.append(ip)
    except Exception:
        pass
    return ips or ["127.0.0.1"]


def ensure_windows_firewall_rule() -> None:
    if not IS_WINDOWS:
        return
    try:
        for proto, port in (("UDP", UDP_DISCOVERY_PORT), ("TCP", TCP_DATA_PORT)):
            name = f"OmniSync {proto} {port}"
            chk = subprocess.run(
                ["netsh", "advfirewall", "firewall", "show", "rule", f"name={name}"],
                capture_output=True, text=True, creationflags=0x08000000,
            )
            if chk.returncode != 0:
                subprocess.run(
                    [
                        "netsh", "advfirewall", "firewall", "add", "rule",
                        f"name={name}", "dir=in", "action=allow", f"protocol={proto}", f"localport={port}",
                    ],
                    capture_output=True, creationflags=0x08000000,
                )
    except Exception:
        pass


def send_frame(sock: socket.socket, payload: dict[str, Any]) -> None:
    raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    header = struct.pack(">I", len(raw))
    sock.sendall(header + raw)


def recv_exact(sock: socket.socket, n: int) -> bytes | None:
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            return None
        buf.extend(chunk)
    return bytes(buf)


def recv_frame(sock: socket.socket) -> dict[str, Any] | None:
    header = recv_exact(sock, 4)
    if header is None:
        return None
    (length,) = struct.unpack(">I", header)
    if length == 0 or length > MAX_FRAME_BYTES:
        raise ValueError(f"Invalid frame length: {length}")
    raw = recv_exact(sock, length)
    if raw is None:
        return None
    return json.loads(raw.decode("utf-8"))


# ---------------------------------------------------------------------------
# Input Injection (Native Win32 SendInput)
# ---------------------------------------------------------------------------
if IS_WINDOWS:
    user32 = ctypes.windll.user32
    kernel32 = ctypes.windll.kernel32
    shell32 = ctypes.windll.shell32

    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.OpenClipboard.restype = wintypes.BOOL
    user32.CloseClipboard.argtypes = []
    user32.CloseClipboard.restype = wintypes.BOOL
    user32.EmptyClipboard.argtypes = []
    user32.EmptyClipboard.restype = wintypes.BOOL
    user32.GetClipboardData.argtypes = [wintypes.UINT]
    user32.GetClipboardData.restype = ctypes.c_void_p
    user32.SetClipboardData.argtypes = [wintypes.UINT, ctypes.c_void_p]
    user32.SetClipboardData.restype = ctypes.c_void_p
    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = ctypes.c_void_p
    kernel32.GlobalLock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [ctypes.c_void_p]
    kernel32.GlobalUnlock.restype = wintypes.BOOL
    LRESULT = ctypes.c_ssize_t

    user32.DefWindowProcW.argtypes = [wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM]
    user32.DefWindowProcW.restype = LRESULT
    user32.GetMessageW.argtypes = [ctypes.POINTER(wintypes.MSG), wintypes.HWND, wintypes.UINT, wintypes.UINT]
    user32.GetMessageW.restype = wintypes.BOOL
    user32.TranslateMessage.argtypes = [ctypes.POINTER(wintypes.MSG)]
    user32.DispatchMessageW.argtypes = [ctypes.POINTER(wintypes.MSG)]
    user32.AddClipboardFormatListener.argtypes = [wintypes.HWND]
    user32.RemoveClipboardFormatListener.argtypes = [wintypes.HWND]
    user32.DestroyWindow.argtypes = [wintypes.HWND]
    user32.OpenClipboard.argtypes = [wintypes.HWND]
    user32.GetClipboardData.argtypes = [wintypes.UINT]
    user32.GetClipboardData.restype = wintypes.HANDLE
    user32.SetClipboardData.argtypes = [wintypes.UINT, wintypes.HANDLE]
    kernel32.GlobalLock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalLock.restype = ctypes.c_void_p
    kernel32.GlobalUnlock.argtypes = [wintypes.HGLOBAL]
    kernel32.GlobalAlloc.argtypes = [wintypes.UINT, ctypes.c_size_t]
    kernel32.GlobalAlloc.restype = wintypes.HGLOBAL

    INPUT_MOUSE = 0
    INPUT_KEYBOARD = 1
    MOUSEEVENTF_MOVE = 0x0001
    MOUSEEVENTF_LEFTDOWN = 0x0002
    MOUSEEVENTF_LEFTUP = 0x0004
    MOUSEEVENTF_RIGHTDOWN = 0x0008
    MOUSEEVENTF_RIGHTUP = 0x0010
    MOUSEEVENTF_MIDDLEDOWN = 0x0020
    MOUSEEVENTF_MIDDLEUP = 0x0040
    MOUSEEVENTF_WHEEL = 0x0800
    MOUSEEVENTF_HWHEEL = 0x1000
    KEYEVENTF_EXTENDEDKEY = 0x0001
    KEYEVENTF_KEYUP = 0x0002
    KEYEVENTF_UNICODE = 0x0004

    ULONG_PTR = ctypes.POINTER(ctypes.c_ulong)

    class MOUSEINPUT(ctypes.Structure):
        _fields_ = [
            ("dx", wintypes.LONG), ("dy", wintypes.LONG),
            ("mouseData", wintypes.DWORD), ("dwFlags", wintypes.DWORD),
            ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR),
        ]

    class KEYBDINPUT(ctypes.Structure):
        _fields_ = [
            ("wVk", wintypes.WORD), ("wScan", wintypes.WORD),
            ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD),
            ("dwExtraInfo", ULONG_PTR),
        ]

    class HARDWAREINPUT(ctypes.Structure):
        _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD)]

    class _INPUT_UNION(ctypes.Union):
        _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

    class INPUT(ctypes.Structure):
        _fields_ = [("type", wintypes.DWORD), ("u", _INPUT_UNION)]

    VK_MAP = {
        "enter": 0x0D, "return": 0x0D, "ok": 0x0D, "backspace": 0x08, "tab": 0x09,
        "esc": 0x1B, "escape": 0x1B, "back": 0xA6, "space": 0x20,
        "up": 0x26, "down": 0x28, "left": 0x25, "right": 0x27,
        "ctrl": 0x11, "alt": 0x12, "shift": 0x10, "win": 0x5B, "home": 0xAC,
        "del": 0x2E, "delete": 0x2E, "end": 0x23, "pgup": 0x21, "pgdn": 0x22, "prtsc": 0x2C,
        "f1": 0x70, "f2": 0x71, "f3": 0x72, "f4": 0x73, "f5": 0x74, "f6": 0x75,
        "f7": 0x76, "f8": 0x77, "f9": 0x78, "f10": 0x79, "f11": 0x7A, "f12": 0x7B,
        "vol_up": 0xAF, "vol_down": 0xAE, "vol_mute": 0xAD,
        "play_pause": 0xB3, "next_track": 0xB0, "prev_track": 0xB1,
    }
    EXTENDED_VKS = {0x25, 0x26, 0x27, 0x28, 0x2E, 0x23, 0x21, 0x22, 0x5B, 0xA6, 0xAC}

    def _send_inputs(*inputs: INPUT) -> None:
        arr = (INPUT * len(inputs))(*inputs)
        user32.SendInput(len(inputs), arr, ctypes.sizeof(INPUT))

    class InputInjector:
        @staticmethod
        def mouse_move(dx: int, dy: int) -> None:
            inp = INPUT(type=INPUT_MOUSE)
            inp.u.mi = MOUSEINPUT(dx=int(dx), dy=int(dy), mouseData=0, dwFlags=MOUSEEVENTF_MOVE, time=0, dwExtraInfo=None)
            _send_inputs(inp)

        @staticmethod
        def mouse_btn(button: str, action: str) -> None:
            flags_map = {
                ("left", "down"): [MOUSEEVENTF_LEFTDOWN],
                ("left", "up"): [MOUSEEVENTF_LEFTUP],
                ("left", "click"): [MOUSEEVENTF_LEFTDOWN, MOUSEEVENTF_LEFTUP],
                ("right", "down"): [MOUSEEVENTF_RIGHTDOWN],
                ("right", "up"): [MOUSEEVENTF_RIGHTUP],
                ("right", "click"): [MOUSEEVENTF_RIGHTDOWN, MOUSEEVENTF_RIGHTUP],
                ("middle", "down"): [MOUSEEVENTF_MIDDLEDOWN],
                ("middle", "up"): [MOUSEEVENTF_MIDDLEUP],
                ("middle", "click"): [MOUSEEVENTF_MIDDLEDOWN, MOUSEEVENTF_MIDDLEUP],
            }
            flags = flags_map.get((button, action), [])
            if not flags:
                return
            inps = []
            for f in flags:
                inp = INPUT(type=INPUT_MOUSE)
                inp.u.mi = MOUSEINPUT(dx=0, dy=0, mouseData=0, dwFlags=f, time=0, dwExtraInfo=None)
                inps.append(inp)
            _send_inputs(*inps)

        @staticmethod
        def mouse_scroll(dx: int, dy: int) -> None:
            inps = []
            if dy:
                inp = INPUT(type=INPUT_MOUSE)
                inp.u.mi = MOUSEINPUT(dx=0, dy=0, mouseData=int(dy) * 120, dwFlags=MOUSEEVENTF_WHEEL, time=0, dwExtraInfo=None)
                inps.append(inp)
            if dx:
                inp = INPUT(type=INPUT_MOUSE)
                inp.u.mi = MOUSEINPUT(dx=0, dy=0, mouseData=int(dx) * 120, dwFlags=MOUSEEVENTF_HWHEEL, time=0, dwExtraInfo=None)
                inps.append(inp)
            if inps:
                _send_inputs(*inps)

        @staticmethod
        def key_text(text: str) -> None:
            inps = []
            for ch in text:
                if ch == "\n":
                    InputInjector.key_event("enter", "tap")
                    continue
                code = ord(ch)
                down = INPUT(type=INPUT_KEYBOARD)
                down.u.ki = KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE, time=0, dwExtraInfo=None)
                up = INPUT(type=INPUT_KEYBOARD)
                up.u.ki = KEYBDINPUT(wVk=0, wScan=code, dwFlags=KEYEVENTF_UNICODE | KEYEVENTF_KEYUP, time=0, dwExtraInfo=None)
                inps.extend([down, up])
            if inps:
                _send_inputs(*inps)

        @staticmethod
        def key_event(key: str, action: str) -> None:
            vk = VK_MAP.get(key.lower())
            if vk is None and len(key) == 1:
                vk = ord(key.upper())
            if vk is None:
                return
            ext = KEYEVENTF_EXTENDEDKEY if vk in EXTENDED_VKS else 0
            inps = []
            if action in ("down", "tap"):
                d = INPUT(type=INPUT_KEYBOARD)
                d.u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext, time=0, dwExtraInfo=None)
                inps.append(d)
            if action in ("up", "tap"):
                u = INPUT(type=INPUT_KEYBOARD)
                u.u.ki = KEYBDINPUT(wVk=vk, wScan=0, dwFlags=ext | KEYEVENTF_KEYUP, time=0, dwExtraInfo=None)
                inps.append(u)
            if inps:
                _send_inputs(*inps)

        @staticmethod
        def key_combo(keys: list[str]) -> None:
            for k in keys:
                InputInjector.key_event(k, "down")
            for k in reversed(keys):
                InputInjector.key_event(k, "up")
else:
    class InputInjector:  # type: ignore[no-redef]
        @staticmethod
        def mouse_move(dx: int, dy: int) -> None: pass
        @staticmethod
        def mouse_btn(button: str, action: str) -> None: pass
        @staticmethod
        def mouse_scroll(dx: int, dy: int) -> None: pass
        @staticmethod
        def key_text(text: str) -> None: pass
        @staticmethod
        def key_event(key: str, action: str) -> None: pass
        @staticmethod
        def key_combo(keys: list[str]) -> None: pass


# ---------------------------------------------------------------------------
# Event-Driven Clipboard + Win32 System Tray Icon
# ---------------------------------------------------------------------------
class ClipboardSyncManager:
    def __init__(
        self,
        on_local_change: Callable[[str, str], None],
        on_show_dashboard: Callable[[], None] | None = None,
        on_exit: Callable[[], None] | None = None,
    ) -> None:
        self._on_local_change = on_local_change
        self._on_show_dashboard = on_show_dashboard
        self._on_exit = on_exit
        self._lock = threading.Lock()
        self._last_hash: str = ""
        self._stop = threading.Event()
        self._hwnd: Any = None

    def apply_remote(self, text: str, text_hash: str) -> None:
        with self._lock:
            if text_hash == self._last_hash:
                return
            self._last_hash = text_hash
        self._set_clipboard_text(text)

    def _handle_local_text(self, text: str | None) -> None:
        if not text:
            return
        h = sha256_text(text)
        with self._lock:
            if h == self._last_hash:
                return
            self._last_hash = h
        self._on_local_change(text, h)

    if IS_WINDOWS:
        @staticmethod
        def _get_clipboard_text() -> str | None:
            try:
                import pyperclip
                return pyperclip.paste()
            except Exception:
                pass
            CF_UNICODETEXT = 13
            if not user32.OpenClipboard(None):
                return None
            try:
                handle = user32.GetClipboardData(CF_UNICODETEXT)
                if not handle:
                    return None
                ptr = kernel32.GlobalLock(handle)
                if not ptr:
                    return None
                try:
                    return ctypes.wstring_at(ptr)
                finally:
                    kernel32.GlobalUnlock(handle)
            finally:
                user32.CloseClipboard()

        @staticmethod
        def _set_clipboard_text(text: str) -> None:
            try:
                import pyperclip
                pyperclip.copy(text)
                return
            except Exception:
                pass
            CF_UNICODETEXT = 13
            GMEM_MOVEABLE = 0x0002
            data = text.encode("utf-16-le") + b"\x00\x00"
            for _ in range(5):
                if user32.OpenClipboard(None):
                    break
                time.sleep(0.02)
            else:
                return
            try:
                user32.EmptyClipboard()
                h_mem = kernel32.GlobalAlloc(GMEM_MOVEABLE, len(data))
                if not h_mem:
                    return
                ptr = kernel32.GlobalLock(h_mem)
                if not ptr:
                    return
                try:
                    ctypes.memmove(ptr, data, len(data))
                finally:
                    kernel32.GlobalUnlock(h_mem)
                user32.SetClipboardData(CF_UNICODETEXT, h_mem)
            finally:
                user32.CloseClipboard()

        def start(self) -> None:
            threading.Thread(target=self._win32_message_loop, daemon=True, name="ClipboardTrayWin32").start()

        def _win32_message_loop(self) -> None:
            WM_CLIPBOARDUPDATE = 0x031D
            WM_USER = 0x0400
            WM_TRAY = WM_USER + 1
            WM_LBUTTONDBLCLK = 0x0203
            WM_RBUTTONUP = 0x0205
            NIM_ADD = 0x00000000
            NIM_DELETE = 0x00000002
            NIF_MESSAGE = 0x00000001
            NIF_ICON = 0x00000002
            NIF_TIP = 0x00000004
            TPM_BOTTOMALIGN = 0x0020
            TPM_LEFTALIGN = 0x0000
            TPM_RETURNCMD = 0x0100
            IDI_APPLICATION = 32512
            IMAGE_ICON = 1
            LR_LOADFROMFILE = 0x0010
            ID_SHOW = 1000
            ID_EXIT = 1001
            ID_LOG = 1002
            ID_OPEN_RECV = 1003
            ID_SEND_CLIP = 1004
            ID_SEND_FILE = 1005

            class NOTIFYICONDATAW(ctypes.Structure):
                _fields_ = [
                    ("cbSize", wintypes.DWORD), ("hWnd", wintypes.HWND),
                    ("uID", wintypes.UINT), ("uFlags", wintypes.UINT),
                    ("uCallbackMessage", wintypes.UINT), ("hIcon", wintypes.HICON),
                    ("szTip", wintypes.WCHAR * 128), ("dwState", wintypes.DWORD),
                    ("dwStateMask", wintypes.DWORD), ("szInfo", wintypes.WCHAR * 256),
                    ("uTimeoutOrVersion", wintypes.UINT), ("szInfoTitle", wintypes.WCHAR * 64),
                    ("dwInfoFlags", wintypes.DWORD),
                ]

            WNDPROC = ctypes.WINFUNCTYPE(LRESULT, wintypes.HWND, wintypes.UINT, wintypes.WPARAM, wintypes.LPARAM)

            def wnd_proc(hwnd: Any, msg: int, wparam: int, lparam: int) -> int:
                if msg == WM_CLIPBOARDUPDATE:
                    self._handle_local_text(self._get_clipboard_text())
                    return 0
                if msg == WM_TRAY:
                    if lparam == WM_LBUTTONDBLCLK and self._on_show_dashboard:
                        self._on_show_dashboard()
                        return 0
                    if lparam == WM_RBUTTONUP:
                        pt = wintypes.POINT()
                        user32.GetCursorPos(ctypes.byref(pt))
                        menu = user32.CreatePopupMenu()
                        user32.AppendMenuW(menu, 0x0000, ID_SHOW, "Open OmniSync Dashboard")
                        user32.AppendMenuW(menu, 0x0000, ID_SEND_CLIP, "Send Clipboard Now")
                        user32.AppendMenuW(menu, 0x0000, ID_SEND_FILE, "Send File(s)...")
                        user32.AppendMenuW(menu, 0x0000, ID_OPEN_RECV, "Open Received Files")
                        user32.AppendMenuW(menu, 0x0000, ID_LOG, "Open OmniSync Log")
                        user32.AppendMenuW(menu, 0x0000, ID_EXIT, "Exit OmniSync")
                        user32.SetForegroundWindow(hwnd)
                        cmd = user32.TrackPopupMenu(menu, TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_RETURNCMD, pt.x, pt.y, 0, hwnd, None)
                        user32.DestroyMenu(menu)
                        if cmd == ID_SHOW and self._on_show_dashboard:
                            self._on_show_dashboard()
                        elif cmd == ID_SEND_CLIP:
                            txt = self._get_clipboard_text()
                            if txt:
                                self._on_local_change(txt, sha256_text(txt))
                        elif cmd == ID_SEND_FILE:
                            send_ipc({"type": "ipc_pick_send"})
                        elif cmd == ID_OPEN_RECV:
                            recv_dir = Path.home() / "Downloads" / "OmniSync"
                            recv_dir.mkdir(parents=True, exist_ok=True)
                            os.startfile(str(recv_dir))
                        elif cmd == ID_LOG:
                            log_path = str(Path(os.environ.get("LOCALAPPDATA", ".")) / "OmniSync" / "omnisync.log")
                            os.startfile(log_path)
                        elif cmd == ID_EXIT:
                            if self._on_exit:
                                self._on_exit()
                            user32.PostQuitMessage(0)
                        return 0
                return user32.DefWindowProcW(hwnd, msg, wparam, lparam)

            self._wnd_proc_ref = WNDPROC(wnd_proc)

            class WNDCLASSW(ctypes.Structure):
                _fields_ = [
                    ("style", wintypes.UINT), ("lpfnWndProc", WNDPROC),
                    ("cbClsExtra", ctypes.c_int), ("cbWndExtra", ctypes.c_int),
                    ("hInstance", wintypes.HINSTANCE), ("hIcon", wintypes.HICON),
                    ("hCursor", wintypes.HICON), ("hbrBackground", wintypes.HBRUSH),
                    ("lpszMenuName", wintypes.LPCWSTR), ("lpszClassName", wintypes.LPCWSTR),
                ]

            h_inst = kernel32.GetModuleHandleW(None)
            cls_name = "OmniSyncTrayAndClip"
            wc = WNDCLASSW()
            wc.lpfnWndProc = self._wnd_proc_ref
            wc.hInstance = h_inst
            wc.lpszClassName = cls_name
            user32.RegisterClassW(ctypes.byref(wc))

            hwnd = user32.CreateWindowExW(0, cls_name, "OmniSync", 0, 0, 0, 0, 0, None, None, h_inst, None)
            self._hwnd = hwnd
            user32.AddClipboardFormatListener(hwnd)

            ico_path = get_resource_path("omnisync.ico")
            h_icon = user32.LoadImageW(None, ico_path, IMAGE_ICON, 0, 0, LR_LOADFROMFILE) if os.path.exists(ico_path) else None
            if not h_icon:
                h_icon = user32.LoadIconW(None, ctypes.cast(IDI_APPLICATION, wintypes.LPCWSTR))

            nid = NOTIFYICONDATAW()
            nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
            nid.hWnd = hwnd
            nid.uID = 1
            nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
            nid.uCallbackMessage = WM_TRAY
            nid.hIcon = h_icon
            nid.szTip = "OmniSync (Double-click for Dashboard)"
            shell32.Shell_NotifyIconW(NIM_ADD, ctypes.byref(nid))

            msg = wintypes.MSG()
            while not self._stop.is_set() and user32.GetMessageW(ctypes.byref(msg), hwnd, 0, 0) > 0:
                user32.TranslateMessage(ctypes.byref(msg))
                user32.DispatchMessageW(ctypes.byref(msg))

            shell32.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(nid))
            user32.RemoveClipboardFormatListener(hwnd)
            user32.DestroyWindow(hwnd)
    else:
        @staticmethod
        def _set_clipboard_text(text: str) -> None:
            pass

        def start(self) -> None:
            pass

    def stop(self) -> None:
        self._stop.set()
        if IS_WINDOWS and self._hwnd:
            user32.PostMessageW(self._hwnd, 0x0012, 0, 0)


# ---------------------------------------------------------------------------
# Dark Dashboard & "Send File via OmniSync" Device Picker GUI (Tkinter)
# ---------------------------------------------------------------------------
class OmniSyncUI:
    def __init__(self, server: "OmniSyncServer") -> None:
        self.server = server
        self.q: queue.Queue[tuple[str, Any]] = queue.Queue()
        self.root: Any = None
        self.pages: dict[str, Any] = {}
        self.nav_btns: dict[str, Any] = {}
        self.active_page = "Devices"
        self.connected_box: Any = None
        self.avail_box: Any = None
        self.clip_box: Any = None
        self.log_box: Any = None
        self.status_lbl: Any = None
        self.ip_entry: Any = None
        self.text_entry: Any = None
        self.save_dir_lbl: Any = None
        self.clip_logs: list[dict[str, Any]] = load_clip_logs()

    def post(self, kind: str, data: Any = None) -> None:
        self.q.put((kind, data))

    def _switch_page(self, name: str) -> None:
        self.active_page = name
        for k, frame in self.pages.items():
            if k == name:
                frame.pack(fill="both", expand=True)
            else:
                frame.pack_forget()
        for k, btn in self.nav_btns.items():
            if k == name:
                btn.configure(fg_color=("#2563EB", "#1D4ED8"), text_color="#FFFFFF")
            else:
                btn.configure(fg_color="transparent", text_color=("#334155", "#CBD5E1"))

    def run(self, show_initially: bool = True) -> None:
        if not HAS_TK:
            while True:
                time.sleep(1)

        ctk.set_appearance_mode(self.server.settings.get("theme", "dark"))
        ctk.set_default_color_theme("blue")

        self.root = ctk.CTk()
        if not show_initially:
            try:
                self.root.attributes("-alpha", 0.0)
            except Exception:
                pass
            self.root.withdraw()
        self.root.title(f"OmniSync — {DEVICE_NAME}")
        self.root.geometry("820x600")
        self.root.minsize(720, 520)

        ico = get_resource_path("omnisync.ico")
        if os.path.exists(ico):
            try:
                self.root.iconbitmap(ico)
            except Exception:
                pass
        self.root.protocol("WM_DELETE_WINDOW", self.hide_dashboard)

        # Native Windows 11 Dark Title Bar
        if IS_WINDOWS and show_initially:
            try:
                self.root.update_idletasks()
                hwnd = ctypes.windll.user32.GetParent(self.root.winfo_id())
                val = ctypes.c_int(1 if self.server.settings.get("theme", "dark") == "dark" else 0)
                ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(val), ctypes.sizeof(val))
            except Exception:
                pass

        # Main horizontal shell: Sidebar + Content
        shell = ctk.CTkFrame(self.root, corner_radius=0, fg_color=("#F1F5F9", "#0B1120"))
        shell.pack(fill="both", expand=True)

        sidebar = ctk.CTkFrame(shell, width=185, corner_radius=0, fg_color=("#E2E8F0", "#0F172A"))
        sidebar.pack(side="left", fill="y")
        sidebar.pack_propagate(False)

        brand = ctk.CTkFrame(sidebar, fg_color="transparent")
        brand.pack(fill="x", padx=16, pady=(20, 14))
        ctk.CTkLabel(brand, text="OmniSync", font=ctk.CTkFont(family="Segoe UI", size=20, weight="bold")).pack(anchor="w")
        self.status_lbl = ctk.CTkLabel(
            brand,
            text="● Ready • Background",
            text_color="#10B981",
            font=ctk.CTkFont(family="Segoe UI", size=11, weight="bold"),
        )
        self.status_lbl.pack(anchor="w", pady=(2, 0))

        nav_items = [
            ("Devices", "📱  Devices"),
            ("Clipboard", "📋  Clipboard"),
            ("Files", "📁  Files"),
            ("Remote", "🎛️  Remote"),
            ("Settings", "⚙️  Settings"),
            ("Log", "📜  Activity Log"),
        ]
        for key, label in nav_items:
            btn = ctk.CTkButton(
                sidebar,
                text=label,
                anchor="w",
                height=38,
                corner_radius=8,
                font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"),
                hover_color=("#CBD5E1", "#1E293B"),
                command=lambda k=key: self._switch_page(k),
            )
            btn.pack(fill="x", padx=12, pady=3)
            self.nav_btns[key] = btn

        ctk.CTkButton(
            sidebar,
            text="⏻  Quit OmniSync",
            height=36,
            corner_radius=8,
            fg_color=("#FEE2E2", "#3F151A"),
            hover_color=("#FECACA", "#5B1E24"),
            text_color=("#DC2626", "#F87171"),
            font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"),
            command=lambda: os._exit(0),
        ).pack(side="bottom", fill="x", padx=12, pady=16)

        # Right content area
        right = ctk.CTkFrame(shell, fg_color="transparent")
        right.pack(side="right", fill="both", expand=True, padx=16, pady=14)

        ips_str = ", ".join(get_local_ips())
        top_bar = ctk.CTkFrame(right, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        top_bar.pack(fill="x", pady=(0, 12))
        ctk.CTkLabel(
            top_bar,
            text=f"This PC: {DEVICE_NAME}   •   IP: {ips_str}   •   TCP :{TCP_DATA_PORT}",
            font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"),
            text_color=("#0284C7", "#38BDF8"),
        ).pack(side="left", padx=14, pady=10)

        page_host = ctk.CTkFrame(right, fg_color="transparent")
        page_host.pack(fill="both", expand=True)

        # --- Page 1: Devices ---
        p_dev = ctk.CTkFrame(page_host, fg_color="transparent")
        self.pages["Devices"] = p_dev

        action_card = ctk.CTkFrame(p_dev, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        action_card.pack(fill="x", pady=(0, 10))
        ctk.CTkButton(
            action_card,
            text="🔍 Scan LAN & BT",
            width=140,
            height=34,
            corner_radius=8,
            font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"),
            command=lambda: threading.Thread(target=self.server.discover_all_desktop, daemon=True).start(),
        ).pack(side="left", padx=10, pady=10)
        self.ip_entry = ctk.CTkEntry(action_card, placeholder_text="Enter IP (e.g. 192.168.43.1)", height=34)
        self.ip_entry.insert(0, "192.168.43.")
        self.ip_entry.pack(side="left", fill="x", expand=True, padx=(0, 8), pady=10)
        ctk.CTkButton(
            action_card,
            text="Connect IP",
            width=110,
            height=34,
            corner_radius=8,
            fg_color="#10B981",
            hover_color="#059669",
            text_color="#000000",
            font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"),
            command=lambda: threading.Thread(target=self.server.connect_to_ip, args=(self.ip_entry.get().strip(),), daemon=True).start(),
        ).pack(side="left", padx=(0, 10), pady=10)

        ctk.CTkLabel(p_dev, text="Connected Devices", font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"), text_color="#10B981").pack(anchor="w", pady=(2, 4))
        self.connected_box = ctk.CTkScrollableFrame(p_dev, height=130, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        self.connected_box.pack(fill="x", pady=(0, 10))

        ctk.CTkLabel(p_dev, text="Available LAN & Bluetooth Devices", font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"), text_color=("#0284C7", "#38BDF8")).pack(anchor="w", pady=(2, 4))
        self.avail_box = ctk.CTkScrollableFrame(p_dev, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        self.avail_box.pack(fill="both", expand=True)

        # --- Page 2: Clipboard (with Retained Logs & Copy Button) ---
        p_clip = ctk.CTkFrame(page_host, fg_color="transparent")
        self.pages["Clipboard"] = p_clip

        clip_hdr = ctk.CTkFrame(p_clip, fg_color="transparent")
        clip_hdr.pack(fill="x", pady=(0, 8))
        ctk.CTkButton(
            clip_hdr,
            text="📋 Send Current Clipboard Now",
            height=38,
            corner_radius=8,
            font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"),
            command=self._send_clip_now,
        ).pack(side="left", fill="x", expand=True, padx=(0, 8))
        ctk.CTkButton(
            clip_hdr,
            text="Clear Logs",
            width=100,
            height=38,
            corner_radius=8,
            fg_color=("#E2E8F0", "#334155"),
            hover_color=("#CBD5E1", "#475569"),
            text_color=("#0F172A", "#F8FAFC"),
            command=self._clear_clip_logs,
        ).pack(side="right")

        ctk.CTkLabel(p_clip, text="Synced Clipboard Logs (Saved Across Restarts)", font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"), text_color=("#64748B", "#94A3B8")).pack(anchor="w", pady=(0, 4))
        self.clip_box = ctk.CTkScrollableFrame(p_clip, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        self.clip_box.pack(fill="both", expand=True)
        self._render_clip_logs()

        # --- Page 3: Files ---
        p_files = ctk.CTkFrame(page_host, fg_color="transparent")
        self.pages["Files"] = p_files
        f_card = ctk.CTkFrame(p_files, corner_radius=12, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        f_card.pack(fill="x", pady=4)
        ctk.CTkButton(
            f_card,
            text="📤  Pick & Send File(s) to Connected Device...",
            height=46,
            corner_radius=10,
            fg_color="#10B981",
            hover_color="#059669",
            text_color="#000000",
            font=ctk.CTkFont(family="Segoe UI", size=14, weight="bold"),
            command=self._pick_and_send,
        ).pack(fill="x", padx=16, pady=(16, 10))
        ctk.CTkButton(
            f_card,
            text="📂  Open Received Files Folder",
            height=38,
            corner_radius=8,
            fg_color=("#E2E8F0", "#334155"),
            hover_color=("#CBD5E1", "#475569"),
            text_color=("#0F172A", "#F8FAFC"),
            font=ctk.CTkFont(family="Segoe UI", size=13),
            command=self._open_received,
        ).pack(fill="x", padx=16, pady=(0, 10))
        ctk.CTkLabel(
            f_card,
            text="Tip: Right-click any file in Windows Explorer → Send via OmniSync for instant transfer.",
            font=ctk.CTkFont(family="Segoe UI", size=12),
            text_color=("#64748B", "#94A3B8"),
        ).pack(anchor="w", padx=16, pady=(0, 14))

        # --- Page 4: Remote ---
        p_rem = ctk.CTkFrame(page_host, fg_color="transparent")
        self.pages["Remote"] = p_rem
        txt_card = ctk.CTkFrame(p_rem, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        txt_card.pack(fill="x", pady=(0, 10))
        self.text_entry = ctk.CTkEntry(txt_card, placeholder_text="Type text to send to connected device...", height=36)
        self.text_entry.pack(side="left", fill="x", expand=True, padx=10, pady=10)
        ctk.CTkButton(txt_card, text="Send Text", width=100, height=36, corner_radius=8, command=self._send_text_box).pack(side="right", padx=(0, 10), pady=10)

        def add_btn_group(title: str, items: list[tuple[str, Callable[[], None]]]) -> None:
            grp = ctk.CTkFrame(p_rem, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
            grp.pack(fill="x", pady=(0, 10))
            ctk.CTkLabel(grp, text=title, font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"), text_color=("#0284C7", "#38BDF8")).pack(anchor="w", padx=12, pady=(8, 4))
            row = ctk.CTkFrame(grp, fg_color="transparent")
            row.pack(fill="x", padx=10, pady=(0, 10))
            for lbl, fn in items:
                ctk.CTkButton(
                    row,
                    text=lbl,
                    height=34,
                    corner_radius=8,
                    fg_color=("#E2E8F0", "#334155"),
                    hover_color=("#CBD5E1", "#475569"),
                    text_color=("#0F172A", "#F8FAFC"),
                    command=fn,
                ).pack(side="left", expand=True, fill="x", padx=3)

        add_btn_group("Media & Volume", [
            ("Vol -", lambda: self.server.send_remote_packet({"type": "key_event", "key": "vol_down", "action": "tap"})),
            ("Mute", lambda: self.server.send_remote_packet({"type": "key_event", "key": "vol_mute", "action": "tap"})),
            ("Vol +", lambda: self.server.send_remote_packet({"type": "key_event", "key": "vol_up", "action": "tap"})),
            ("Play/Pause", lambda: self.server.send_remote_packet({"type": "key_event", "key": "play_pause", "action": "tap"})),
            ("Next", lambda: self.server.send_remote_packet({"type": "key_event", "key": "next_track", "action": "tap"})),
        ])
        add_btn_group("Shortcuts & Brightness", [
            ("Copy", lambda: self.server.send_remote_packet({"type": "key_combo", "keys": ["ctrl", "c"]})),
            ("Paste", lambda: self.server.send_remote_packet({"type": "key_combo", "keys": ["ctrl", "v"]})),
            ("Alt+Tab", lambda: self.server.send_remote_packet({"type": "key_combo", "keys": ["alt", "tab"]})),
            ("Bright +", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "bright_up"})),
            ("Bright -", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "bright_down"})),
        ])
        add_btn_group("Remote Phone Toggles", [
            ("Hotspot", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "hotspot"})),
            ("Tether", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "tethering"})),
            ("Data", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "mobile_data"})),
            ("Bluetooth", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "bluetooth"})),
            ("Wi-Fi", lambda: self.server.send_remote_packet({"type": "remote_toggle", "feature": "wifi"})),
        ])

        # --- Page 5: Settings ---
        p_set = ctk.CTkScrollableFrame(page_host, fg_color="transparent")
        self.pages["Settings"] = p_set

        def make_setting_card(title: str) -> Any:
            c = ctk.CTkFrame(p_set, corner_radius=10, fg_color=("#FFFFFF", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
            c.pack(fill="x", pady=(0, 10))
            ctk.CTkLabel(c, text=title, font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"), text_color=("#0284C7", "#38BDF8")).pack(anchor="w", padx=14, pady=(10, 6))
            return c

        c_app = make_setting_card("Appearance")
        r_th = ctk.CTkFrame(c_app, fg_color="transparent")
        r_th.pack(fill="x", padx=14, pady=(0, 12))
        ctk.CTkLabel(r_th, text="Theme Mode", font=ctk.CTkFont(family="Segoe UI", size=12)).pack(side="left")
        theme_seg = ctk.CTkSegmentedButton(
            r_th,
            values=["Dark", "Light"],
            command=lambda v: self._update_setting("theme", v.lower(), apply_theme=True),
        )
        theme_seg.set("Dark" if self.server.settings.get("theme", "dark") == "dark" else "Light")
        theme_seg.pack(side="right")

        c_net = make_setting_card("Network & Discovery")
        r_sc = ctk.CTkFrame(c_net, fg_color="transparent")
        r_sc.pack(fill="x", padx=14, pady=(0, 8))
        ctk.CTkLabel(r_sc, text="Auto-Scan Interval", font=ctk.CTkFont(family="Segoe UI", size=12)).pack(side="left")
        scan_seg = ctk.CTkSegmentedButton(
            r_sc,
            values=["5s", "10s", "15s", "30s"],
            command=lambda v: self._update_setting("scan_interval", int(v.rstrip("s"))),
        )
        scan_seg.set(f"{self.server.settings.get('scan_interval', 15)}s")
        scan_seg.pack(side="right")

        sw_auto_scan = ctk.CTkSwitch(
            c_net, text="Auto-Scan Nearby Devices",
            command=lambda: self._update_setting("auto_scan", bool(sw_auto_scan.get())),
        )
        if self.server.settings.get("auto_scan", True):
            sw_auto_scan.select()
        sw_auto_scan.pack(anchor="w", padx=14, pady=4)

        sw_pref_lan = ctk.CTkSwitch(
            c_net, text="Prefer Wi-Fi / LAN over Bluetooth",
            command=lambda: self._update_setting("prefer_lan", bool(sw_pref_lan.get())),
        )
        if self.server.settings.get("prefer_lan", True):
            sw_pref_lan.select()
        sw_pref_lan.pack(anchor="w", padx=14, pady=(4, 12))

        c_cf = make_setting_card("Clipboard, Files & Notifications")
        sw_clip = ctk.CTkSwitch(
            c_cf, text="Auto-Sync Clipboard",
            command=lambda: self._update_setting("auto_sync_clipboard", bool(sw_clip.get())),
        )
        if self.server.settings.get("auto_sync_clipboard", True):
            sw_clip.select()
        sw_clip.pack(anchor="w", padx=14, pady=4)

        sw_acc = ctk.CTkSwitch(
            c_cf, text="Auto-Accept Incoming Files",
            command=lambda: self._update_setting("auto_accept_files", bool(sw_acc.get())),
        )
        if self.server.settings.get("auto_accept_files", True):
            sw_acc.select()
        sw_acc.pack(anchor="w", padx=14, pady=4)

        sw_fnotif = ctk.CTkSwitch(
            c_cf, text="File Transfer Notifications",
            command=lambda: self._update_setting("file_notifications", bool(sw_fnotif.get())),
        )
        if self.server.settings.get("file_notifications", True):
            sw_fnotif.select()
        sw_fnotif.pack(anchor="w", padx=14, pady=4)

        r_dir = ctk.CTkFrame(c_cf, fg_color="transparent")
        r_dir.pack(fill="x", padx=14, pady=(6, 12))
        self.save_dir_lbl = ctk.CTkLabel(r_dir, text=f"Save Folder: {self.server.settings.get('save_dir')}", font=ctk.CTkFont(family="Segoe UI", size=11), text_color=("#64748B", "#94A3B8"))
        self.save_dir_lbl.pack(side="left", fill="x", expand=True)
        ctk.CTkButton(r_dir, text="Browse...", width=90, height=28, command=self._choose_save_dir).pack(side="right")

        # --- Page 6: Activity Log ---
        p_log = ctk.CTkFrame(page_host, fg_color="transparent")
        self.pages["Log"] = p_log
        self.log_box = ctk.CTkTextbox(p_log, corner_radius=10, font=ctk.CTkFont(family="Consolas", size=12))
        self.log_box.pack(fill="both", expand=True)
        self.log_box.configure(state="disabled")

        self._switch_page("Devices")

        if not show_initially:
            self.root.withdraw()
            self.root.after(100, self.root.withdraw)
            self.root.after(500, self.root.withdraw)
        else:
            threading.Thread(target=self.server.discover_all_desktop, daemon=True).start()

        self.root.after(150, self._poll_queue)
        self.root.mainloop()

    def _update_setting(self, key: str, value: Any, apply_theme: bool = False) -> None:
        self.server.settings[key] = value
        save_desktop_settings(self.server.settings)
        if apply_theme:
            ctk.set_appearance_mode(str(value))

    def _choose_save_dir(self) -> None:
        d = filedialog.askdirectory(title="Select OmniSync Save Folder")
        if d:
            self._update_setting("save_dir", d)
            if self.save_dir_lbl:
                self.save_dir_lbl.configure(text=f"Save Folder: {d}")

    def _copy_text_to_clipboard(self, text: str) -> None:
        try:
            self.root.clipboard_clear()
            self.root.clipboard_append(text)
            self.root.update()
            if self.status_lbl:
                self.status_lbl.configure(text="● Copied to Clipboard ✓")
        except Exception:
            pass

    def _clear_clip_logs(self) -> None:
        self.clip_logs.clear()
        save_clip_logs(self.clip_logs)
        self._render_clip_logs()

    def _render_clip_logs(self) -> None:
        if not self.clip_box:
            return
        for w in self.clip_box.winfo_children():
            w.destroy()
        if not self.clip_logs:
            ctk.CTkLabel(self.clip_box, text="No synced clipboard logs yet.", text_color=("#64748B", "#94A3B8")).pack(pady=24)
            return
        for entry in self.clip_logs:
            row = ctk.CTkFrame(self.clip_box, corner_radius=8, fg_color=("#F8FAFC", "#0F172A"), border_width=1, border_color=("#E2E8F0", "#334155"))
            row.pack(fill="x", padx=6, pady=4)
            left = ctk.CTkFrame(row, fg_color="transparent")
            left.pack(side="left", fill="both", expand=True, padx=10, pady=8)
            ctk.CTkLabel(
                left,
                text=f"{entry.get('source', 'Synced')}  •  {entry.get('time', '')}",
                font=ctk.CTkFont(family="Segoe UI", size=11, weight="bold"),
                text_color="#10B981",
            ).pack(anchor="w")
            preview = entry.get("text", "").replace("\n", " ")[:180]
            ctk.CTkLabel(
                left,
                text=preview,
                font=ctk.CTkFont(family="Segoe UI", size=12),
                justify="left",
                wraplength=430,
            ).pack(anchor="w", pady=(2, 0))
            ctk.CTkButton(
                row,
                text="Copy",
                width=68,
                height=30,
                corner_radius=6,
                command=lambda t=entry.get("text", ""): self._copy_text_to_clipboard(t),
            ).pack(side="right", padx=10, pady=8)

    def _render_connected_peers(self, peers: list[tuple[socket.socket, str]]) -> None:
        if not self.connected_box:
            return
        for w in self.connected_box.winfo_children():
            w.destroy()
        if not peers:
            ctk.CTkLabel(self.connected_box, text="No devices connected yet. Scan or connect from your phone.", text_color=("#64748B", "#94A3B8")).pack(pady=18)
            return
        for sock, label in peers:
            row = ctk.CTkFrame(self.connected_box, corner_radius=8, fg_color=("#F8FAFC", "#0F172A"))
            row.pack(fill="x", padx=6, pady=3)
            ctk.CTkLabel(row, text=f"●  {label}", font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"), text_color="#10B981").pack(side="left", padx=10, pady=8)
            ctk.CTkButton(
                row,
                text="Disconnect",
                width=90,
                height=28,
                corner_radius=6,
                fg_color=("#FEE2E2", "#3F151A"),
                hover_color=("#FECACA", "#5B1E24"),
                text_color=("#DC2626", "#F87171"),
                command=lambda s=sock: self._disconnect_sock(s),
            ).pack(side="right", padx=8, pady=6)

    def _disconnect_sock(self, sock: socket.socket) -> None:
        try:
            sock.close()
        except OSError:
            pass

    def _render_avail_peers(self, items: list[tuple[str, str]]) -> None:
        if not self.avail_box:
            return
        for w in self.avail_box.winfo_children():
            w.destroy()
        if not items:
            ctk.CTkLabel(self.avail_box, text="No nearby devices found. Click Scan LAN & BT.", text_color=("#64748B", "#94A3B8")).pack(pady=18)
            return
        for name, addr in items:
            row = ctk.CTkFrame(self.avail_box, corner_radius=8, fg_color=("#F8FAFC", "#0F172A"))
            row.pack(fill="x", padx=6, pady=3)
            ctk.CTkLabel(row, text=f"{name}  ({addr})", font=ctk.CTkFont(family="Segoe UI", size=12)).pack(side="left", padx=10, pady=8)
            if "." in addr:
                ctk.CTkButton(
                    row,
                    text="Connect",
                    width=84,
                    height=28,
                    corner_radius=6,
                    command=lambda ip=addr: threading.Thread(target=self.server.connect_to_ip, args=(ip,), daemon=True).start(),
                ).pack(side="right", padx=8, pady=6)

    def _send_text_box(self) -> None:
        txt = self.text_entry.get()
        if txt:
            self.server.send_remote_packet({"type": "key_text", "text": txt})
            self.text_entry.delete(0, "end")

    def _send_clip_now(self) -> None:
        if IS_WINDOWS:
            txt = self.server.clipboard._get_clipboard_text()
            if txt:
                self.server._broadcast_clipboard(txt, sha256_text(txt))

    def hide_dashboard(self) -> None:
        if self.root:
            self.root.withdraw()

    def show_dashboard(self) -> None:
        if self.root:
            try:
                self.root.attributes("-alpha", 1.0)
            except Exception:
                pass
            self.root.deiconify()
            self.root.lift()
            self.root.focus_force()
            threading.Thread(target=self.server.discover_all_desktop, daemon=True).start()

    def _open_received(self) -> None:
        d = Path(self.server.settings.get("save_dir") or (Path.home() / "Downloads" / "OmniSync"))
        d.mkdir(parents=True, exist_ok=True)
        os.startfile(str(d))

    def _pick_and_send(self) -> None:
        paths = filedialog.askopenfilenames(title="Select file(s) to send via OmniSync")
        if paths:
            self.open_send_dialog(list(paths))

    def open_send_dialog(self, paths: list[str]) -> None:
        if not self.root:
            return
        win = ctk.CTkToplevel(self.root)
        win.title("Send via OmniSync")
        win.geometry("500x440")
        win.minsize(460, 400)
        win.attributes("-topmost", True)
        ico = get_resource_path("omnisync.ico")
        if os.path.exists(ico):
            try:
                win.after(50, lambda: win.iconbitmap(ico))
            except Exception:
                pass

        names = ", ".join(os.path.basename(p) for p in paths)
        ctk.CTkLabel(
            win,
            text=f"Files ({len(paths)}): {names}",
            text_color=("#0284C7", "#38BDF8"),
            font=ctk.CTkFont(family="Segoe UI", size=13, weight="bold"),
            wraplength=450,
            justify="left",
        ).pack(fill="x", padx=16, pady=(14, 4))
        ctk.CTkLabel(win, text="Select target device(s):", text_color=("#64748B", "#94A3B8"), font=ctk.CTkFont(family="Segoe UI", size=12), anchor="w").pack(fill="x", padx=16)

        # Pack bottom controls FIRST so they never get pushed off-screen on DPI scaling
        row = ctk.CTkFrame(win, fg_color="transparent")
        row.pack(side="bottom", fill="x", padx=16, pady=(0, 14))
        pbar = ctk.CTkProgressBar(win)
        pbar.set(0)
        pbar.pack(side="bottom", fill="x", padx=16, pady=(4, 10))
        prog_lbl = ctk.CTkLabel(win, text="", text_color="#10B981", font=ctk.CTkFont(family="Segoe UI", size=12))
        prog_lbl.pack(side="bottom", fill="x", padx=16)

        box = ctk.CTkScrollableFrame(win, corner_radius=8, fg_color=("#F8FAFC", "#1E293B"), border_width=1, border_color=("#CBD5E1", "#334155"))
        box.pack(fill="both", expand=True, padx=16, pady=8)

        checks: list[tuple[socket.socket, tk.BooleanVar]] = []

        def refresh_devices() -> None:
            for w in box.winfo_children():
                w.destroy()
            checks.clear()
            peers = self.server.get_connected_snapshot()
            if not peers:
                ctk.CTkLabel(box, text="No devices connected yet.\nConnect in Devices tab (or from phone) and click Refresh.", text_color="#EF4444").pack(pady=20)
            else:
                for sock, label in peers:
                    var = tk.BooleanVar(value=True)
                    cb = ctk.CTkCheckBox(box, text=label, variable=var, font=ctk.CTkFont(family="Segoe UI", size=12))
                    cb.pack(fill="x", padx=8, pady=5)
                    checks.append((sock, var))

        refresh_devices()

        cancel_ev = threading.Event()
        ctk.CTkButton(row, text="↻ Refresh", width=95, fg_color=("#E2E8F0", "#334155"), text_color=("#0F172A", "#F8FAFC"), command=refresh_devices).pack(side="left")
        ctk.CTkButton(row, text="Cancel", width=85, fg_color=("#FEE2E2", "#3F151A"), text_color=("#DC2626", "#F87171"), command=lambda: (cancel_ev.set(), win.destroy())).pack(side="left", padx=(8, 0))

        def do_send() -> None:
            selected = [s for s, v in checks if v.get()]
            if not selected:
                prog_lbl.configure(text="Select at least 1 connected device.", text_color="#EF4444")
                return
            send_btn.configure(state="disabled")

            def worker() -> None:
                def on_prog(pct: int, text: str) -> None:
                    win.after(0, lambda: (pbar.set(max(0.0, min(1.0, pct / 100.0))), prog_lbl.configure(text=text, text_color="#10B981")))
                for p in paths:
                    if cancel_ev.is_set():
                        break
                    self.server.send_file_to_targets(p, selected, on_prog, cancel_ev)
                if not cancel_ev.is_set():
                    win.after(800, win.destroy)

            threading.Thread(target=worker, daemon=True).start()

        send_btn = ctk.CTkButton(row, text="Send Now →", fg_color="#10B981", hover_color="#059669", text_color="#000000", font=ctk.CTkFont(family="Segoe UI", size=12, weight="bold"), command=do_send)
        send_btn.pack(side="right")

    def _poll_queue(self) -> None:
        while not self.q.empty():
            kind, data = self.q.get_nowait()
            if kind == "show":
                self.show_dashboard()
            elif kind == "pick_send":
                self._pick_and_send()
            elif kind == "send":
                self.open_send_dialog(data)
            elif kind == "peers":
                self._render_connected_peers(data)
            elif kind == "lan_peers":
                self._render_avail_peers(data)
            elif kind == "clip_item":
                if isinstance(data, dict):
                    self.clip_logs = ([data] + self.clip_logs)[:50]
                    save_clip_logs(self.clip_logs)
                    self._render_clip_logs()
            elif kind == "log":
                self.log_box.configure(state="normal")
                self.log_box.insert("end", data + "\n")
                self.log_box.see("end")
                self.log_box.configure(state="disabled")
        self.root.after(150, self._poll_queue)


# ---------------------------------------------------------------------------
# Connected Client Registry, Group Clipboard Relay & High-Speed File Transfer
# ---------------------------------------------------------------------------
class OmniSyncServer:
    def __init__(self) -> None:
        self.settings: dict[str, Any] = load_desktop_settings()
        self._lan_peers_cache: list[tuple[str, str]] = []
        self._clients_lock = threading.Lock()
        self._clients: dict[socket.socket, dict[str, Any]] = {}
        self._incoming_files: dict[str, tuple[Any, Path]] = {}
        self.ui = OmniSyncUI(self)
        self.clipboard = ClipboardSyncManager(
            self._broadcast_clipboard,
            on_show_dashboard=lambda: self.ui.post("show"),
            on_exit=lambda: os._exit(0),
        )

    def log(self, msg: str) -> None:
        print(msg)
        self.ui.post("log", msg)
        ws = getattr(self, "_web_state", None)
        if ws is not None:
            ws["logs"] = (ws["logs"] + [msg])[-120:]

    def get_connected_snapshot(self) -> list[tuple[socket.socket, str]]:
        with self._clients_lock:
            by_dev: dict[str, tuple[socket.socket, dict[str, Any]]] = {}
            for s, m in self._clients.items():
                did = m.get("device_id") or m["name"]
                prev = by_dev.get(did)
                if prev is None or (prev[1]["transport"].startswith("BT:") and m["transport"].startswith("TCP:")):
                    by_dev[did] = (s, m)
            return [(s, f"{m['name']} ({m['transport']}, group={m['group']})") for s, m in by_dev.values()]

    def _notify_peers_changed(self) -> None:
        self.ui.post("peers", self.get_connected_snapshot())

    def discover_lan_peers(self) -> None:
        found: list[tuple[str, str]] = []
        found_ids: list[tuple[str, str, str]] = []
        try:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as udp:
                udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
                udp.settimeout(1.0)
                targets = {"255.255.255.255"}
                for ip in get_local_ips():
                    parts = ip.split(".")
                    if len(parts) == 4:
                        targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.255")
                        targets.add(f"{parts[0]}.{parts[1]}.{parts[2]}.1")
                if IS_WINDOWS:
                    try:
                        gw_res = subprocess.run(
                            ["powershell", "-NoProfile", "-Command", "(Get-NetRoute -DestinationPrefix '0.0.0.0/0' -ErrorAction SilentlyContinue).NextHop"],
                            capture_output=True, text=True, timeout=2, creationflags=0x08000000
                        )
                        for line in gw_res.stdout.splitlines():
                            gw = line.strip()
                            if gw and "." in gw and gw != "0.0.0.0":
                                targets.add(gw)
                    except Exception:
                        pass
                for t in targets:
                    try:
                        udp.sendto(b"OMNISYNC_DISCOVER", (t, UDP_DISCOVERY_PORT))
                    except OSError:
                        pass
                deadline = time.time() + 1.0
                while time.time() < deadline:
                    try:
                        data, addr = udp.recvfrom(2048)
                        pkt = json.loads(data.decode("utf-8"))
                        if pkt.get("type") == "discover_reply" and pkt.get("device_id") != DEVICE_ID:
                            dname = pkt.get("device_name", addr[0])
                            did = pkt.get("device_id", "")
                            pair = (dname, addr[0])
                            if pair not in found:
                                found.append(pair)
                                found_ids.append((dname, addr[0], did))
                    except OSError:
                        break
        except Exception as exc:
            self.log(f"[DISCOVER ERROR] {exc}")
        self._lan_peers_cache = list(found)
        self.ui.post("lan_peers", found)
        ws = getattr(self, "_web_state", None)
        if ws is not None:
            ws["lan_peers"] = [{"name": n, "ip": ip} for n, ip in found]
        self.log(f"[DISCOVER] Found {len(found)} LAN device(s)")

        if self.settings.get("prefer_lan", True) and found_ids:
            with self._clients_lock:
                bt_peers = [m for m in self._clients.values() if m.get("transport", "").startswith("BT:")]
            for dname, ip, did in found_ids:
                for bm in bt_peers:
                    if (did and bm.get("device_id") == did) or bm.get("name", "").lower() == dname.lower():
                        self.log(f"[UPGRADE] Upgrading {dname} from Bluetooth to Wi-Fi TCP ({ip})")
                        threading.Thread(target=self.connect_to_ip, args=(ip,), daemon=True).start()
                        break

    def connect_to_ip(self, ip: str) -> None:
        if not ip:
            return
        try:
            sock = socket.create_connection((ip, TCP_DATA_PORT), timeout=4.0)
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            threading.Thread(target=self.handle_client, args=(sock, f"TCP:{ip}"), daemon=True).start()
        except OSError as exc:
            self.log(f"[CONNECT FAILED] {ip}: {exc}")

    def send_remote_packet(self, pkt: dict[str, Any]) -> None:
        for s, _ in self.get_connected_snapshot():
            try:
                send_frame(s, pkt)
            except OSError:
                pass

    def discover_all_desktop(self) -> None:
        self.discover_lan_peers()
        if IS_WINDOWS:
            try:
                ps = (
                    "Get-PnpDevice -Class Bluetooth | Where-Object {"
                    "$_.FriendlyName -and $_.FriendlyName -notlike '*Enumerator*' -and "
                    "$_.FriendlyName -notlike '*Adapter*' -and $_.FriendlyName -notlike '*Protocol*' -and "
                    "$_.FriendlyName -notlike '*Service*'} | Select-Object -First 15 FriendlyName, Status | ConvertTo-Json"
                )
                res = subprocess.run(["powershell", "-NoProfile", "-Command", ps], capture_output=True, text=True, timeout=4, creationflags=0x08000000)
                if res.returncode == 0 and res.stdout.strip():
                    raw = json.loads(res.stdout)
                    if isinstance(raw, dict):
                        raw = [raw]
                    bt_items = [(f"[BT] {d.get('FriendlyName','Device')}", d.get("Status", "Paired")) for d in raw]
                    self.ui.post("lan_peers", list(self._lan_peers_cache) + bt_items)
            except Exception:
                pass

    def _handle_windows_remote_toggle(self, feature: str) -> None:
        if not IS_WINDOWS:
            return
        self.log(f"[REMOTE TOGGLE] {feature}")
        if feature in ("bright_up", "bright_down"):
            delta = 15 if feature == "bright_up" else -15
            ps = (
                "$m=Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightnessMethods;"
                "$c=(Get-WmiObject -Namespace root/WMI -Class WmiMonitorBrightness).CurrentBrightness;"
                f"$n=[Math]::Max(5,[Math]::Min(100,$c+({delta})));$m.WmiSetBrightness(1,$n)"
            )
            subprocess.Popen(["powershell", "-NoProfile", "-Command", ps], creationflags=0x08000000)
            return

        if feature == "wifi":
            ps = (
                "Add-Type -AssemblyName System.Runtime.WindowsRuntime;"
                "$asTask=[System.WindowsRuntimeSystemExtensions].GetMethods()|?{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'}|Select -First 1;"
                "Function Await($WinRt,$Res){$t=$asTask.MakeGenericMethod($Res).Invoke($null,@($WinRt));$t.Wait();$t.Result};"
                "[Windows.Devices.Radios.Radio,Windows.System.Devices,ContentType=WindowsRuntime]|Out-Null;"
                "$radios=Await ([Windows.Devices.Radios.Radio]::GetRadiosAsync()) ([System.Collections.Generic.IReadOnlyList[Windows.Devices.Radios.Radio]]);"
                "$wf=$radios|?{$_.Kind -eq 'WiFi'}|Select -First 1;"
                "if($wf){$next=if($wf.State -eq 'On'){'Off'}else{'On'}; Await ($wf.SetStateAsync($next)) ([Windows.Devices.Radios.RadioAccessStatus])|Out-Null}"
            )
            subprocess.Popen(["powershell", "-NoProfile", "-Command", ps], creationflags=0x08000000)
            return

        if feature == "bluetooth":
            ps = (
                "Add-Type -AssemblyName System.Runtime.WindowsRuntime;"
                "$asTask=[System.WindowsRuntimeSystemExtensions].GetMethods()|?{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'}|Select -First 1;"
                "Function Await($WinRt,$Res){$t=$asTask.MakeGenericMethod($Res).Invoke($null,@($WinRt));$t.Wait();$t.Result};"
                "[Windows.Devices.Radios.Radio,Windows.System.Devices,ContentType=WindowsRuntime]|Out-Null;"
                "$radios=Await ([Windows.Devices.Radios.Radio]::GetRadiosAsync()) ([System.Collections.Generic.IReadOnlyList[Windows.Devices.Radios.Radio]]);"
                "$bt=$radios|?{$_.Kind -eq 'Bluetooth'}|Select -First 1;"
                "if($bt){$next=if($bt.State -eq 'On'){'Off'}else{'On'}; Await ($bt.SetStateAsync($next)) ([Windows.Devices.Radios.RadioAccessStatus])|Out-Null}"
            )
            subprocess.Popen(["powershell", "-NoProfile", "-Command", ps], creationflags=0x08000000)
            return

        if feature in ("hotspot", "tethering"):
            ps = (
                "Add-Type -AssemblyName System.Runtime.WindowsRuntime;"
                "$asTask=[System.WindowsRuntimeSystemExtensions].GetMethods()|?{$_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation`1'}|Select -First 1;"
                "Function Await($WinRt,$Res){$t=$asTask.MakeGenericMethod($Res).Invoke($null,@($WinRt));$t.Wait();$t.Result};"
                "[Windows.Networking.Connectivity.NetworkInformation,Windows.Networking.Connectivity,ContentType=WindowsRuntime]|Out-Null;"
                "[Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager,Windows.Networking.NetworkOperators,ContentType=WindowsRuntime]|Out-Null;"
                "$p=[Windows.Networking.Connectivity.NetworkInformation]::GetInternetConnectionProfile();"
                "$tm=[Windows.Networking.NetworkOperators.NetworkOperatorTetheringManager]::CreateFromConnectionProfile($p);"
                "if($tm.TetheringOperationalState -eq 'On'){Await ($tm.StopTetheringAsync()) ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])|Out-Null}"
                "else{Await ($tm.StartTetheringAsync()) ([Windows.Networking.NetworkOperators.NetworkOperatorTetheringOperationResult])|Out-Null}"
            )
            subprocess.Popen(["powershell", "-NoProfile", "-Command", ps], creationflags=0x08000000)
            return

        if feature == "mobile_data":
            try:
                os.startfile("ms-settings:network-cellular")
            except Exception:
                pass

    def _broadcast_clipboard(
        self,
        text: str,
        text_hash: str,
        origin_id: str = DEVICE_ID,
        exclude_sock: socket.socket | None = None,
        group: str = "default",
    ) -> None:
        msg = {"type": "clip", "hash": text_hash, "text": text, "origin": origin_id, "group": group, "ts": int(time.time() * 1000)}
        with self._clients_lock:
            targets = [
                s for s, meta in self._clients.items()
                if s is not exclude_sock and (group == "default" or meta.get("group", "default") == group)
            ]
        for s in targets:
            try:
                send_frame(s, msg)
            except OSError:
                pass
        if targets:
            self.log(f"[CLIP -> {len(targets)} peer(s)] {len(text)} chars")
            if origin_id == DEVICE_ID:
                self.ui.post("clip_item", {"text": text, "source": "Sent (This PC)", "time": time.strftime("%H:%M:%S")})

    def send_file_to_targets(self, filepath: str, targets: list[socket.socket], on_progress: Callable[[int, str], None] | None = None, cancel_ev: threading.Event | None = None) -> None:
        p = Path(filepath)
        if not p.is_file() or not targets:
            return
        file_id = uuid.uuid4().hex
        size = p.stat().st_size
        name = p.name
        start_t = time.time()
        self.log(f"[FILE -> {len(targets)} peer(s)] Sending {name} ({size} bytes)")
        for s in targets:
            try:
                send_frame(s, {"type": "file_start", "id": file_id, "name": name, "size": size})
                sent = 0
                with open(p, "rb") as f:
                    while True:
                        if cancel_ev and cancel_ev.is_set():
                            self.log(f"[FILE CANCELLED] {name}")
                            return
                        chunk = f.read(FILE_CHUNK_BYTES)
                        if not chunk:
                            break
                        send_frame(s, {"type": "file_chunk", "id": file_id, "data": base64.b64encode(chunk).decode("ascii")})
                        sent += len(chunk)
                        if on_progress and size > 0:
                            pct = min(100, int((sent * 100) / size))
                            mbps = (sent / (1024 * 1024)) / max(0.05, time.time() - start_t)
                            on_progress(pct, f"Sending {name}: {pct}% ({mbps:.1f} MB/s)")
                send_frame(s, {"type": "file_end", "id": file_id, "name": name, "size": size})
                if on_progress:
                    on_progress(100, f"Sent {name} ✓")
                self.log(f"[FILE SENT] {name}")
            except OSError as exc:
                self.log(f"[FILE ERROR] {exc}")

    def _safe_dest_path(self, filename: str) -> Path:
        recv_dir = Path(self.settings.get("save_dir") or (Path.home() / "Downloads" / "OmniSync"))
        recv_dir.mkdir(parents=True, exist_ok=True)
        clean = os.path.basename(filename) or "received_file"
        dest = recv_dir / clean
        if not dest.exists():
            return dest
        stem, suf = dest.stem, dest.suffix
        for i in range(1, 1000):
            cand = recv_dir / f"{stem} ({i}){suf}"
            if not cand.exists():
                return cand
        return recv_dir / f"{stem}_{int(time.time())}{suf}"

    def handle_client(self, sock: socket.socket, label: str) -> None:
        peer_name = label
        try:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
        except OSError:
            pass

        with self._clients_lock:
            self._clients[sock] = {"name": peer_name, "transport": label, "group": "default"}
        self._notify_peers_changed()

        try:
            send_frame(sock, {"type": "hello", "device_id": DEVICE_ID, "device_name": DEVICE_NAME, "platform": sys.platform, "protocol": 1})
            while True:
                msg = recv_frame(sock)
                if msg is None:
                    break
                mtype = msg.get("type")
                if mtype == "hello":
                    peer_name = msg.get("device_name", label)
                    did = msg.get("device_id", peer_name)
                    grp = msg.get("group", "default")
                    to_close: list[socket.socket] = []
                    with self._clients_lock:
                        for old_s, old_m in list(self._clients.items()):
                            if old_s is not sock and old_m.get("device_id") == did:
                                # Keep TCP if new is BT; otherwise replace old with new
                                if label.startswith("BT:") and old_m.get("transport", "").startswith("TCP:"):
                                    to_close.append(sock)
                                else:
                                    to_close.append(old_s)
                                    self._clients.pop(old_s, None)
                        if sock not in to_close:
                            self._clients[sock] = {"name": peer_name, "device_id": did, "transport": label, "group": grp}
                    for cs in to_close:
                        try:
                            cs.close()
                        except OSError:
                            pass
                    self._notify_peers_changed()
                    if sock in to_close:
                        break
                    self.log(f"[CONNECTED] {peer_name} via {label}")
                elif mtype == "set_group":
                    grp = msg.get("group", "default")
                    with self._clients_lock:
                        if sock in self._clients:
                            self._clients[sock]["group"] = grp
                    self._notify_peers_changed()
                elif mtype == "ping":
                    send_frame(sock, {"type": "pong", "ts": msg.get("ts", 0)})
                elif mtype == "clip":
                    if msg.get("origin") != DEVICE_ID:
                        text = msg.get("text", "")
                        h = msg.get("hash") or sha256_text(text)
                        grp = msg.get("group", "default")
                        if self.settings.get("auto_sync_clipboard", True):
                            self.clipboard.apply_remote(text, h)
                            self.ui.post("clip_item", {"text": text, "source": f"From {peer_name}", "time": time.strftime("%H:%M:%S")})
                        self.log(f"[CLIP <- {peer_name}] {len(text)} chars")
                        self._broadcast_clipboard(text, h, origin_id=msg.get("origin", peer_name), exclude_sock=sock, group=grp)
                elif mtype == "file_start":
                    fid = msg.get("id", "")
                    dest = self._safe_dest_path(msg.get("name", "file.bin"))
                    f = open(dest, "wb")
                    self._incoming_files[fid] = (f, dest)
                    self.log(f"[FILE <- {peer_name}] Receiving {dest.name}...")
                elif mtype == "file_chunk":
                    fid = msg.get("id", "")
                    entry = self._incoming_files.get(fid)
                    if entry:
                        entry[0].write(base64.b64decode(msg.get("data", "")))
                elif mtype == "file_end":
                    fid = msg.get("id", "")
                    entry = self._incoming_files.pop(fid, None)
                    if entry:
                        entry[0].close()
                        self.log(f"[FILE SAVED] {entry[1]}")
                elif mtype == "mouse_move":
                    InputInjector.mouse_move(msg.get("dx", 0), msg.get("dy", 0))
                elif mtype == "mouse_btn":
                    InputInjector.mouse_btn(msg.get("button", "left"), msg.get("action", "click"))
                elif mtype == "mouse_scroll":
                    InputInjector.mouse_scroll(msg.get("dx", 0), msg.get("dy", 0))
                elif mtype == "key_text":
                    InputInjector.key_text(msg.get("text", ""))
                elif mtype == "key_event":
                    InputInjector.key_event(msg.get("key", ""), msg.get("action", "tap"))
                elif mtype == "key_combo":
                    InputInjector.key_combo(msg.get("keys", []))
                elif mtype == "remote_toggle":
                    self._handle_windows_remote_toggle(msg.get("feature", ""))
        except (OSError, ValueError, json.JSONDecodeError) as exc:
            self.log(f"[DISCONNECTED] {peer_name}: {exc}")
        finally:
            with self._clients_lock:
                self._clients.pop(sock, None)
            self._notify_peers_changed()
            try:
                sock.close()
            except OSError:
                pass

    def run_local_ipc(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("127.0.0.1", LOCAL_IPC_PORT))
        srv.listen(8)
        while True:
            try:
                client, _ = srv.accept()
                msg = recv_frame(client)
                client.close()
                if not msg:
                    continue
                if msg.get("type") == "ipc_send_files":
                    paths = [p for p in msg.get("paths", []) if os.path.isfile(p)]
                    if paths:
                        self.ui.post("send", paths)
                elif msg.get("type") == "ipc_show":
                    self.ui.post("show")
                elif msg.get("type") == "ipc_pick_send":
                    self.ui.post("pick_send")
            except Exception:
                continue

    def run_udp_discovery(self) -> None:
        udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        udp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        udp.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        if IS_WINDOWS and hasattr(socket, "SIO_UDP_CONNRESET"):
            try:
                udp.ioctl(socket.SIO_UDP_CONNRESET, False)
            except OSError:
                pass
        udp.bind(("0.0.0.0", UDP_DISCOVERY_PORT))
        self.log(f"[UDP] Discovery listening on :{UDP_DISCOVERY_PORT}")
        while True:
            try:
                data, addr = udp.recvfrom(2048)
                if data.strip() == b"OMNISYNC_DISCOVER":
                    reply = json.dumps(
                        {"type": "discover_reply", "device_id": DEVICE_ID, "device_name": DEVICE_NAME, "platform": sys.platform, "tcp_port": TCP_DATA_PORT}
                    ).encode("utf-8")
                    udp.sendto(reply, addr)
            except OSError:
                continue

    def run_tcp_server(self) -> None:
        srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        srv.bind(("0.0.0.0", TCP_DATA_PORT))
        srv.listen(16)
        self.log(f"[TCP] Listening on :{TCP_DATA_PORT} (LAN / Hotspot / Wi-Fi Direct)")
        while True:
            client, addr = srv.accept()
            try:
                client.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
            except OSError:
                pass
            threading.Thread(target=self.handle_client, args=(client, f"TCP:{addr[0]}"), daemon=True).start()

    def run_bluetooth_rfcomm(self) -> None:
        if not hasattr(socket, "AF_BLUETOOTH"):
            return
        while True:
            bt = None
            for addr in (getattr(socket, "BDADDR_ANY", "00:00:00:00:00:00"), ""):
                try:
                    s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
                    s.bind((addr, 4))
                    bt = s
                    break
                except Exception:
                    pass
            if bt is None:
                time.sleep(10)
                continue
            try:
                bt.listen(4)
                self.log("[BT] RFCOMM listening on channel 4")
                while True:
                    client, addr = bt.accept()
                    threading.Thread(target=self.handle_client, args=(client, f"BT:{addr[0]}"), daemon=True).start()
            except OSError:
                try:
                    bt.close()
                except OSError:
                    pass
                time.sleep(5)

    def run_auto_scan_loop(self) -> None:
        while True:
            interval = max(5, int(self.settings.get("scan_interval", 15)))
            time.sleep(interval)
            if self.settings.get("auto_scan", True):
                try:
                    self.discover_lan_peers()
                except Exception:
                    pass

    def start(self, initial_files: list[str] | None = None, show_dashboard: bool = True) -> None:
        self.log(f"=== OmniSync Desktop ({DEVICE_NAME}) ===")
        ensure_windows_firewall_rule()
        self.clipboard.start()
        threading.Thread(target=self.run_local_ipc, daemon=True, name="LocalIPC").start()
        threading.Thread(target=self.run_udp_discovery, daemon=True, name="UdpDiscovery").start()
        threading.Thread(target=self.run_bluetooth_rfcomm, daemon=True, name="BtRfcomm").start()
        threading.Thread(target=self.run_tcp_server, daemon=True, name="TcpServer").start()
        threading.Thread(target=self.run_auto_scan_loop, daemon=True, name="AutoScan").start()
        if initial_files:
            self.ui.post("send", initial_files)
        self.ui.run(show_initially=show_dashboard and not initial_files)


if __name__ == "__main__":
    if len(sys.argv) >= 3 and sys.argv[1] == "--send":
        files_to_send = [os.path.abspath(p) for p in sys.argv[2:] if os.path.isfile(p)]
        if files_to_send and send_ipc({"type": "ipc_send_files", "paths": files_to_send}):
            sys.exit(0)
        setup_logging()
        _mutex = ensure_single_instance()
        if _mutex is None:
            sys.exit(0)
        register_windows_integrations()
        OmniSyncServer().start(initial_files=files_to_send, show_dashboard=False)
    else:
        minimized = "--minimized" in sys.argv
        _mutex = ensure_single_instance()
        if _mutex is None:
            if not minimized:
                send_ipc({"type": "ipc_show"})
            sys.exit(0)
        setup_logging()
        register_windows_integrations()
        OmniSyncServer().start(show_dashboard=not minimized)
