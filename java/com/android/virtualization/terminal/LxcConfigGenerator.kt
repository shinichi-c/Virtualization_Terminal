package com.android.virtualization.terminal

import android.content.Context
import java.io.File

object LxcConfigGenerator {
    const val CONTAINER_NAME = "debian"

    fun lxcBaseDir(context: Context): File = File(context.filesDir, "linux")
    fun containerDir(context: Context): File = File(lxcBaseDir(context), CONTAINER_NAME)
    fun rootfsDir(context: Context): File = File(containerDir(context), "rootfs")
    fun configFile(context: Context): File = File(containerDir(context), "config")
    fun logFile(context: Context): File = File(lxcBaseDir(context), "logs/lxc.log")
    fun consoleLogFile(context: Context): File = File(lxcBaseDir(context), "logs/console.log")
    fun waylandHostDir(context: Context): File = File(context.filesDir, "wayland")
    fun sharedHostDir(context: Context): File = File(context.filesDir, "shared")
    fun agentSocketFile(context: Context): File = File(waylandHostDir(context), "agent.sock")
    fun ttydSocketFile(context: Context): File = File(waylandHostDir(context), "ttyd.sock")
    fun kumquatSocketFile(context: Context): File = File(waylandHostDir(context), "kumquat-gpu-0")
    const val KUMQUAT_GUEST_SOCKET = "/mnt/wayland/kumquat-gpu-0"
    const val GFXSTREAM_ICD_PATH = "/usr/share/vulkan/icd.d/gfxstream_vk_icd.aarch64.json"

    fun buildConfig(context: Context): String {
        val rootfs = rootfsDir(context).absolutePath
        val wlHost = waylandHostDir(context).absolutePath
        val sharedHost = sharedHostDir(context).absolutePath
        return """
            lxc.arch = linux64
            lxc.uts.name = $CONTAINER_NAME
            lxc.rootfs.path = dir:$rootfs

            lxc.tty.dir = lxc
            lxc.pty.max = 1024
            lxc.tty.max = 4
            lxc.cap.drop = mac_admin mac_override sys_time sys_module sys_rawio
            lxc.mount.auto = cgroup:mixed proc:mixed sys:mixed
            lxc.mount.entry = /sys/fs/fuse/connections sys/fs/fuse/connections none bind,optional 0 0

            lxc.net.0.type = none
            lxc.environment = SYSTEMD_SECCOMP=0

            lxc.cgroup.devices.deny =
            lxc.cgroup.devices.allow =
            lxc.cgroup2.devices.deny =
            lxc.cgroup2.devices.allow =

            lxc.autodev = 1

            lxc.mount.entry = /dev/dri dev/dri none bind,optional,create=dir
            lxc.mount.entry = /dev/dma_heap dev/dma_heap none bind,optional,create=dir
            lxc.mount.entry = /dev/ion dev/ion none bind,optional,create=file
            lxc.mount.entry = /dev/kgsl-3d0 dev/kgsl-3d0 none bind,optional,create=file
            lxc.mount.entry = /dev/fuse dev/fuse none bind,optional,create=file
            lxc.mount.entry = /proc/sys/fs/binfmt_misc proc/sys/fs/binfmt_misc none bind,optional,create=dir

            lxc.mount.entry = /storage/emulated/0/Download mnt/download none bind,optional,create=dir
            lxc.mount.entry = $sharedHost mnt/shared none rbind,rslave,optional,create=dir
            lxc.mount.entry = $wlHost mnt/wayland none bind,optional,create=dir
            lxc.mount.entry = tmpfs dev/shm tmpfs rw,nosuid,nodev,create=dir 0 0

            lxc.environment = XDG_RUNTIME_DIR=/mnt/wayland/xdg
            lxc.environment = WAYLAND_DISPLAY=/mnt/wayland/wayland-0
            lxc.environment = XKB_CONFIG_ROOT=/mnt/wayland/xkb
            lxc.environment = TMPDIR=/tmp
            lxc.environment = BROWSER=/usr/local/bin/xdg-open
            lxc.environment = PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin
            lxc.environment = HOME=/root
            lxc.environment = HOSTNAME=$CONTAINER_NAME
        """.trimIndent() + "\n"
    }

    fun buildGuestEnv(
        useGpu: Boolean = true,
        icdPath: String? = null,
        useKumquat: Boolean = false,
    ): String {
        val icd = icdPath ?: if (useKumquat) {
            GFXSTREAM_ICD_PATH
        } else if (useGpu) {
            "/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json"
        } else {
            "/usr/share/vulkan/icd.d/lvp_icd.aarch64.json"
        }
        val kumquatLines = if (useKumquat) {
            """
            VIRTGPU_KUMQUAT=1
            VIRTGPU_KUMQUAT_SOCKET_PATH=$KUMQUAT_GUEST_SOCKET
            MESA_LOADER_DRIVER_OVERRIDE=zink
            """.trimIndent() + "\n"
        } else {
            ""
        }
        return kumquatLines + """
            TMPDIR=/tmp
            XDG_RUNTIME_DIR=/mnt/wayland/xdg
            WAYLAND_DISPLAY=/mnt/wayland/wayland-0
            XKB_CONFIG_ROOT=/mnt/wayland/xkb
            VK_ICD_FILENAMES=$icd
            GDK_BACKEND=wayland
            QT_QPA_PLATFORM=wayland
            SDL_VIDEODRIVER=wayland
            MOZ_ENABLE_WAYLAND=1
            BROWSER=/usr/local/bin/xdg-open
            HOSTNAME=$CONTAINER_NAME
        """.trimIndent() + "\n"
    }

    fun patchHostsContent(existing: String): String {
        var text = existing
            .replace("LXC_NAME", CONTAINER_NAME)
            .replace("LXCNAME", CONTAINER_NAME)
            .replace("lxcname", CONTAINER_NAME)
        if (!text.contains("127.0.0.1")) {
            text = "127.0.0.1\tlocalhost $CONTAINER_NAME\n" + text
        } else if (!text.lines().any { it.startsWith("127.0.0.1") && it.contains(CONTAINER_NAME) }) {
            text = text.trimEnd() + "\n127.0.1.1\t$CONTAINER_NAME\n"
        }
        if (!text.contains("::1")) {
            text = text.trimEnd() + "\n::1\tlocalhost ip6-localhost ip6-loopback\n"
        }
        return text.trimEnd() + "\n"
    }

    fun neutralizeFstab(existing: String): String {
        return existing.lineSequence().joinToString("\n") { line ->
            val t = line.trim()
            val isVmMount = t.isNotEmpty() && !t.startsWith("#") && (
                t.contains("/dev/vd") ||
                t.contains("LABEL=") ||
                t.contains("PARTLABEL=") ||
                t.contains("UUID=") ||
                t.contains("cidata") ||
                t.contains("virtiofs")
            )
            if (isVmMount) "# [lxc-disabled] $line" else line
        } + "\n"
    }

    /** Python 3 stdlib guest daemon speaking JSON-lines over /mnt/wayland/agent.sock */
    fun buildGuestAgentPy(): String = GUEST_AGENT_PY

    /** Python 3 xdg-open shim forwarding http(s) URLs to Android VmUriHandler */
    fun buildXdgOpenShimPy(): String = XDG_OPEN_SHIM_PY

    private const val XDG_OPEN_SHIM_PY = """#!/usr/bin/env python3
import json, os, shutil, socket, subprocess, sys

SOCK_PATH = "/mnt/wayland/agent.sock"

def main():
    if len(sys.argv) < 2:
        sys.exit(1)
    url = sys.argv[1]
    if url.startswith(("http://", "https://")) and os.path.exists(SOCK_PATH):
        try:
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as s:
                s.settimeout(60.0)
                s.connect(SOCK_PATH)
                s.sendall((json.dumps({"cmd": "open_url", "url": url}) + "\n").encode("utf-8"))
                line = s.makefile("r", encoding="utf-8").readline()
                if line:
                    resp = json.loads(line)
                    if resp.get("handled"):
                        sys.exit(0)
        except Exception:
            pass
    for fallback in ("/usr/bin/xdg-open", "/usr/bin/firefox", "/usr/bin/chromium"):
        if os.path.exists(fallback) and os.path.realpath(fallback) != os.path.realpath(__file__):
            os.execv(fallback, [fallback, url])
    sys.exit(1)

if __name__ == "__main__":
    main()
"""

    private const val GUEST_AGENT_PY = """#!/usr/bin/env python3
import hmac
import json
import os
import shutil
import socket
import socketserver
import subprocess
import threading
import time
import uuid

SOCK_PATH = "/mnt/wayland/agent.sock"
HOME_DIR = "/home/droid"
CHUNK_MAX = 256 * 1024

sftp_tokens = set()
sftp_tokens_lock = threading.Lock()
clipboard_fallback = ""
clipboard_lock = threading.Lock()

url_subscribers = []
url_subscribers_lock = threading.Lock()
url_waiters = {}
url_waiters_lock = threading.Lock()

def safe_home_path(raw_path):
    if not raw_path or not isinstance(raw_path, str):
        raise ValueError("Invalid path")
    if "\x00" in raw_path:
        raise ValueError("Null byte in path")
    os.makedirs(HOME_DIR, exist_ok=True)
    base = os.path.realpath(HOME_DIR)
    resolved = os.path.realpath(raw_path)
    if resolved != base and not resolved.startswith(base + os.sep):
        raise PermissionError("Path escapes /home/droid")
    return resolved

def file_entry(path, st=None):
    if st is None:
        st = os.stat(path)
    is_dir = os.path.isdir(path)
    return {
        "name": os.path.basename(path) or path,
        "path": path,
        "size": 0 if is_dir else int(st.st_size),
        "isDir": is_dir,
        "lastModified": int(st.st_mtime),
        "lastModifiedMs": int(st.st_mtime * 1000),
    }

def wayland_env():
    env = os.environ.copy()
    env["XDG_RUNTIME_DIR"] = "/mnt/wayland/xdg"
    env["WAYLAND_DISPLAY"] = "/mnt/wayland/wayland-0"
    return env

def read_clipboard():
    global clipboard_fallback
    wl_paste = shutil.which("wl-paste")
    if wl_paste:
        try:
            out = subprocess.run(
                [wl_paste, "--no-newline"],
                env=wayland_env(),
                capture_output=True,
                timeout=3,
            )
            if out.returncode == 0:
                return out.stdout.decode("utf-8", errors="replace")
        except Exception:
            pass
    with clipboard_lock:
        return clipboard_fallback

def write_clipboard(text):
    global clipboard_fallback
    with clipboard_lock:
        clipboard_fallback = text
    wl_copy = shutil.which("wl-copy")
    if wl_copy:
        try:
            subprocess.run(
                [wl_copy],
                input=text.encode("utf-8"),
                env=wayland_env(),
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                timeout=3,
            )
        except Exception:
            pass

def scan_listening_ports():
    inodes = {}
    for proc_file in ("/proc/net/tcp", "/proc/net/tcp6"):
        try:
            with open(proc_file, "r") as f:
                next(f, None)
                for line in f:
                    parts = line.split()
                    if len(parts) < 10 or parts[3] != "0A":
                        continue
                    port = int(parts[1].split(":")[1], 16)
                    inode = parts[9]
                    if port > 0:
                        inodes[inode] = port
        except Exception:
            pass
    if not inodes:
        return []
    inode_to_comm = {}
    for pid in os.listdir("/proc"):
        if not pid.isdigit():
            continue
        fd_dir = f"/proc/{pid}/fd"
        try:
            for fd in os.listdir(fd_dir):
                try:
                    link = os.readlink(f"{fd_dir}/{fd}")
                except Exception:
                    continue
                if link.startswith("socket:[") and link.endswith("]"):
                    ino = link[8:-1]
                    if ino in inodes:
                        try:
                            with open(f"/proc/{pid}/comm", "r") as cf:
                                inode_to_comm[ino] = cf.read().strip()
                        except Exception:
                            inode_to_comm[ino] = ""
        except Exception:
            pass
    ports = {}
    for ino, port in inodes.items():
        if port not in ports or (not ports[port] and inode_to_comm.get(ino)):
            ports[port] = inode_to_comm.get(ino, "")
    return [{"port": p, "comm": c} for p, c in sorted(ports.items())]

def snapshot_dirs(root):
    snap = {}
    try:
        base = safe_home_path(root)
        for cur, dirs, _files in os.walk(base):
            try:
                snap[cur] = os.stat(cur).st_mtime_ns
            except Exception:
                pass
            if len(snap) > 2000:
                break
    except Exception:
        pass
    return snap

def search_files(root, query, limit):
    base = safe_home_path(root)
    q = (query or "").lower()
    results = []
    for cur, dirs, files in os.walk(base):
        dirs[:] = [d for d in dirs if not d.startswith(".")]
        for name in dirs + files:
            if q and q not in name.lower():
                continue
            full = os.path.join(cur, name)
            try:
                st = os.lstat(full)
                if os.path.islink(full):
                    continue
                results.append(file_entry(full, st))
                if len(results) >= limit:
                    return results
            except Exception:
                pass
    return results

def recent_files(root, limit):
    base = safe_home_path(root)
    found = []
    for cur, dirs, files in os.walk(base):
        dirs[:] = [d for d in dirs if not d.startswith(".")]
        for name in files:
            if name.startswith("."):
                continue
            full = os.path.join(cur, name)
            try:
                st = os.lstat(full)
                if not os.path.isfile(full) or os.path.islink(full):
                    continue
                found.append((st.st_mtime, file_entry(full, st)))
            except Exception:
                pass
    found.sort(key=lambda x: x[0], reverse=True)
    return [item for _t, item in found[:limit]]

def send_json(wfile, obj):
    wfile.write((json.dumps(obj) + "\n").encode("utf-8"))
    wfile.flush()

def read_exact(rfile, n):
    chunks = []
    rem = n
    while rem > 0:
        data = rfile.read(min(rem, CHUNK_MAX))
        if not data:
            raise EOFError("Unexpected EOF")
        chunks.append(data)
        rem -= len(data)
    return b"".join(chunks)

def handle_sftp_loop(rfile, wfile):
    while True:
        line = rfile.readline()
        if not line:
            return
        try:
            req = json.loads(line.decode("utf-8"))
            op = req.get("op")
            if op == "stat":
                p = safe_home_path(req["path"])
                if not os.path.exists(p):
                    send_json(wfile, {"ok": True, "exists": False})
                else:
                    send_json(wfile, {"ok": True, "exists": True, "file": file_entry(p)})
            elif op == "list":
                p = safe_home_path(req["path"])
                entries = []
                for name in sorted(os.listdir(p)):
                    full = os.path.join(p, name)
                    try:
                        entries.append(file_entry(full, os.stat(full)))
                    except Exception:
                        pass
                send_json(wfile, {"ok": True, "entries": entries})
            elif op == "pread":
                p = safe_home_path(req["path"])
                offset = int(req.get("offset", 0))
                length = max(0, min(int(req.get("len", 65536)), CHUNK_MAX))
                with open(p, "rb") as f:
                    f.seek(offset)
                    data = f.read(length)
                send_json(wfile, {"ok": True, "size": len(data)})
                if data:
                    wfile.write(data)
                    wfile.flush()
            elif op == "pwrite":
                p = safe_home_path(req["path"])
                offset = int(req.get("offset", 0))
                length = max(0, min(int(req.get("len", 0)), CHUNK_MAX))
                truncate = bool(req.get("truncate", False))
                data = read_exact(rfile, length) if length > 0 else b""
                os.makedirs(os.path.dirname(p), exist_ok=True)
                mode = "wb" if truncate else ("r+b" if os.path.exists(p) else "wb")
                with open(p, mode) as f:
                    f.seek(offset)
                    if data:
                        f.write(data)
                send_json(wfile, {"ok": True})
            elif op == "mkdir":
                p = safe_home_path(req["path"])
                os.makedirs(p, exist_ok=True)
                send_json(wfile, {"ok": True})
            elif op == "create":
                p = safe_home_path(req["path"])
                os.makedirs(os.path.dirname(p), exist_ok=True)
                open(p, "ab").close()
                send_json(wfile, {"ok": True})
            elif op == "rmdir":
                p = safe_home_path(req["path"])
                os.rmdir(p)
                send_json(wfile, {"ok": True})
            elif op == "rm":
                p = safe_home_path(req["path"])
                os.unlink(p)
                send_json(wfile, {"ok": True})
            elif op == "rename":
                old_p = safe_home_path(req["old"])
                new_p = safe_home_path(req["new"])
                os.rename(old_p, new_p)
                send_json(wfile, {"ok": True})
            elif op == "copy":
                src_p = safe_home_path(req["src"])
                dst_p = safe_home_path(req["dst"])
                shutil.copy2(src_p, dst_p)
                send_json(wfile, {"ok": True})
            else:
                send_json(wfile, {"ok": False, "error": f"Unknown op: {op}"})
        except PermissionError as e:
            send_json(wfile, {"ok": False, "security": True, "error": str(e)})
        except Exception as e:
            send_json(wfile, {"ok": False, "error": str(e)})

class Handler(socketserver.StreamRequestHandler):
    def handle(self):
        line = self.rfile.readline()
        if not line:
            return
        try:
            req = json.loads(line.decode("utf-8"))
        except Exception:
            return
        cmd = req.get("cmd")
        try:
            if cmd == "ping":
                send_json(self.wfile, {"ok": True})
            elif cmd == "register_sftp_token":
                tok = str(req.get("token", ""))
                if tok:
                    with sftp_tokens_lock:
                        sftp_tokens.add(tok)
                send_json(self.wfile, {"ok": bool(tok)})
            elif cmd == "sftp_session":
                tok = str(req.get("token", ""))
                valid = False
                with sftp_tokens_lock:
                    for existing in list(sftp_tokens):
                        if hmac.compare_digest(existing, tok):
                            valid = True
                            break
                if not valid:
                    send_json(self.wfile, {"ok": False, "error": "Invalid token"})
                    return
                send_json(self.wfile, {"ok": True})
                handle_sftp_loop(self.rfile, self.wfile)
            elif cmd == "clipboard_get":
                send_json(self.wfile, {"ok": True, "text": read_clipboard()})
            elif cmd == "clipboard_set":
                write_clipboard(str(req.get("text", "")))
                send_json(self.wfile, {"ok": True})
            elif cmd == "search_files":
                res = search_files(req.get("root", HOME_DIR), req.get("query", ""), int(req.get("limit", 50)))
                send_json(self.wfile, {"ok": True, "files": res})
            elif cmd == "recent_files":
                res = recent_files(req.get("root", HOME_DIR), int(req.get("limit", 64)))
                send_json(self.wfile, {"ok": True, "files": res})
            elif cmd == "watch_ports":
                last = None
                while True:
                    cur = scan_listening_ports()
                    if cur != last:
                        send_json(self.wfile, {"event": "ports", "ports": cur})
                        last = cur
                    time.sleep(1.5)
            elif cmd == "watch_fs":
                prev = snapshot_dirs(HOME_DIR)
                while True:
                    time.sleep(2.0)
                    cur = snapshot_dirs(HOME_DIR)
                    changed = [p for p, m in cur.items() if prev.get(p) != m]
                    changed += [p for p in prev.keys() if p not in cur]
                    if changed:
                        send_json(self.wfile, {"event": "fs_events", "paths": changed[:64]})
                    prev = cur
            elif cmd == "stream_logs":
                source = req.get("source", "dmesg")
                if source == "journald" and shutil.which("journalctl"):
                    proc_cmd = ["journalctl", "-f", "-n", "30", "--no-pager"]
                elif source == "dmesg" and shutil.which("dmesg"):
                    proc_cmd = ["dmesg", "-w"]
                elif source == "syslog" and os.path.exists("/var/log/syslog"):
                    proc_cmd = ["tail", "-n", "30", "-F", "/var/log/syslog"]
                else:
                    return
                proc = subprocess.Popen(proc_cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
                try:
                    for out_line in proc.stdout:
                        send_json(self.wfile, {"event": "log", "line": out_line.rstrip("\r\n")})
                finally:
                    proc.terminate()
            elif cmd == "watch_urls":
                with url_subscribers_lock:
                    url_subscribers.append(self.wfile)
                try:
                    while True:
                        if not self.rfile.readline():
                            break
                finally:
                    with url_subscribers_lock:
                        if self.wfile in url_subscribers:
                            url_subscribers.remove(self.wfile)
            elif cmd == "url_result":
                req_id = req.get("id")
                handled = bool(req.get("handled", False))
                with url_waiters_lock:
                    item = url_waiters.pop(req_id, None)
                if item:
                    ev, box = item
                    box["handled"] = handled
                    ev.set()
                send_json(self.wfile, {"ok": True})
            elif cmd == "open_url":
                url = str(req.get("url", ""))
                with url_subscribers_lock:
                    subs = list(url_subscribers)
                if not subs:
                    send_json(self.wfile, {"handled": False})
                    return
                req_id = str(uuid.uuid4())
                ev = threading.Event()
                box = {"handled": False}
                with url_waiters_lock:
                    url_waiters[req_id] = (ev, box)
                delivered = False
                for sub in subs:
                    try:
                        send_json(sub, {"event": "open_url", "id": req_id, "url": url})
                        delivered = True
                        break
                    except Exception:
                        pass
                if not delivered:
                    with url_waiters_lock:
                        url_waiters.pop(req_id, None)
                    send_json(self.wfile, {"handled": False})
                    return
                ev.wait(timeout=58.0)
                with url_waiters_lock:
                    url_waiters.pop(req_id, None)
                send_json(self.wfile, {"handled": box["handled"]})
            else:
                send_json(self.wfile, {"ok": False, "error": f"Unknown cmd: {cmd}"})
        except (BrokenPipeError, ConnectionResetError, OSError):
            return
        except Exception as e:
            try:
                send_json(self.wfile, {"ok": False, "error": str(e)})
            except Exception:
                pass

class Server(socketserver.ThreadingMixIn, socketserver.UnixStreamServer):
    daemon_threads = True
    allow_reuse_address = True

def main():
    os.makedirs(HOME_DIR, exist_ok=True)
    os.makedirs(os.path.dirname(SOCK_PATH), exist_ok=True)
    if os.path.exists(SOCK_PATH):
        os.unlink(SOCK_PATH)
    srv = Server(SOCK_PATH, Handler)
    os.chmod(SOCK_PATH, 0o666)
    srv.serve_forever()

if __name__ == "__main__":
    main()
"""

    /** Kernel-cmdline-style config matching AOSP's weston_start reader */
    fun buildDisplayConfig(
        waylandBridge: Boolean,
        gfxstreamEnabled: Boolean,
        westonForcePixman: Boolean,
    ): String = """
        wayland_bridge=$waylandBridge
        gfxstream_enabled=$gfxstreamEnabled
        weston_force_pixman=$westonForcePixman
    """.trimIndent() + "\n"

    /** Guest-side weston_start launcher matching AOSP's Ferrochrome behavior */
    fun buildWestonStartScript(): String = WESTON_START_SH.replace("@@D@@", "$")

    private const val WESTON_START_SH = """#!/bin/sh
# AOSP-style guest display launcher for LXC
CONF="/etc/ferrochrome/display.conf"
WAYLAND_BRIDGE=false
GFXSTREAM=false
FORCE_PIXMAN=true

if [ -f "@@D@@CONF" ]; then
    . "@@D@@CONF" 2>/dev/null || true
    WAYLAND_BRIDGE="@@D@@{wayland_bridge:-false}"
    GFXSTREAM="@@D@@{gfxstream_enabled:-false}"
    FORCE_PIXMAN="@@D@@{weston_force_pixman:-true}"
fi

# In multi-window Wayland mode, let individual GUI apps connect directly to wayland-0
if [ "@@D@@WAYLAND_BRIDGE" = "true" ]; then
    exit 0
fi

export XDG_RUNTIME_DIR=/mnt/wayland/xdg
export WAYLAND_DISPLAY=/mnt/wayland/wayland-0
export XKB_CONFIG_ROOT=/mnt/wayland/xkb
export TMPDIR=/tmp
export BROWSER=/usr/local/bin/xdg-open
if [ "@@D@@GFXSTREAM" = "true" ]; then
    export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/freedreno_icd.aarch64.json
else
    export VK_ICD_FILENAMES=/usr/share/vulkan/icd.d/lvp_icd.aarch64.json
fi
if [ -f /usr/local/lib/libnomemfd.so ]; then
    export LD_PRELOAD=/usr/local/lib/libnomemfd.so
fi

mkdir -p /mnt/wayland/xdg
chmod 700 /mnt/wayland/xdg 2>/dev/null || true
chmod 777 /mnt/wayland 2>/dev/null || true
chmod 666 /mnt/wayland/wayland-0 2>/dev/null || true

PIDFILE=/tmp/weston_start.pid
if [ -f "@@D@@PIDFILE" ] && kill -0 "@@D@@(cat "@@D@@PIDFILE" 2>/dev/null)" 2>/dev/null; then
    exit 0
fi

# 1) Installed Wayland desktop sessions (with dbus-run-session)
run_session() {
    if command -v dbus-run-session >/dev/null 2>&1; then
        XDG_SESSION_TYPE=wayland nohup dbus-run-session "@@D@@@" >/mnt/wayland/desktop.log 2>&1 &
    else
        XDG_SESSION_TYPE=wayland nohup "@@D@@@" >/mnt/wayland/desktop.log 2>&1 &
    fi
    echo @@D@@! >"@@D@@PIDFILE"
}

if command -v startplasma-wayland >/dev/null 2>&1; then
    run_session startplasma-wayland
    exit 0
fi
if command -v gnome-session >/dev/null 2>&1; then
    run_session gnome-session --session=gnome
    exit 0
fi
if command -v sway >/dev/null 2>&1; then
    run_session sway
    exit 0
fi
if command -v labwc >/dev/null 2>&1; then
    run_session labwc
    exit 0
fi
if command -v wayfire >/dev/null 2>&1; then
    run_session wayfire
    exit 0
fi

# 2) Default fallback: Weston (just like original Ferrochrome image)
if command -v weston >/dev/null 2>&1; then
    mkdir -p /root/.config
    if [ ! -f /root/.config/weston.ini ]; then
        {
            echo "[core]"
            echo "renderer=pixman"
            if command -v Xwayland >/dev/null 2>&1; then
                echo "xwayland=true"
            fi
        } >/root/.config/weston.ini
    fi
    WESTON_ARGS="--fullscreen --socket=wayland-1"
    if [ "@@D@@FORCE_PIXMAN" = "true" ] || [ "@@D@@GFXSTREAM" != "true" ]; then
        WESTON_ARGS="--use-pixman @@D@@WESTON_ARGS"
    fi
    nohup weston @@D@@WESTON_ARGS >/mnt/wayland/desktop.log 2>&1 &
    echo @@D@@! >"@@D@@PIDFILE"

    # If an X11 desktop is installed and Xwayland is available, auto-launch it inside Weston
    for xde in startxfce4 startlxqt mate-session cinnamon-session; do
        if command -v "@@D@@xde" >/dev/null 2>&1 && command -v Xwayland >/dev/null 2>&1; then
            (
                sleep 2
                WAYLAND_DISPLAY=wayland-1 DISPLAY=:0 nohup "@@D@@xde" >>/mnt/wayland/desktop.log 2>&1 &
            ) &
            break
        fi
    done
    exit 0
fi

echo "weston-not-installed: run apt-get install -y weston" >/mnt/wayland/desktop.log
exit 1
"""
}
