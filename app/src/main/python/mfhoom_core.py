"""MFHOOM Mobile Core — Reusable media download, language/format & account logic for Android (Chaquopy)."""

from __future__ import annotations

import json
import os
import re
import shutil
import socket
import subprocess
import sys
import time
import urllib.parse
import uuid

try:
    import tkinter as tk
    from tkinter import filedialog, messagebox, ttk
except ImportError:
    tk = None
    filedialog = None
    messagebox = None
    ttk = None

try:
    import yt_dlp
except ImportError:
    yt_dlp = None

BASE_DIR = os.path.dirname(os.path.abspath(__file__))
RECEIVED_DIR = os.path.join(BASE_DIR, "Received_Files")
SHARED_DIR = os.path.join(BASE_DIR, "Shared_To_Phone")
DOWNLOADED_DIR = os.path.join(BASE_DIR, "Downloaded_Media")
ACCOUNTS_DIR = os.path.join(BASE_DIR, "accounts")
ACCOUNTS_INDEX_FILE = os.path.join(ACCOUNTS_DIR, "accounts_index.json")
LOCAL_COOKIES_FILE = os.path.join(BASE_DIR, "local_cookies.txt")
HTTP_PORT = 8080

GOOGLE_AUTH_COOKIE_NAMES = {
    "SID",
    "HSID",
    "SSID",
    "APISID",
    "SAPISID",
    "__Secure-1PSID",
    "__Secure-3PSID",
}

WINDOWS_RESERVED_NAMES = {
    "CON", "PRN", "AUX", "NUL",
    *(f"COM{i}" for i in range(1, 10)),
    *(f"LPT{i}" for i in range(1, 10)),
}

QUALITY_PROFILES: dict[str, list[str]] = {
    "أفضل جودة (MP4)": ["-f", "bv*+ba/b", "--merge-output-format", "mp4"],
    "1080p (MP4)": ["-f", "bv*[height<=1080]+ba/b[height<=1080]/bv*+ba/b", "--merge-output-format", "mp4"],
    "720p (MP4)": ["-f", "bv*[height<=720]+ba/b[height<=720]/bv*+ba/b", "--merge-output-format", "mp4"],
    "صوت فقط (MP3)": ["-f", "ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "0"],
}

LANGUAGE_PROFILES: dict[str, str] = {
    "العربية (الافتراضية)": "ar",
    "الإنجليزية (English)": "en",
}

COOKIE_BROWSERS: dict[str, str | None] = {
    "تلقائي (الحساب المحفوظ / بدون)": None,
    "ملف cookies.txt": "file",
}


def init_storage_root(root_dir: str) -> dict[str, str]:
    """Configure writable storage directories (called explicitly from Android MainActivity)."""
    global BASE_DIR, RECEIVED_DIR, SHARED_DIR, DOWNLOADED_DIR, ACCOUNTS_DIR, ACCOUNTS_INDEX_FILE, LOCAL_COOKIES_FILE
    BASE_DIR = root_dir
    RECEIVED_DIR = os.path.join(BASE_DIR, "Received_Files")
    SHARED_DIR = os.path.join(BASE_DIR, "Shared_To_Phone")
    DOWNLOADED_DIR = os.path.join(BASE_DIR, "Downloaded_Media")
    ACCOUNTS_DIR = os.path.join(BASE_DIR, "accounts")
    ACCOUNTS_INDEX_FILE = os.path.join(ACCOUNTS_DIR, "accounts_index.json")
    LOCAL_COOKIES_FILE = os.path.join(BASE_DIR, "local_cookies.txt")
    ensure_directories()
    return {
        "base": BASE_DIR,
        "downloaded": DOWNLOADED_DIR,
        "received": RECEIVED_DIR,
        "shared": SHARED_DIR,
        "accounts": ACCOUNTS_DIR,
    }


def ensure_directories() -> None:
    """Ensure local storage folders exist."""
    for folder in (RECEIVED_DIR, SHARED_DIR, DOWNLOADED_DIR):
        os.makedirs(folder, exist_ok=True)


def build_media_format_and_sub_args(quality_label: str, language_label: str) -> list[str]:
    """Build yt-dlp format (-f) and embedded subtitle flags for the selected quality and language."""
    lang_code = LANGUAGE_PROFILES.get(language_label, "ar")
    sub_args = [
        "--write-subs",
        "--write-auto-subs",
        "--sub-langs",
        f"{lang_code},{lang_code}-orig",
        "--embed-subs",
        "--ignore-errors",
    ]
    if quality_label == "1080p (MP4)":
        return [
            "-f",
            f"bv*[height<=1080]+(ba[language^={lang_code}]/ba)/b[height<=1080]/bv*+ba/b",
            "--merge-output-format",
            "mp4",
            *sub_args,
        ]
    if quality_label == "720p (MP4)":
        return [
            "-f",
            f"bv*[height<=720]+(ba[language^={lang_code}]/ba)/b[height<=720]/bv*+ba/b",
            "--merge-output-format",
            "mp4",
            *sub_args,
        ]
    if quality_label == "صوت فقط (MP3)":
        return ["-f", f"ba[language^={lang_code}]/ba/b", "-x", "--audio-format", "mp3", "--audio-quality", "0"]
    return [
        "-f",
        f"bv*+(ba[language^={lang_code}]/ba)/b",
        "--merge-output-format",
        "mp4",
        *sub_args,
    ]


def _accounts_index_path(accounts_dir: str | None = None) -> str:
    return os.path.join(accounts_dir or ACCOUNTS_DIR, "accounts_index.json")


def get_account_dir(account_id: str, accounts_dir: str | None = None) -> str:
    """Resolve an account directory strictly inside accounts_dir."""
    if not account_id or not re.match(r"^[a-zA-Z0-9_-]{1,64}$", account_id):
        raise ValueError(f"Invalid account_id: {account_id!r}")
    return os.path.join(accounts_dir or ACCOUNTS_DIR, account_id)


def get_account_cookies_path(account_id: str, accounts_dir: str | None = None) -> str:
    return os.path.join(get_account_dir(account_id, accounts_dir), "cookies.txt")


def get_account_profile_dir(account_id: str, accounts_dir: str | None = None) -> str:
    return os.path.join(get_account_dir(account_id, accounts_dir), "browser_profile")


def load_accounts_index(accounts_dir: str | None = None) -> dict[str, object]:
    """Load accounts_index.json safely, returning a clean default structure if missing."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    index_path = _accounts_index_path(target_dir)
    default_data: dict[str, object] = {"active_account_id": None, "accounts": []}
    if not os.path.isfile(index_path):
        return default_data
    try:
        with open(index_path, "r", encoding="utf-8") as fh:
            raw = json.load(fh)
        if not isinstance(raw, dict):
            return default_data
        accounts = raw.get("accounts")
        if not isinstance(accounts, list):
            accounts = []
        cleaned = [acc for acc in accounts if isinstance(acc, dict) and acc.get("id")]
        active_id = raw.get("active_account_id")
        if active_id and not any(acc.get("id") == active_id for acc in cleaned):
            active_id = cleaned[0]["id"] if cleaned else None
        return {"active_account_id": active_id, "accounts": cleaned}
    except Exception:
        return default_data


def save_accounts_index(index_data: dict[str, object], accounts_dir: str | None = None) -> None:
    """Persist accounts_index.json atomically."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    os.makedirs(target_dir, exist_ok=True)
    index_path = _accounts_index_path(target_dir)
    part_path = f"{index_path}.part"
    with open(part_path, "w", encoding="utf-8", newline="\n") as fh:
        json.dump(index_data, fh, ensure_ascii=False, indent=2)
    os.replace(part_path, index_path)


def add_account_record(
    label: str,
    email: str = "",
    account_id: str | None = None,
    accounts_dir: str | None = None,
) -> dict[str, str]:
    """Create a new account record and folder, set it active, and persist the index."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    os.makedirs(target_dir, exist_ok=True)
    acc_id = account_id or f"acc_{uuid.uuid4().hex[:8]}"
    acc_dir = get_account_dir(acc_id, target_dir)
    os.makedirs(acc_dir, exist_ok=True)
    os.makedirs(get_account_profile_dir(acc_id, target_dir), exist_ok=True)

    clean_label = label.strip() or email.strip() or "حساب جوجل"
    record = {
        "id": acc_id,
        "label": clean_label,
        "email": email.strip(),
        "created_at": time.strftime("%Y-%m-%dT%H:%M:%S"),
    }
    index_data = load_accounts_index(target_dir)
    accounts: list[dict[str, str]] = list(index_data["accounts"])  # type: ignore[arg-type]
    accounts = [acc for acc in accounts if acc.get("id") != acc_id]
    accounts.append(record)
    index_data["accounts"] = accounts
    index_data["active_account_id"] = acc_id
    save_accounts_index(index_data, target_dir)
    return record


def update_account_record(
    account_id: str,
    label: str | None = None,
    email: str | None = None,
    accounts_dir: str | None = None,
) -> bool:
    """Update an existing account's label and/or email."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    index_data = load_accounts_index(target_dir)
    accounts: list[dict[str, str]] = list(index_data["accounts"])  # type: ignore[arg-type]
    updated = False
    for acc in accounts:
        if acc.get("id") == account_id:
            if label is not None and label.strip():
                acc["label"] = label.strip()
            if email is not None:
                acc["email"] = email.strip()
            updated = True
            break
    if updated:
        index_data["accounts"] = accounts
        save_accounts_index(index_data, target_dir)
    return updated


def set_active_account(account_id: str | None, accounts_dir: str | None = None) -> None:
    """Set the active account id (or None for no-account mode)."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    index_data = load_accounts_index(target_dir)
    accounts: list[dict[str, str]] = list(index_data["accounts"])  # type: ignore[arg-type]
    if account_id is not None and not any(acc.get("id") == account_id for acc in accounts):
        return
    index_data["active_account_id"] = account_id
    save_accounts_index(index_data, target_dir)


def remove_account_record(account_id: str, accounts_dir: str | None = None) -> str | None:
    """Remove an account from the index and delete its directory from disk."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    index_data = load_accounts_index(target_dir)
    accounts: list[dict[str, str]] = [
        acc for acc in index_data["accounts"] if acc.get("id") != account_id  # type: ignore[union-attr]
    ]
    new_active = index_data.get("active_account_id")
    if new_active == account_id:
        new_active = accounts[0]["id"] if accounts else None
    index_data["accounts"] = accounts
    index_data["active_account_id"] = new_active
    save_accounts_index(index_data, target_dir)

    try:
        acc_dir = get_account_dir(account_id, target_dir)
        if os.path.isdir(acc_dir):
            shutil.rmtree(acc_dir, ignore_errors=True)
    except ValueError:
        pass
    return new_active  # type: ignore[return-value]


def get_active_cookies_file(accounts_dir: str | None = None) -> str | None:
    """Return path to the active account's cookies.txt if it exists and is non-empty."""
    target_dir = accounts_dir or ACCOUNTS_DIR
    index_data = load_accounts_index(target_dir)
    active_id = index_data.get("active_account_id")
    if not isinstance(active_id, str) or not active_id:
        return None
    try:
        cookie_path = get_account_cookies_path(active_id, target_dir)
        if os.path.isfile(cookie_path) and os.path.getsize(cookie_path) > 0:
            return cookie_path
    except (ValueError, OSError):
        return None
    return None


def has_saved_google_cookies() -> bool:
    """Return True if the active account has a non-empty cookies.txt."""
    return get_active_cookies_file() is not None


def has_valid_google_auth_cookies(cookies: list[dict]) -> bool:
    """Verify whether cookies contain core Google/YouTube authentication cookies."""
    matched: set[str] = set()
    for cookie in cookies:
        name = str(cookie.get("name", ""))
        domain = str(cookie.get("domain", "")).lower()
        value = str(cookie.get("value", ""))
        if name in GOOGLE_AUTH_COOKIE_NAMES and value and ("youtube.com" in domain or "google.com" in domain):
            matched.add(name)
    return len(matched) >= 2


def export_cookies_to_netscape(cookies: list[dict], output_path: str | None = None) -> int:
    """Write cookie dicts to a standard Netscape HTTP Cookie File atomically."""
    target_path = output_path or LOCAL_COOKIES_FILE
    lines = [
        "# Netscape HTTP Cookie File",
        "# Generated automatically by MFHOOM Control Hub",
        "",
    ]
    count = 0
    for cookie in cookies:
        domain = str(cookie.get("domain", "")).strip()
        name = str(cookie.get("name", ""))
        value = str(cookie.get("value", ""))
        path = str(cookie.get("path", "/") or "/")
        if not domain or not name:
            continue
        if any(ch in f"{domain}{path}{name}{value}" for ch in ("\t", "\r", "\n")):
            continue

        include_subdomains = "TRUE" if domain.startswith(".") else "FALSE"
        secure = "TRUE" if cookie.get("secure") else "FALSE"
        raw_expires = cookie.get("expires", 0)
        try:
            exp_num = float(raw_expires) if raw_expires is not None else 0.0
        except (TypeError, ValueError):
            exp_num = 0.0
        expiration = str(int(exp_num)) if exp_num > 0 else "0"

        lines.append("\t".join([domain, include_subdomains, path, secure, expiration, name, value]))
        count += 1

    os.makedirs(os.path.dirname(os.path.abspath(target_path)), exist_ok=True)
    part_path = f"{target_path}.part"
    with open(part_path, "w", encoding="utf-8", newline="\n") as fh:
        fh.write("\n".join(lines) + "\n")
    os.replace(part_path, target_path)
    return count


def classify_ytdlp_error(log_text: str) -> str:
    """Translate common yt-dlp failure messages into clear Arabic guidance."""
    lower = log_text.lower()
    if "sign in to confirm" in lower or "not a bot" in lower:
        return "يوتيوب يطلب التحقق من الهوية/تسجيل الدخول. أضف ملف cookies.txt وجرّب مرة أخرى."
    if "ffmpeg" in lower or "ffprobe" in lower:
        return "صيغة الدمج تتطلب FFmpeg، جارٍ التحويل لصيغة متوافقة مباشرة على الهاتف."
    for line in reversed(log_text.splitlines()):
        if "ERROR:" in line:
            return line.strip()
    return log_text.strip() or "حدث خطأ أثناء التحميل."


def format_size(num_bytes: int) -> str:
    """Format byte counts into readable units."""
    size = float(num_bytes)
    for unit in ("B", "KB", "MB", "GB"):
        if size < 1024.0 or unit == "GB":
            return f"{int(size)} {unit}" if unit == "B" else f"{size:.1f} {unit}"
        size /= 1024.0
    return f"{num_bytes} B"


def is_valid_http_url(url: str) -> bool:
    """Validate that a user-provided media URL uses http(s) and has a host."""
    cleaned = url.strip()
    if not cleaned or cleaned.startswith("-"):
        return False
    parsed = urllib.parse.urlparse(cleaned)
    return parsed.scheme.lower() in ("http", "https") and bool(parsed.netloc)


def sanitize_filename(raw_name: str) -> str:
    """Sanitize uploaded filename and prevent path traversal or reserved device names."""
    base = os.path.basename(raw_name.replace("\\", "/")).strip()
    cleaned = re.sub(r'[<>:"/\\|?*\x00-\x1f]', "_", base).strip(". ")
    if not cleaned:
        return f"upload_{int(time.time())}.bin"
    stem, ext = os.path.splitext(cleaned)
    if stem.upper() in WINDOWS_RESERVED_NAMES:
        stem = f"_{stem}"
    return f"{stem[:140]}{ext[:20]}"


def resolve_safe_child(root_dir: str, raw_name: str) -> str | None:
    """Resolve a single filename strictly inside root_dir; reject traversal attempts."""
    base = os.path.basename(raw_name.replace("\\", "/")).strip()
    if not base or base in (".", "..") or "/" in raw_name or "\\" in raw_name:
        return None
    root_real = os.path.realpath(root_dir)
    target_real = os.path.realpath(os.path.join(root_real, base))
    try:
        if os.path.commonpath([root_real, target_real]) != root_real or target_real == root_real:
            return None
    except ValueError:
        return None
    return target_real


def unique_dest_path(directory: str, raw_name: str) -> str:
    """Return a non-colliding file path strictly inside directory."""
    safe_name = sanitize_filename(raw_name)
    stem, ext = os.path.splitext(safe_name)
    candidate = os.path.join(directory, safe_name)
    counter = 1
    while os.path.exists(candidate):
        candidate = os.path.join(directory, f"{stem}_{counter}{ext}")
        counter += 1
    return candidate


def list_directory_files(directory: str) -> list[dict[str, object]]:
    """Return sorted file metadata for a directory."""
    if not os.path.isdir(directory):
        return []
    items: list[dict[str, object]] = []
    for entry in os.scandir(directory):
        if not entry.is_file() or entry.name.endswith(".part") or entry.name.startswith("."):
            continue
        try:
            stat = entry.stat()
            items.append(
                {
                    "name": entry.name,
                    "size": stat.st_size,
                    "size_text": format_size(stat.st_size),
                    "mtime": stat.st_mtime,
                }
            )
        except OSError:
            continue
    items.sort(key=lambda x: float(x["mtime"]), reverse=True)
    return items


def get_core_status() -> str:
    """Return a quick status string confirming mfhoom_core and yt_dlp readiness."""
    ytdlp_ver = getattr(getattr(yt_dlp, "version", None), "__version__", "غير مثبت") if yt_dlp else "غير مثبت"
    return f"جاهز • Python {sys.version.split()[0]} • yt-dlp {ytdlp_ver}"


_DOWNLOAD_PROGRESS: dict[str, object] = {
    "percent": 0,
    "speed": "",
    "eta": "",
    "status": "idle",
}
_CANCEL_REQUESTED = False


def request_cancel_download() -> None:
    """Signal active yt-dlp download to abort."""
    global _CANCEL_REQUESTED
    _CANCEL_REQUESTED = True


def get_download_progress_json() -> str:
    """Return current download progress as JSON for Android Foreground Service polling."""
    return json.dumps(_DOWNLOAD_PROGRESS)


def _ytdlp_progress_hook(d: dict) -> None:
    global _CANCEL_REQUESTED
    if _CANCEL_REQUESTED:
        raise RuntimeError("DOWNLOAD_CANCELLED_BY_USER")
    status = d.get("status", "")
    if status == "downloading":
        total = d.get("total_bytes") or d.get("total_bytes_estimate") or 0
        downloaded = d.get("downloaded_bytes") or 0
        pct = int((downloaded * 100) / total) if total > 0 else 0
        speed_val = d.get("speed")
        eta_val = d.get("eta")
        speed_str = f"{format_size(int(speed_val))}/s" if speed_val else "..."
        eta_str = f"{int(eta_val)}s" if eta_val is not None else "--"
        _DOWNLOAD_PROGRESS["percent"] = max(0, min(100, pct))
        _DOWNLOAD_PROGRESS["speed"] = speed_str
        _DOWNLOAD_PROGRESS["eta"] = eta_str
        _DOWNLOAD_PROGRESS["status"] = "downloading"
    elif status == "finished":
        _DOWNLOAD_PROGRESS["percent"] = 100
        _DOWNLOAD_PROGRESS["speed"] = "تم"
        _DOWNLOAD_PROGRESS["eta"] = "0s"
        _DOWNLOAD_PROGRESS["status"] = "finished"


def get_android_video_format(quality_label: str) -> str:
    """Return flexible single-file format string prioritizing muxed audio+video without requiring FFmpeg."""
    ql = (quality_label or "").lower()
    if "صوت" in ql or "mp3" in ql or "m4a" in ql or "audio" in ql:
        return "bestaudio[ext=m4a]/bestaudio/best"
    if "360" in ql:
        return "best[height<=360][acodec!=none][vcodec!=none]/18/best[acodec!=none][vcodec!=none]/best"
    if "720" in ql:
        return "best[height<=720][acodec!=none][vcodec!=none]/22/18/best[acodec!=none][vcodec!=none]/best"
    # 1080p / Best / Default
    return "best[acodec!=none][vcodec!=none]/22/18/best"


def download_via_cobalt_fallback(url: str, target_dir: str, quality_label: str = "720p") -> str:
    """Fallback download engine using Cobalt API when yt-dlp is blocked by VPN or IP restrictions."""
    try:
        import requests
    except ImportError:
        return "ERROR: مكتبة requests غير متوفرة لتشغيل المحرك البديل."

    ql = (quality_label or "").lower()
    is_audio = "صوت" in ql or "mp3" in ql or "audio" in ql
    v_quality = "720"
    if "360" in ql:
        v_quality = "360"
    elif "1080" in ql or "best" in ql or "أفضل" in ql:
        v_quality = "1080"

    headers = {
        "Accept": "application/json",
        "Content-Type": "application/json",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36",
    }
    payload = {
        "url": url.strip(),
        "videoQuality": v_quality,
        "downloadMode": "audio" if is_audio else "auto",
    }

    # Public instances to try
    instances = [
        "https://api.cobalt.tools/",
        "https://cobalt-api.kwiatekm.tokyo/",
    ]

    for instance in instances:
        try:
            resp = requests.post(instance, json=payload, headers=headers, timeout=15)
            if resp.status_code == 200:
                data = resp.json()
                media_url = data.get("url")
                if not media_url and data.get("status") in ("tunnel", "redirect"):
                    media_url = data.get("url")
                if media_url:
                    stream_headers = {"User-Agent": headers["User-Agent"]}
                    media_resp = requests.get(media_url, stream=True, timeout=90, headers=stream_headers)
                    media_resp.raise_for_status()

                    ext = "mp3" if is_audio else "mp4"
                    safe_title = f"video_{int(time.time())}"
                    cd = media_resp.headers.get("Content-Disposition", "")
                    if "filename=" in cd:
                        m = re.search(r'filename\*?=(?:UTF-8\'\')?"?([^";]+)"?', cd)
                        if m:
                            safe_title = urllib.parse.unquote(m.group(1).strip())

                    safe_name = sanitize_filename(safe_title)
                    if not safe_name.lower().endswith(f".{ext}"):
                        safe_name = f"{os.path.splitext(safe_name)[0]}.{ext}"
                    dest = unique_dest_path(target_dir, safe_name)

                    with open(dest, "wb") as f:
                        for chunk in media_resp.iter_content(chunk_size=65536):
                            if chunk:
                                f.write(chunk)

                    title = os.path.splitext(os.path.basename(dest))[0]
                    return f"OK: تم تحميل «{title}» (عبر خادم Cobalt البديل)|{title}|{dest}|{target_dir}"
        except Exception:
            continue
    return "ERROR: تعذّر التحميل عبر جميع محاولات yt-dlp ومحرك Cobalt البديل."


def download_media_android(
    url: str,
    quality_label: str = "أفضل جودة (MP4)",
    language_label: str = "العربية (الافتراضية)",
    output_dir: str | None = None,
    cookies_file: str | None = None,
) -> str:
    """Download media using multi-client waterfall (tv_embedded/ios -> web/mweb -> android) with Cobalt fallback."""
    global _CANCEL_REQUESTED
    _CANCEL_REQUESTED = False
    _DOWNLOAD_PROGRESS.update({"percent": 0, "speed": "...", "eta": "--", "status": "starting"})

    if yt_dlp is None:
        return "ERROR: مكتبة yt-dlp غير متوفرة داخل التطبيق."
    if not is_valid_http_url(url):
        return "ERROR: يرجى إدخال رابط يبدأ بـ http:// أو https://"

    is_audio = "صوت" in (quality_label or "").lower() or "mp3" in (quality_label or "").lower() or "m4a" in (quality_label or "").lower()
    default_dir = "/storage/emulated/0/Music/MFHOOM" if is_audio else "/storage/emulated/0/Movies/MFHOOM"
    target_dir = output_dir or default_dir
    os.makedirs(target_dir, exist_ok=True)

    fmt = get_android_video_format(quality_label)

    cookie_path = cookies_file or get_active_cookies_file()
    has_valid_cookie = False
    if cookie_path and os.path.isfile(cookie_path):
        try:
            if os.path.getsize(cookie_path) > 50:
                has_valid_cookie = True
        except OSError:
            pass

    # Multi-Client Waterfall attempts:
    # 1. tv_embedded + ios (often bypasses VPN IPv6 / bot blocks without cookies)
    # 2. web + mweb (uses extracted YouTube cookies)
    # 3. android_vr + android (fallback android clients)
    waterfall_attempts = [
        {"name": "tv_embedded+ios", "clients": ["tv_embedded", "ios"], "use_cookies": False},
        {"name": "web+mweb (cookies)", "clients": ["web", "mweb"], "use_cookies": True},
        {"name": "android_vr+android", "clients": ["android_vr", "android"], "use_cookies": False},
    ]

    last_error = ""

    for attempt in waterfall_attempts:
        if _CANCEL_REQUESTED:
            return "ERROR: تم إلغاء التحميل بواسطة المستخدم."

        ydl_opts: dict[str, object] = {
            "format": fmt,
            "outtmpl": os.path.join(target_dir, "%(title).100B [%(id)s].%(ext)s"),
            "noplaylist": True,
            "quiet": True,
            "no_warnings": True,
            "ignoreerrors": False,
            "force_ipv4": True,
            "source_address": "0.0.0.0",
            "retries": 5,
            "fragment_retries": 5,
            "geo_bypass": True,
            "nocheckcertificate": True,
            "http_headers": {
                "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                "Referer": "https://www.youtube.com/",
            },
            "progress_hooks": [_ytdlp_progress_hook],
            "extractor_args": {"youtube": {"player_client": attempt["clients"]}},
        }

        if attempt["use_cookies"] and has_valid_cookie:
            ydl_opts["cookiefile"] = cookie_path

        try:
            with yt_dlp.YoutubeDL(ydl_opts) as ydl:
                info = ydl.extract_info(url.strip(), download=True)
                title = info.get("title", "media") if isinstance(info, dict) else "media"
                filename = ""
                if isinstance(info, dict):
                    try:
                        filename = ydl.prepare_filename(info)
                        if not os.path.exists(filename):
                            base, _ = os.path.splitext(filename)
                            for ext in [".mp4", ".mkv", ".webm", ".mp3", ".m4a", ".ogg"]:
                                if os.path.exists(base + ext):
                                    filename = base + ext
                                    break
                    except Exception:
                        pass
                if not filename or not os.path.exists(filename):
                    try:
                        files = [os.path.join(target_dir, f) for f in os.listdir(target_dir)]
                        files = [f for f in files if os.path.isfile(f) and not f.endswith(".part")]
                        if files:
                            filename = max(files, key=os.path.getmtime)
                    except Exception:
                        pass
                _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
                return f"OK: تم تحميل «{title}»|{title}|{filename}|{target_dir}"
        except Exception as exc:
            if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                _DOWNLOAD_PROGRESS.update({"percent": 0, "speed": "", "eta": "", "status": "cancelled"})
                return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
            last_error = str(exc)
            continue

    if _CANCEL_REQUESTED:
        return "ERROR: تم إلغاء التحميل بواسطة المستخدم."

    # All yt-dlp waterfall attempts failed, invoke Cobalt API fallback
    cobalt_res = download_via_cobalt_fallback(url, target_dir, quality_label)
    if cobalt_res.startswith("OK:"):
        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
        return cobalt_res

    _DOWNLOAD_PROGRESS.update({"percent": 0, "speed": "", "eta": "", "status": "error"})
    return f"ERROR: {classify_ytdlp_error(last_error)}"


# Alias for compatibility
download_video_android = download_media_android


# ─── Image download ────────────────────────────────────────────────────────────

def _is_direct_image_url(url: str) -> bool:
    """Return True if the URL points directly to a known image file extension."""
    path = urllib.parse.urlparse(url).path.lower().split("?")[0]
    return any(path.endswith(ext) for ext in (".jpg", ".jpeg", ".png", ".gif", ".webp", ".bmp", ".tiff", ".avif"))


def download_image_android(
    url: str,
    output_dir: str | None = None,
    image_format: str = "jpg",
    download_all: bool = True,
    cookies_file: str | None = None,
) -> str:
    """Download image(s) from a URL.

    - Direct image URLs (jpg/png/…): downloaded via requests.
    - Social media URLs (Instagram, Twitter, Pinterest, Reddit…): via yt-dlp.

    Args:
        url: URL of image or social-media post.
        output_dir: Directory to save into (defaults to DOWNLOADED_DIR/Images).
        image_format: Preferred save format — 'jpg', 'png', 'webp', 'original'.
        download_all: When True, download all images in a multi-image post.
        cookies_file: Path to a Netscape cookies.txt (optional).

    Returns:
        'OK: ...' on success, 'ERROR: ...' on failure.
    """
    if not is_valid_http_url(url):
        return "ERROR: يرجى إدخال رابط يبدأ بـ http:// أو https://"

    target_dir = output_dir or "/storage/emulated/0/Pictures/MFHOOM"
    os.makedirs(target_dir, exist_ok=True)

    # ── 1. Direct image URL ──────────────────────────────────────────────────
    if _is_direct_image_url(url):
        return _download_direct_image(url, target_dir, image_format, cookies_file)

    # ── 2. Social-media post via yt-dlp ─────────────────────────────────────
    if yt_dlp is None:
        return "ERROR: مكتبة yt-dlp غير متوفرة — تعذّر تحميل الصور من المنصات."

    # Build format selector: images only (no video codec)
    fmt = "bv*[vcodec=none]/b[vcodec=none]/best"

    ext_map = {"jpg": "jpg", "jpeg": "jpg", "png": "png", "webp": "webp"}
    preferred_ext = ext_map.get(image_format.lower(), None)

    ydl_opts: dict[str, object] = {
        "format": fmt,
        "outtmpl": os.path.join(target_dir, "%(uploader)s_%(id)s_%(autonumber)03d.%(ext)s"),
        "noplaylist": not download_all,
        "quiet": True,
        "no_warnings": True,
        "ignoreerrors": True,
        "writethumbnail": True,  # fallback: save thumbnail as image
        "force_ipv4": True,
        "geo_bypass": True,
        "nocheckcertificate": True,
    }

    if preferred_ext:
        ydl_opts["postprocessors"] = [
            {"key": "FFmpegVideoConvertor", "preferedformat": preferred_ext}
        ]

    cookie_path = cookies_file or get_active_cookies_file()
    has_valid_cookie = False
    if cookie_path and os.path.isfile(cookie_path):
        try:
            if os.path.getsize(cookie_path) > 50:
                has_valid_cookie = True
        except OSError:
            pass

    if has_valid_cookie:
        ydl_opts["cookiefile"] = cookie_path
        ydl_opts["extractor_args"] = {"youtube": {"player_client": ["web", "mweb"]}}
    else:
        ydl_opts["extractor_args"] = {"youtube": {"player_client": ["mweb", "ios", "web"]}}

    try:
        with yt_dlp.YoutubeDL(ydl_opts) as ydl:
            info = ydl.extract_info(url.strip(), download=True)
            if isinstance(info, dict):
                entries = info.get("entries") or [info]
                count = len([e for e in entries if isinstance(e, dict)])
                title = info.get("title") or info.get("uploader") or "صورة"
                filename = ""
                try:
                    files = [os.path.join(target_dir, f) for f in os.listdir(target_dir)]
                    files = [f for f in files if os.path.isfile(f) and not f.endswith(".part")]
                    if files:
                        filename = max(files, key=os.path.getmtime)
                except Exception:
                    pass
                return f"OK: تم تحميل {count} صورة من «{title}»|{title}|{filename}|{target_dir}"
            filename = ""
            try:
                files = [os.path.join(target_dir, f) for f in os.listdir(target_dir)]
                files = [f for f in files if os.path.isfile(f) and not f.endswith(".part")]
                if files:
                    filename = max(files, key=os.path.getmtime)
            except Exception:
                pass
            return f"OK: تم التحميل في {target_dir}|صورة|{filename}|{target_dir}"
    except Exception as exc:
        return f"ERROR: {classify_ytdlp_error(str(exc))}"


def _download_direct_image(
    url: str,
    target_dir: str,
    image_format: str,
    cookies_file: str | None,
) -> str:
    """Download a single image from a direct URL using requests."""
    try:
        import requests  # installed via Chaquopy pip

        headers = {
            "User-Agent": (
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
                "AppleWebKit/537.36 (KHTML, like Gecko) "
                "Chrome/120.0.0.0 Mobile Safari/537.36"
            ),
            "Accept": "image/avif,image/webp,image/apng,image/*,*/*;q=0.8",
        }

        # Load cookies from file if provided
        cookies: dict[str, str] = {}
        cf = cookies_file or get_active_cookies_file()
        if cf and os.path.isfile(cf):
            try:
                with open(cf, "r", encoding="utf-8", errors="ignore") as fh:
                    for line in fh:
                        line = line.strip()
                        if line.startswith("#") or not line:
                            continue
                        parts = line.split("\t")
                        if len(parts) >= 7:
                            cookies[parts[5]] = parts[6]
            except Exception:
                pass

        response = requests.get(url.strip(), headers=headers, cookies=cookies, timeout=30, stream=True)
        response.raise_for_status()

        # Determine filename
        content_type = response.headers.get("Content-Type", "image/jpeg").lower()
        ext_from_ct = {
            "image/jpeg": "jpg", "image/jpg": "jpg",
            "image/png": "png", "image/gif": "gif",
            "image/webp": "webp", "image/bmp": "bmp",
            "image/avif": "avif",
        }.get(content_type.split(";")[0].strip(), "jpg")

        final_ext = "jpg" if image_format in ("jpg", "jpeg") else (
            image_format if image_format != "original" else ext_from_ct
        )

        url_path = urllib.parse.urlparse(url).path
        base_name = os.path.splitext(os.path.basename(url_path))[0] or f"image_{int(time.time())}"
        dest = unique_dest_path(target_dir, f"{base_name}.{final_ext}")

        with open(dest, "wb") as fh:
            for chunk in response.iter_content(chunk_size=65536):
                if chunk:
                    fh.write(chunk)

        size_text = format_size(os.path.getsize(dest))
        return f"OK: تم حفظ الصورة ({size_text})|{base_name}|{dest}|{target_dir}"

    except Exception as exc:
        return f"ERROR: فشل تحميل الصورة المباشرة — {exc}"
