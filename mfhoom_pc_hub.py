#!/usr/bin/env python3
"""MFHOOM PC Hub — Universal Cross-Device Local Sync & Media Hub (PC <-> Phone, PC <-> PC, Multi-Broadcast).

Uses Python standard libraries (zero third-party dependencies required).
Runs an embedded HTTP server (port 8765) and UDP Discovery (port 45454).
Opens a modern dark web interface at http://127.0.0.1:8765 for multi-device transfers.
"""

from __future__ import annotations

import http.server
import json
import os
import re
import socket
import sys
import threading
import time
import urllib.parse
import urllib.request
import uuid
import webbrowser

UDP_PORT = 45454
HTTP_PORT = 8765
BROADCAST_INTERVAL = 3.0
DEVICE_TIMEOUT = 10.0

DOWNLOAD_DIR = os.path.join(os.path.expanduser("~"), "Downloads", "MFHOOM_Sync")
os.makedirs(DOWNLOAD_DIR, exist_ok=True)

PC_ID = uuid.uuid4().hex[:8]
HOSTNAME = socket.gethostname() or "MFHOOM-PC"

discovered_devices: dict[str, dict] = {}
devices_lock = threading.Lock()
received_log: list[dict] = []


def get_local_ip() -> str:
    """Return primary local LAN IPv4 address."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
    except Exception:
        ip = "127.0.0.1"
    finally:
        s.close()
    return ip


LOCAL_IP = get_local_ip()


# ─── UDP Discovery Service ───────────────────────────────────────────────────

def udp_broadcast_worker():
    """Broadcast presence on LAN every 3 seconds."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)

    while True:
        try:
            payload = json.dumps({
                "device_id": PC_ID,
                "device_name": f"💻 {HOSTNAME}",
                "device_type": "PC",
                "http_port": HTTP_PORT,
            }).encode("utf-8")

            # Broadcast to 255.255.255.255
            try:
                sock.sendto(payload, ("255.255.255.255", UDP_PORT))
            except Exception:
                pass

            # Prune stale devices
            now = time.time()
            with devices_lock:
                stale = [dev_id for dev_id, info in discovered_devices.items() if now - info["last_seen"] > DEVICE_TIMEOUT]
                for dev_id in stale:
                    del discovered_devices[dev_id]

        except Exception as exc:
            pass

        time.sleep(BROADCAST_INTERVAL)


def udp_listener_worker():
    """Listen for UDP heartbeats from Android phones and other PCs."""
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    except Exception:
        pass
    try:
        sock.bind(("", UDP_PORT))
    except Exception as exc:
        print(f"[!] تحذير: تعذر حجز منفذ الاكتشاف UDP {UDP_PORT}: {exc}")
        return

    while True:
        try:
            data, addr = sock.recvfrom(2048)
            sender_ip = addr[0]
            if sender_ip == LOCAL_IP and data.decode("utf-8", "ignore").find(PC_ID) != -1:
                continue  # Ignore self

            info = json.loads(data.decode("utf-8", "ignore"))
            dev_id = info.get("device_id")
            if not dev_id or dev_id == PC_ID:
                continue

            with devices_lock:
                discovered_devices[dev_id] = {
                    "id": dev_id,
                    "name": info.get("device_name", "جهاز مجهول"),
                    "type": info.get("device_type", "UNKNOWN"),
                    "ip": sender_ip,
                    "port": info.get("http_port", HTTP_PORT),
                    "last_seen": time.time(),
                }
        except Exception:
            continue


# ─── Web Interface & HTTP API ────────────────────────────────────────────────

WEB_HTML = """<!DOCTYPE html>
<html lang="ar" dir="rtl">
<head>
    <meta charset="utf-8">
    <meta name="viewport" content="width=device-width, initial-scale=1">
    <title>MFHOOM PC Hub • المزامنة الشاملة</title>
    <style>
        :root {
            --bg: #0B1120;
            --card: #111827;
            --card-sub: #1F2937;
            --primary: #2563EB;
            --primary-hover: #1D4ED8;
            --success: #10B981;
            --purple: #7C3AED;
            --text: #F9FAFB;
            --text-muted: #9CA3AF;
            --border: #374151;
        }
        * { box-sizing: border-box; margin: 0; padding: 0; font-family: -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, Helvetica, Arial, sans-serif; }
        body { background: var(--bg); color: var(--text); padding: 24px; min-height: 100vh; }
        .wrapper { max-width: 900px; margin: auto; }
        header { display: flex; justify-content: space-between; align-items: center; padding-bottom: 20px; border-bottom: 1px solid var(--border); margin-bottom: 24px; }
        h1 { font-size: 22px; color: #60A5FA; display: flex; align-items: center; gap: 8px; }
        .badge { background: #065F46; color: #34D399; font-size: 12px; padding: 4px 10px; border-radius: 9999px; font-weight: bold; }
        .grid { display: grid; grid-template-columns: 1fr 1fr; gap: 20px; }
        @media (max-width: 768px) { .grid { grid-template-columns: 1fr; } }
        .card { background: var(--card); border: 1px solid var(--border); border-radius: 14px; padding: 20px; margin-bottom: 20px; }
        .card h2 { font-size: 16px; margin-bottom: 14px; color: var(--text); display: flex; justify-content: space-between; align-items: center; }
        .device-item { display: flex; align-items: center; padding: 12px; background: var(--card-sub); border-radius: 10px; margin-bottom: 8px; cursor: pointer; transition: 0.2s; }
        .device-item:hover { background: #2D3748; }
        .device-item input { margin-left: 12px; transform: scale(1.3); cursor: pointer; }
        .device-info { flex: 1; }
        .device-name { font-weight: bold; font-size: 14px; }
        .device-meta { font-size: 11px; color: var(--text-muted); margin-top: 2px; }
        .btn { padding: 10px 16px; border-radius: 8px; border: none; font-weight: bold; cursor: pointer; transition: 0.2s; font-size: 13px; display: inline-flex; align-items: center; justify-content: center; gap: 6px; }
        .btn-primary { background: var(--primary); color: white; }
        .btn-primary:hover { background: var(--primary-hover); }
        .btn-success { background: var(--success); color: white; }
        .btn-purple { background: var(--purple); color: white; }
        .btn-secondary { background: var(--border); color: var(--text); }
        .btn-block { width: 100%; margin-top: 10px; padding: 12px; }
        textarea, input[type=text] { width: 100%; background: var(--card-sub); border: 1px solid var(--border); border-radius: 8px; padding: 12px; color: var(--text); font-size: 14px; resize: none; margin-bottom: 10px; }
        textarea:focus, input[type=text]:focus { outline: none; border-color: var(--primary); }
        .file-drop { border: 2px dashed var(--border); border-radius: 10px; padding: 20px; text-align: center; cursor: pointer; margin-bottom: 10px; background: rgba(31, 41, 55, 0.4); }
        .file-drop:hover { border-color: var(--primary); }
        .log-box { max-height: 200px; overflow-y: auto; background: var(--card-sub); border-radius: 8px; padding: 10px; font-size: 12px; }
        .log-item { padding: 6px 0; border-bottom: 1px solid #2D3748; }
        .empty-msg { text-align: center; color: var(--text-muted); padding: 20px 0; font-size: 13px; }
    </style>
</head>
<body>
    <div class="wrapper">
        <header>
            <div>
                <h1>💻 MFHOOM PC Hub</h1>
                <p style="color: var(--text-muted); font-size: 13px; margin-top: 4px;">جهاز: <strong>HOSTNAME_PLACEHOLDER</strong> • عنوان: <strong>LOCAL_IP_PLACEHOLDER:8765</strong></p>
            </div>
            <span class="badge">● متصل بالشبكة</span>
        </header>

        <div class="grid">
            <!-- ── Left Column: Discovered Devices ── -->
            <div>
                <div class="card">
                    <h2>
                        <span>📡 الأجهزة المتاحة على الشبكة</span>
                        <button class="btn btn-secondary" onclick="toggleSelectAll()" id="btnSelectAll">تحديد الكل</button>
                    </h2>
                    <div id="devicesContainer">
                        <div class="empty-msg">جاري مسح الشبكة والبحث عن الهواتف وأجهزة الكمبيوتر...</div>
                    </div>
                </div>

                <div class="card">
                    <h2>📂 المجلد المستقبل (Downloads/MFHOOM_Sync)</h2>
                    <p style="font-size: 12px; color: var(--text-muted); margin-bottom: 10px;">يتم حفظ جميع الملفات الواردة من الهواتف وأجهزة الـ PC تلقائياً هنا:</p>
                    <div id="receivedList" class="log-box">
                        <div class="empty-msg">لا توجد ملفات جديدة بعد</div>
                    </div>
                </div>
            </div>

            <!-- ── Right Column: Actions ── -->
            <div>
                <!-- Send Files -->
                <div class="card">
                    <h2>📁 إرسال ملفات للأجهزة المحددة</h2>
                    <div class="file-drop" onclick="document.getElementById('fileInput').click()">
                        <span id="fileDropLabel">📄 اضغط هنا لاختيار ملف أو عدة ملفات</span>
                        <input type="file" id="fileInput" multiple style="display:none;" onchange="handleFilesSelected()">
                    </div>
                    <button class="btn btn-primary btn-block" onclick="sendSelectedFiles()">🚀 إرسال الملفات الآن</button>
                </div>

                <!-- Send Text/Link -->
                <div class="card">
                    <h2>📋 إرسال نص / رابط للجميع</h2>
                    <textarea id="textPayload" rows="3" placeholder="اكتب نصاً، رابط يوتيوب، أو ملاحظة لبثها فوراً للأجهزة المختارة..."></textarea>
                    <button class="btn btn-success btn-block" onclick="sendBroadcastText()">📡 بث النص للأجهزة المحددة</button>
                </div>

                <div class="card">
                    <h2>📝 سجل النشاط</h2>
                    <div id="activityLog" class="log-box">
                        <div class="log-item">جاهز للإرسال والاستقبال.</div>
                    </div>
                </div>
            </div>
        </div>
    </div>

    <script>
        let allSelected = false;

        async function fetchDevices() {
            try {
                const res = await fetch('/api/devices');
                const devices = await res.json();
                renderDevices(devices);
            } catch (e) {}
        }

        async function fetchReceived() {
            try {
                const res = await fetch('/api/received');
                const files = await res.json();
                renderReceived(files);
            } catch (e) {}
        }

        function renderDevices(devices) {
            const container = document.getElementById('devicesContainer');
            if (!devices || devices.length === 0) {
                container.innerHTML = '<div class="empty-msg">لم يتم العثور على أجهزة أخرى حالياً.<br>تأكد من فتح تطبيق MFHOOM على الهاتف أو جهاز آخر على نفس الواي فاي.</div>';
                return;
            }

            // Keep track of previously checked IDs
            const checkedIds = new Set();
            document.querySelectorAll('.dev-chk:checked').forEach(c => checkedIds.add(c.value));

            let html = '';
            devices.forEach(dev => {
                const isChecked = checkedIds.has(dev.ip) || allSelected ? 'checked' : '';
                const icon = (dev.type.toUpperCase() === 'PC') ? '💻' : '📱';
                html += `
                    <div class="device-item" onclick="toggleItem(event, '${dev.ip}')">
                        <input type="checkbox" class="dev-chk" value="${dev.ip}" data-port="${dev.port}" ${isChecked}>
                        <div class="device-info">
                            <div class="device-name">${icon} ${dev.name}</div>
                            <div class="device-meta">${dev.ip}:${dev.port} • متصل الآن</div>
                        </div>
                    </div>
                `;
            });
            container.innerHTML = html;
        }

        function renderReceived(files) {
            const list = document.getElementById('receivedList');
            if (!files || files.length === 0) {
                list.innerHTML = '<div class="empty-msg">لا توجد ملفات جديدة بعد</div>';
                return;
            }
            let html = '';
            files.forEach(f => {
                html += `<div class="log-item">📥 <strong>${f.name}</strong> (${f.size})</div>`;
            });
            list.innerHTML = html;
        }

        function toggleItem(event, ip) {
            if (event.target.tagName === 'INPUT') return;
            const chk = document.querySelector(`.dev-chk[value="${ip}"]`);
            if (chk) chk.checked = !chk.checked;
        }

        function toggleSelectAll() {
            allSelected = !allSelected;
            document.querySelectorAll('.dev-chk').forEach(c => c.checked = allSelected);
            document.getElementById('btnSelectAll').textContent = allSelected ? 'إلغاء التحديد' : 'تحديد الكل';
        }

        function getSelectedTargets() {
            const targets = [];
            document.querySelectorAll('.dev-chk:checked').forEach(c => {
                targets.push({ ip: c.value, port: parseInt(c.dataset.port || '8765') });
            });
            return targets;
        }

        function log(msg) {
            const box = document.getElementById('activityLog');
            const time = new Date().toLocaleTimeString();
            box.innerHTML = `<div class="log-item">[${time}] ${msg}</div>` + box.innerHTML;
        }

        function handleFilesSelected() {
            const files = document.getElementById('fileInput').files;
            if (files.length > 0) {
                document.getElementById('fileDropLabel').textContent = `تم اختيار ${files.length} ملف: ${files[0].name} ${files.length > 1 ? '...' : ''}`;
            }
        }

        async function sendSelectedFiles() {
            const targets = getSelectedTargets();
            if (targets.length === 0) {
                alert('يرجى تحديد جهاز واحد على الأقل من القائمة');
                return;
            }
            const input = document.getElementById('fileInput');
            if (!input.files || input.files.length === 0) {
                alert('يرجى اختيار ملف أولاً');
                return;
            }

            log(`جاري إرسال ${input.files.length} ملف إلى ${targets.length} جهاز...`);
            const formData = new FormData();
            for (let i = 0; i < input.files.length; i++) {
                formData.append('files', input.files[i]);
            }
            formData.append('targets', JSON.stringify(targets));

            try {
                const res = await fetch('/api/send_files', { method: 'POST', body: formData });
                const data = await res.json();
                log(`✅ النتيجة: ${data.message || 'اكتمل الإرسال'}`);
                alert('تم إرسال الملفات بنجاح!');
            } catch (e) {
                log(`❌ خطأ في الإرسال: ${e.message}`);
                alert('حدث خطأ أثناء الإرسال');
            }
        }

        async function sendBroadcastText() {
            const targets = getSelectedTargets();
            if (targets.length === 0) {
                alert('يرجى تحديد جهاز واحد على الأقل من القائمة');
                return;
            }
            const text = document.getElementById('textPayload').value.trim();
            if (!text) {
                alert('يرجى كتابة نص أو رابط أولاً');
                return;
            }

            log(`جاري بث النص إلى ${targets.length} جهاز...`);
            try {
                const res = await fetch('/api/send_text', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ targets: targets, text: text })
                });
                const data = await res.json();
                log(`✅ تم إرسال النص إلى ${data.sent || targets.length} جهاز`);
                alert('تم بث النص بنجاح!');
            } catch (e) {
                log(`❌ خطأ في بث النص: ${e.message}`);
            }
        }

        setInterval(fetchDevices, 2500);
        setInterval(fetchReceived, 5000);
        fetchDevices();
        fetchReceived();
    </script>
</body>
</html>
"""


class HubRequestHandler(http.server.BaseHTTPRequestHandler):

    def log_message(self, format, *args):
        # Quiet standard HTTP access logs
        return

    def do_GET(self):
        url = urllib.parse.urlparse(self.path)
        path = url.path

        if path == "/" or path == "/index.html":
            html = WEB_HTML.replace("HOSTNAME_PLACEHOLDER", HOSTNAME).replace("LOCAL_IP_PLACEHOLDER", LOCAL_IP)
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.end_headers()
            self.wfile.write(html.encode("utf-8"))
            return

        if path == "/api/devices":
            with devices_lock:
                devs = list(discovered_devices.values())
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(json.dumps(devs).encode("utf-8"))
            return

        if path == "/api/status" or path == "/api/ping":
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(json.dumps({"status": "ok", "name": HOSTNAME, "type": "PC"}).encode("utf-8"))
            return

        if path == "/api/received":
            files = []
            if os.path.exists(DOWNLOAD_DIR):
                for f in sorted(os.listdir(DOWNLOAD_DIR), key=lambda x: os.path.getmtime(os.path.join(DOWNLOAD_DIR, x)), reverse=True):
                    fp = os.path.join(DOWNLOAD_DIR, f)
                    if os.path.isfile(fp):
                        sz = os.path.getsize(fp)
                        files.append({"name": f, "size": format_size(sz)})
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(json.dumps(files[:20]).encode("utf-8"))
            return

        self.send_error(404, "Not Found")

    def do_POST(self):
        url = urllib.parse.urlparse(self.path)
        path = url.path
        content_length = int(self.headers.get("Content-Length", 0))

        # ── 1. POST /text or /api/text (Receive from Phone/PC) ──
        if path == "/text" or path == "/api/text":
            body = self.rfile.read(content_length).decode("utf-8", "ignore")
            sender = self.client_address[0]
            text = body
            try:
                data = json.loads(body)
                text = data.get("text", body)
                sender = data.get("sender", sender)
            except Exception:
                pass

            print(f"\n[+] 📋 استلام نص من {sender}:")
            print(f"    {text}\n")

            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(b'{"status":"ok","message":"text received"}')
            return

        # ── 2. POST /upload (Receive file from Phone/PC) ──
        if path == "/upload" or path == "/api/upload":
            raw_filename = self.headers.get("X-File-Name", f"received_{int(time.time())}.bin")
            filename = urllib.parse.unquote(raw_filename)
            filename = re.sub(r'[\\/*?:"<>|]', "_", filename)

            dest_path = os.path.join(DOWNLOAD_DIR, filename)
            counter = 1
            stem, ext = os.path.splitext(filename)
            while os.path.exists(dest_path):
                dest_path = os.path.join(DOWNLOAD_DIR, f"{stem}_{counter}{ext}")
                counter += 1

            with open(dest_path, "wb") as f:
                remaining = content_length
                while remaining > 0:
                    chunk = self.rfile.read(min(remaining, 65536))
                    if not chunk:
                        break
                    f.write(chunk)
                    remaining -= len(chunk)

            size_str = format_size(os.path.getsize(dest_path))
            print(f"\n[+] 📥 تم استلام وحفظ ملف: {os.path.basename(dest_path)} ({size_str})")
            print(f"    المسار: {dest_path}\n")

            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(json.dumps({"status": "ok", "filename": os.path.basename(dest_path)}).encode("utf-8"))
            return

        # ── 3. POST /api/send_text (From Web UI to selected targets) ──
        if path == "/api/send_text":
            body = self.rfile.read(content_length).decode("utf-8", "ignore")
            data = json.loads(body)
            targets = data.get("targets", [])
            text = data.get("text", "")

            sent_count = 0
            for tgt in targets:
                ip = tgt.get("ip")
                port = tgt.get("port", HTTP_PORT)
                if send_text_to_device(ip, port, text):
                    sent_count += 1

            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            self.wfile.write(json.dumps({"status": "ok", "sent": sent_count}).encode("utf-8"))
            return

        # ── 4. POST /api/send_files (From Web UI to selected targets) ──
        if path == "/api/send_files":
            content_type = self.headers.get("Content-Type", "")
            if not "boundary=" in content_type:
                self.send_error(400, "Missing boundary")
                return

            boundary = content_type.split("boundary=")[1].strip().encode("utf-8")
            raw_body = self.rfile.read(content_length)

            parts = raw_body.split(b"--" + boundary)
            targets = []
            files_to_send = []

            for part in parts:
                if not part or part == b"--\r\n":
                    continue
                header_end = part.find(b"\r\n\r\n")
                if header_end == -1:
                    continue
                part_header = part[:header_end].decode("utf-8", "ignore")
                part_body = part[header_end + 4:-2]  # strip trailing \r\n

                if 'name="targets"' in part_header:
                    try:
                        targets = json.loads(part_body.decode("utf-8"))
                    except Exception:
                        pass
                elif 'name="files"' in part_header and 'filename="' in part_header:
                    m = re.search(r'filename="([^"]+)"', part_header)
                    fn = m.group(1) if m else "file.bin"
                    files_to_send.append((fn, part_body))

            total_sent = 0
            for fn, fbytes in files_to_send:
                for tgt in targets:
                    ip = tgt.get("ip")
                    port = tgt.get("port", HTTP_PORT)
                    if send_file_to_device(ip, port, fn, fbytes):
                        total_sent += 1

            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.end_headers()
            msg = f"تم إرسال {len(files_to_send)} ملف إلى {len(targets)} جهاز بنجاح"
            self.wfile.write(json.dumps({"status": "ok", "message": msg}).encode("utf-8"))
            return

        self.send_error(404, "Not Found")


def send_text_to_device(ip: str, port: int, text: str) -> bool:
    try:
        url = f"http://{ip}:{port}/api/text"
        payload = json.dumps({"text": text, "sender": f"💻 {HOSTNAME}"}).encode("utf-8")
        req = urllib.request.Request(url, data=payload, headers={"Content-Type": "application/json"})
        with urllib.request.urlopen(req, timeout=4) as resp:
            return resp.status in (200, 201)
    except Exception as exc:
        print(f"[!] خطأ في إرسال النص إلى {ip}: {exc}")
        return False


def send_file_to_device(ip: str, port: int, filename: str, data: bytes) -> bool:
    try:
        url = f"http://{ip}:{port}/upload"
        headers = {
            "Content-Type": "application/octet-stream",
            "X-File-Name": urllib.parse.quote(filename),
            "Content-Length": str(len(data)),
        }
        req = urllib.request.Request(url, data=data, headers=headers)
        with urllib.request.urlopen(req, timeout=30) as resp:
            return resp.status in (200, 201)
    except Exception as exc:
        print(f"[!] خطأ في إرسال الملف إلى {ip}: {exc}")
        return False


def format_size(bytes_val: int) -> str:
    kb = bytes_val / 1024.0
    mb = kb / 1024.0
    gb = mb / 1024.0
    if gb >= 1.0:
        return f"{gb:.2f} GB"
    if mb >= 1.0:
        return f"{mb:.1f} MB"
    if kb >= 1.0:
        return f"{kb:.0f} KB"
    return f"{bytes_val} B"


def main():
    print("=" * 60)
    print("       🚀 MFHOOM PC Hub — المزامنة الشاملة عبر الواي فاي")
    print("=" * 60)
    print(f"[*] اسم الجهاز: {HOSTNAME}")
    print(f"[*] عنوان IP المحلي: http://{LOCAL_IP}:{HTTP_PORT}")
    print(f"[*] مجلد الحفظ التلقائي: {DOWNLOAD_DIR}")
    print("=" * 60)

    # Start UDP Discovery threads
    t_bcast = threading.Thread(target=udp_broadcast_worker, daemon=True)
    t_listen = threading.Thread(target=udp_listener_worker, daemon=True)
    t_bcast.start()
    t_listen.start()

    # Start HTTP Server
    server = http.server.ThreadingHTTPServer(("0.0.0.0", HTTP_PORT), HubRequestHandler)
    print(f"[+] الخادم يعمل الآن على http://127.0.0.1:{HTTP_PORT} وعلى الشبكة http://{LOCAL_IP}:{HTTP_PORT}")
    print("[*] جاري فتح واجهة التحكم في المتصفح...")

    threading.Thread(target=lambda: (time.sleep(1), webbrowser.open(f"http://127.0.0.1:{HTTP_PORT}")), daemon=True).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n[*] تم إيقاف الخادم.")
        server.server_close()


if __name__ == "__main__":
    main()
