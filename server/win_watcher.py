import ctypes
import json
import os
import sys
import time
import threading

import win32gui
import win32process
import win32api
import win32con

# Ensure UTF-8 JSON output on Windows console pipes
if hasattr(sys.stdout, "reconfigure"):
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")

CATEGORY_MAP = {
    "coding": {
        "code.exe", "cursor.exe", "windsurf.exe", "devenv.exe", "rider64.exe",
        "pycharm64.exe", "idea64.exe", "webstorm64.exe", "clion64.exe",
        "windowsterminal.exe", "powershell.exe", "pwsh.exe", "cmd.exe",
        "sublime_text.exe", "notepad++.exe", "antigravity.exe", "zed.exe",
        "ida64.exe", "ida.exe", "x64dbg.exe", "x32dbg.exe", "ghidra.exe",
        "cheatengine-x86_64.exe", "reclass.net.exe", "binaryninja.exe"
    },
    "browser": {
        "chrome.exe", "msedge.exe", "firefox.exe", "brave.exe", "opera.exe",
        "vivaldi.exe", "arc.exe", "zen.exe"
    },
    "communication": {
        "discord.exe", "telegram.exe", "whatsapp.exe", "slack.exe",
        "teams.exe", "ms-teams.exe", "zoom.exe", "skype.exe"
    },
    "media": {
        "vlc.exe", "mpc-hc64.exe", "mpc-be64.exe", "mpv.exe",
        "potplayermini64.exe", "obs64.exe", "spotify.exe", "foobar2000.exe"
    },
    "creative": {
        "photoshop.exe", "illustrator.exe", "afterfx.exe", "premiere pro.exe",
        "blender.exe", "figma.exe", "davinci resolve.exe", "audacity.exe",
        "fl64.exe", "ableton live 11 suite.exe"
    },
    "gaming": {
        "steam.exe", "steamwebhelper.exe", "epicgameslauncher.exe", "riotclientux.exe",
        "valorant-win64-shipping.exe", "cs2.exe", "dota2.exe", "gta5.exe",
        "eldenring.exe", "cyberpunk2077.exe", "minecraft.exe", "javaw.exe",
        "robloxplayerbeta.exe", "genshinimpact.exe", "starrail.exe",
        "league of legends.exe", "r5apex.exe", "overwatch.exe"
    },
    "system": {
        "explorer.exe", "searchhost.exe", "shellexperiencehost.exe",
        "startmenuexperiencehost.exe", "lockapp.exe", "taskmgr.exe",
        "systemsettings.exe", "applicationframehost.exe"
    }
}

GAME_HINTS = ("-win64-shipping.exe", "game", "launcher", "client")


def classify_process(proc_name: str, exe_path: str) -> str:
    low = (proc_name or "").lower()
    path_low = (exe_path or "").lower()
    for cat, names in CATEGORY_MAP.items():
        if low in names:
            return cat
    if any(k in path_low for k in ("\\steamapps\\", "\\epic games\\", "\\riot games\\", "\\games\\")):
        if low not in CATEGORY_MAP["coding"] and low not in CATEGORY_MAP["browser"]:
            return "gaming"
    if low.endswith("-win64-shipping.exe"):
        return "gaming"
    return "other"


def get_process_info(pid: int):
    if not pid or pid <= 0:
        return ("", "")
    handle = None
    try:
        # PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
        handle = win32api.OpenProcess(0x1000, False, pid)
        exe_path = win32process.GetModuleFileNameEx(handle, 0)
        proc_name = os.path.basename(exe_path)
        return (proc_name, exe_path)
    except Exception:
        # Fallback using QueryFullProcessImageNameW via ctypes
        try:
            k32 = ctypes.windll.kernel32
            h = k32.OpenProcess(0x1000, False, pid)
            if h:
                try:
                    buf = ctypes.create_unicode_buffer(1024)
                    size = ctypes.c_uint32(1024)
                    if k32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(size)):
                        exe_path = buf.value
                        return (os.path.basename(exe_path), exe_path)
                finally:
                    k32.CloseHandle(h)
        except Exception:
            pass
    finally:
        if handle:
            try:
                win32api.CloseHandle(handle)
            except Exception:
                pass
    return ("", "")


def get_foreground_app():
    try:
        hwnd = win32gui.GetForegroundWindow()
        if not hwnd:
            return None
        title = win32gui.GetWindowText(hwnd) or ""
        _, pid = win32process.GetWindowThreadProcessId(hwnd)
        proc_name, exe_path = get_process_info(pid)
        if not proc_name:
            return None
        # Check fullscreen heuristic
        is_fullscreen = False
        try:
            rect = win32gui.GetWindowRect(hwnd)
            sw = win32api.GetSystemMetrics(win32con.SM_CXSCREEN)
            sh = win32api.GetSystemMetrics(win32con.SM_CYSCREEN)
            if rect[0] <= 0 and rect[1] <= 0 and rect[2] >= sw and rect[3] >= sh:
                if proc_name.lower() != "explorer.exe":
                    is_fullscreen = True
        except Exception:
            pass
        return {
            "pid": pid,
            "processName": proc_name,
            "exePath": exe_path,
            "windowTitle": title,
            "category": classify_process(proc_name, exe_path),
            "isFullscreen": is_fullscreen,
            "timestamp": int(time.time() * 1000)
        }
    except Exception:
        return None


def list_open_apps():
    seen = {}

    def enum_cb(hwnd, _):
        try:
            if not win32gui.IsWindowVisible(hwnd):
                return True
            title = (win32gui.GetWindowText(hwnd) or "").strip()
            if not title:
                return True
            _, pid = win32process.GetWindowThreadProcessId(hwnd)
            proc_name, exe_path = get_process_info(pid)
            if not proc_name:
                return True
            key = proc_name.lower()
            if key in ("textinputhost.exe", "shellexperiencehost.exe", "applicationframehost.exe"):
                return True
            if key not in seen:
                seen[key] = {
                    "processName": proc_name,
                    "windowTitle": title,
                    "category": classify_process(proc_name, exe_path),
                    "pid": pid
                }
        except Exception:
            pass
        return True

    try:
        win32gui.EnumWindows(enum_cb, None)
    except Exception:
        pass
    return sorted(seen.values(), key=lambda x: x["processName"].lower())


def emit(payload):
    try:
        sys.stdout.write(json.dumps(payload, ensure_ascii=False) + "\n")
        sys.stdout.flush()
    except Exception:
        pass


def stdin_listener():
    for line in sys.stdin:
        cmd = line.strip()
        if cmd == "list_apps":
            emit({"type": "open_apps", "apps": list_open_apps()})
        elif cmd == "snapshot":
            emit({
                "type": "snapshot",
                "active": get_foreground_app(),
                "apps": list_open_apps()
            })


def main():
    t = threading.Thread(target=stdin_listener, daemon=True)
    t.start()

    last_key = None
    last_apps_ts = 0.0

    # Emit initial state immediately
    active = get_foreground_app()
    apps = list_open_apps()
    emit({"type": "snapshot", "active": active, "apps": apps})
    if active:
        last_key = (active["processName"], active["windowTitle"], active["isFullscreen"])
    last_apps_ts = time.time()

    while True:
        time.sleep(0.8)
        active = get_foreground_app()
        now = time.time()
        if active:
            key = (active["processName"], active["windowTitle"], active["isFullscreen"])
            if key != last_key:
                last_key = key
                emit({"type": "active_window", "active": active})
        if now - last_apps_ts >= 6.0:
            last_apps_ts = now
            emit({"type": "open_apps", "apps": list_open_apps()})


if __name__ == "__main__":
    main()
