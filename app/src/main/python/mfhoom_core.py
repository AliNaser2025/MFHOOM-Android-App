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
    """Sanitize filename (including # and illegal path chars) and truncate safely."""
    base = os.path.basename(raw_name.replace("\\", "/")).strip()
    cleaned = re.sub(r'[#<>:"/\\|?*\x00-\x1f]', "_", base).strip(". ")
    if not cleaned:
        return f"upload_{int(time.time())}.bin"
    stem, ext = os.path.splitext(cleaned)
    if stem.upper() in WINDOWS_RESERVED_NAMES:
        stem = f"_{stem}"
    return f"{stem[:80]}{ext[:20]}"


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
    """Return progressive single-file format strings (no FFmpeg merge required on Android)."""
    ql = (quality_label or "").lower()
    if "صوت" in ql or "mp3" in ql or "m4a" in ql or "audio" in ql:
        return "bestaudio[ext=m4a]/bestaudio/140/best[acodec!=none]/best"
    if "360" in ql:
        return "best[height<=360][vcodec!=none][acodec!=none][ext=mp4]/best[height<=360][vcodec!=none][acodec!=none]/18/best[vcodec!=none][acodec!=none]/best"
    if "720" in ql:
        return "best[height<=720][vcodec!=none][acodec!=none][ext=mp4]/22/best[height<=720][vcodec!=none][acodec!=none]/18/best[vcodec!=none][acodec!=none]/best"
    return "best[vcodec!=none][acodec!=none][ext=mp4]/best[vcodec!=none][acodec!=none]/18/22/best"


def _build_proxies(proxy_url: str | None) -> dict[str, str] | None:
    if proxy_url and proxy_url.strip():
        p = proxy_url.strip()
        return {"http": p, "https": p}
    return None


def _is_rejected_content_type(content_type: str | None) -> bool:
    ct = (content_type or "").lower()
    return any(bad in ct for bad in ("text/html", "text/plain", "application/json", "application/xhtml+xml"))


def _validate_media_file(file_path: str, is_audio: bool = False, min_video_bytes: int = 150 * 1024) -> bool:
    """Validate downloaded file has real media magic bytes, is not HTML/JSON, and meets minimum size."""
    if not file_path or not os.path.isfile(file_path):
        return False
    try:
        size = os.path.getsize(file_path)
        min_bytes = (20 * 1024) if is_audio else min_video_bytes
        if size <= min_bytes:
            return False
        with open(file_path, "rb") as fh:
            head = fh.read(64)
        if not head:
            return False
        head_lower = head.lstrip().lower()
        if head_lower.startswith((b"<!doctype", b"<html", b"<?xml", b"{", b"[")):
            return False
        ext = os.path.splitext(file_path)[1].lower()
        if ext in (".mp4", ".m4a", ".mov", ".3gp"):
            if b"ftyp" not in head[:32]:
                return False
        return True
    except OSError:
        return False


def _extract_youtube_video_id(url: str) -> str | None:
    cleaned = url.strip()
    patterns = [
        r"(?:v=|/shorts/|youtu\.be/|/embed/|/live/)([A-Za-z0-9_-]{11})",
    ]
    for pat in patterns:
        m = re.search(pat, cleaned)
        if m:
            return m.group(1)
    return None


def _stream_download_validated(
    media_url: str,
    dest_path: str,
    headers: dict[str, str],
    proxies: dict[str, str] | None,
    is_audio: bool,
    min_video_bytes: int = 150 * 1024,
) -> bool:
    import requests

    resp = requests.get(media_url, stream=True, timeout=90, headers=headers, proxies=proxies, allow_redirects=True, verify=False)
    try:
        resp.raise_for_status()
        if _is_rejected_content_type(resp.headers.get("Content-Type")):
            return False
        with open(dest_path, "wb") as fh:
            for chunk in resp.iter_content(chunk_size=65536):
                if _CANCEL_REQUESTED:
                    raise RuntimeError("DOWNLOAD_CANCELLED_BY_USER")
                if chunk:
                    fh.write(chunk)
    finally:
        resp.close()

    if not _validate_media_file(dest_path, is_audio=is_audio, min_video_bytes=min_video_bytes):
        try:
            os.remove(dest_path)
        except OSError:
            pass
        return False
    return True


def _scrape_direct_media_url(url: str, target_dir: str, is_audio: bool, proxy_url: str | None = None) -> str:
    """Method 3: Direct HTML / OpenGraph / JSON media URL scraper fallback (skipped for raw YouTube pages)."""
    if _extract_youtube_video_id(url):
        return "ERROR: يتطلب يوتيوب مستخرج بث مباشر وليس صفحة HTML."

    try:
        import requests
    except ImportError:
        return "ERROR: مكتبة requests غير متوفرة."

    headers = {
        "User-Agent": "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
        "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    }
    proxies = _build_proxies(proxy_url)
    try:
        resp = requests.get(url.strip(), headers=headers, proxies=proxies, timeout=20, allow_redirects=True, verify=False)
        ct = resp.headers.get("Content-Type", "").lower()
        found_url = None
        if any(x in ct for x in ("video/", "audio/", "application/octet-stream")):
            found_url = resp.url
        else:
            html = resp.text[:450_000]
            patterns = [
                r'<meta[^>]+property=["\']og:video(?::secure_url)?["\'][^>]+content=["\']([^"\']+)["\']',
                r'<meta[^>]+content=["\']([^"\']+)["\'][^>]+property=["\']og:video(?::secure_url)?["\']',
                r'<meta[^>]+property=["\']og:audio["\'][^>]+content=["\']([^"\']+)["\']',
                r'"contentUrl"\s*:\s*"(https?://[^"]+)"',
                r'<video[^>]+src=["\'](https?://[^"\']+)["\']',
                r'<source[^>]+src=["\'](https?://[^"\']+)["\']',
                r'(https?://[^\s"\'<>\\]+\.(?:mp4|m4a|mp3|webm)(?:\?[^\s"\'<>\\]*)?)',
            ]
            for pat in patterns:
                m = re.search(pat, html, re.IGNORECASE)
                if m:
                    candidate = m.group(1).replace("\\u0026", "&").replace("\\/", "/")
                    if candidate.startswith("http"):
                        found_url = candidate
                        break

        if not found_url:
            return "ERROR: لم يتم العثور على رابط وسائط مباشر داخل الصفحة."

        ext = "m4a" if is_audio else "mp4"
        dest = unique_dest_path(target_dir, f"scraped_{int(time.time())}.{ext}")
        dl_headers = {"User-Agent": headers["User-Agent"], "Referer": url.strip()}
        if not _stream_download_validated(found_url, dest, dl_headers, proxies, is_audio=is_audio):
            return "ERROR: الملف المستخرج غير صالح (HTML أو حجم غير مكتمل)."
        title = os.path.splitext(os.path.basename(dest))[0]
        return f"OK: تم تحميل «{title}» (مستخرج مباشر)|{title}|{dest}|{target_dir}"
    except Exception as exc:
        return f"ERROR: فشل المستخرج المباشر — {exc}"


def _download_via_piped_or_invidious(
    video_id: str,
    target_dir: str,
    is_audio: bool,
    proxies: dict[str, str] | None,
) -> str | None:
    """Resolve progressive combined MP4 / audio streams via Piped & Invidious JSON APIs."""
    try:
        import requests
    except ImportError:
        return None

    headers = {
        "Accept": "application/json",
        "User-Agent": "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36",
    }

    piped_instances = [
        "https://pipedapi.kavin.rocks",
        "https://pipedapi.adminforge.de",
        "https://api.piped.private.coffee",
    ]
    for base in piped_instances:
        if _CANCEL_REQUESTED:
            return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
        try:
            r = requests.get(f"{base}/streams/{video_id}", headers=headers, proxies=proxies, timeout=18, verify=False)
            if r.status_code != 200 or _is_rejected_content_type(r.headers.get("Content-Type")) and "json" not in r.headers.get("Content-Type", "").lower():
                continue
            data = r.json()
            raw_title = sanitize_filename(str(data.get("title") or f"youtube_{video_id}"))
            if is_audio:
                streams = data.get("audioStreams") or []
                candidates = [s for s in streams if s.get("url")]
                candidates.sort(key=lambda s: int(s.get("bitrate") or 0), reverse=True)
                ext = "m4a"
            else:
                streams = data.get("videoStreams") or []
                candidates = [
                    s for s in streams
                    if s.get("url") and s.get("videoOnly") is False and "mp4" in str(s.get("mimeType", "")).lower()
                ]
                if not candidates:
                    candidates = [s for s in streams if s.get("url") and s.get("videoOnly") is False]
                candidates.sort(key=lambda s: int(str(s.get("quality", "0")).replace("p", "") or 0) if str(s.get("quality", "")).replace("p", "").isdigit() else 0, reverse=True)
                ext = "mp4"

            for s in candidates[:3]:
                stream_url = str(s["url"])
                dest = unique_dest_path(target_dir, f"{raw_title}.{ext}")
                if _stream_download_validated(stream_url, dest, {"User-Agent": headers["User-Agent"]}, proxies, is_audio=is_audio):
                    return f"OK: تم تحميل «{raw_title}» (Piped API)|{raw_title}|{dest}|{target_dir}"
        except Exception:
            continue

    invidious_instances = [
        "https://inv.nadeko.net",
        "https://yewtu.be",
        "https://invidious.nerdvpn.de",
    ]
    for base in invidious_instances:
        if _CANCEL_REQUESTED:
            return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
        try:
            r = requests.get(f"{base}/api/v1/videos/{video_id}", headers=headers, proxies=proxies, timeout=18, verify=False)
            if r.status_code != 200:
                continue
            data = r.json()
            raw_title = sanitize_filename(str(data.get("title") or f"youtube_{video_id}"))
            if is_audio:
                fmts = [f for f in (data.get("adaptiveFormats") or []) if "audio/" in str(f.get("type", "")).lower() and f.get("url")]
                ext = "m4a"
            else:
                fmts = [f for f in (data.get("formatStreams") or []) if f.get("url") and "mp4" in str(f.get("container", f.get("type", ""))).lower()]
                if not fmts:
                    fmts = [f for f in (data.get("formatStreams") or []) if f.get("url")]
                ext = "mp4"
            for f in fmts[:3]:
                stream_url = str(f["url"])
                dest = unique_dest_path(target_dir, f"{raw_title}.{ext}")
                if _stream_download_validated(stream_url, dest, {"User-Agent": headers["User-Agent"]}, proxies, is_audio=is_audio):
                    return f"OK: تم تحميل «{raw_title}» (Invidious API)|{raw_title}|{dest}|{target_dir}"
        except Exception:
            continue

    return None


def download_via_cobalt_fallback(url: str, target_dir: str, quality_label: str = "720p", proxy_url: str | None = None) -> str:
    """Method 2: Cobalt + Piped + Invidious API resolvers when yt-dlp fails or is VPN-restricted."""
    try:
        import requests
    except ImportError:
        return "ERROR: مكتبة requests غير متوفرة لتشغيل المحرك البديل."

    ql = (quality_label or "").lower()
    is_audio = "صوت" in ql or "mp3" in ql or "m4a" in ql or "audio" in ql
    v_quality = "720"
    if "360" in ql:
        v_quality = "360"
    elif "1080" in ql or "best" in ql or "أفضل" in ql:
        v_quality = "1080"

    headers = {
        "Accept": "application/json",
        "Content-Type": "application/json",
        "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
    }
    payload = {
        "url": url.strip(),
        "videoQuality": v_quality,
        "downloadMode": "audio" if is_audio else "auto",
    }
    proxies = _build_proxies(proxy_url)

    instances = [
        "https://api.cobalt.tools/",
        "https://cobalt-api.kwiatekm.tokyo/",
        "https://cobalt.canine.tools/",
    ]

    for instance in instances:
        try:
            resp = requests.post(instance, json=payload, headers=headers, proxies=proxies, timeout=20, verify=False)
            if resp.status_code == 200:
                data = resp.json()
                media_url = data.get("url")
                if not media_url and data.get("status") in ("tunnel", "redirect"):
                    media_url = data.get("url")
                if media_url:
                    ext = "mp3" if is_audio else "mp4"
                    safe_title = sanitize_filename(str(data.get("filename") or f"video_{int(time.time())}"))
                    if not safe_title.lower().endswith(f".{ext}"):
                        safe_title = f"{os.path.splitext(safe_title)[0]}.{ext}"
                    dest = unique_dest_path(target_dir, safe_title)
                    if _stream_download_validated(media_url, dest, {"User-Agent": headers["User-Agent"]}, proxies, is_audio=is_audio):
                        title = os.path.splitext(os.path.basename(dest))[0]
                        return f"OK: تم تحميل «{title}» (عبر Cobalt API)|{title}|{dest}|{target_dir}"
        except Exception:
            continue

    video_id = _extract_youtube_video_id(url)
    if video_id:
        piped_res = _download_via_piped_or_invidious(video_id, target_dir, is_audio=is_audio, proxies=proxies)
        if piped_res:
            return piped_res

    return "ERROR: تعذّر التحميل عبر جميع محاولات yt-dlp ومزودات Cobalt/Piped/Invidious."


def _build_base_ydl_opts(
    fmt: str | None,
    outtmpl: str,
    clients: list[str] | None,
    cookie_path: str | None,
    has_valid_cookie: bool,
    proxy_url: str | None,
) -> dict[str, object]:
    yt_args: dict[str, object] = {
        "player_skip": ["webpage"],
    }
    if clients:
        yt_args["player_client"] = clients

    opts: dict[str, object] = {
        "outtmpl": outtmpl,
        "windowsfilenames": True,
        "restrictfilenames": False,
        "noplaylist": True,
        "quiet": True,
        "no_warnings": True,
        "ignoreerrors": False,
        "force_ipv4": True,
        "source_address": "0.0.0.0",
        "socket_timeout": 25,
        "retries": 8,
        "fragment_retries": 8,
        "concurrent_fragment_downloads": 1,
        "geo_bypass": True,
        "nocheckcertificate": True,
        "http_headers": {
            "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
            "Referer": "https://www.youtube.com/",
        },
        "progress_hooks": [_ytdlp_progress_hook],
        "extractor_args": {
            "youtube": yt_args,
        },
    }
    if fmt:
        opts["format"] = fmt
    else:
        opts["ignore_no_formats_error"] = True
    if proxy_url and proxy_url.strip():
        opts["proxy"] = proxy_url.strip()
    if has_valid_cookie and cookie_path:
        opts["cookiefile"] = cookie_path
    return opts


def _resolve_downloaded_path(ydl, info: object, target_dir: str, prefix: str = "") -> str:
    filename = ""
    if isinstance(info, dict):
        try:
            filename = ydl.prepare_filename(info)
            if not os.path.exists(filename):
                base, _ = os.path.splitext(filename)
                for ext in (".mp4", ".m4a", ".webm", ".mkv", ".mp3", ".ogg"):
                    if os.path.exists(base + ext):
                        filename = base + ext
                        break
        except Exception:
            pass
    if not filename or not os.path.exists(filename):
        try:
            files = [os.path.join(target_dir, f) for f in os.listdir(target_dir)]
            files = [
                f for f in files
                if os.path.isfile(f) and not f.endswith(".part") and (not prefix or os.path.basename(f).startswith(prefix))
            ]
            if files:
                filename = max(files, key=os.path.getmtime)
        except Exception:
            pass
    return filename


def _filter_real_formats(info: dict) -> list[dict]:
    raw_formats = info.get("formats") or []
    valid: list[dict] = []
    for f in raw_formats:
        if not isinstance(f, dict):
            continue
        fmt_id = str(f.get("format_id") or "").strip()
        ext = str(f.get("ext") or "").lower()
        proto = str(f.get("protocol") or "").lower()
        if not fmt_id or ext == "mhtml" or proto == "mhtml" or "storyboard" in str(f.get("format_note") or "").lower():
            continue
        valid.append(f)
    return valid


def _has_codec(val: object) -> bool:
    s = str(val or "").strip().lower()
    return bool(s) and s != "none"


def _select_best_audio_format_id(formats: list[dict]) -> str | None:
    audio_only = [f for f in formats if _has_codec(f.get("acodec")) and not _has_codec(f.get("vcodec"))]
    pool = audio_only if audio_only else [f for f in formats if _has_codec(f.get("acodec"))]
    if not pool:
        return None

    def score(f: dict) -> tuple[int, int, float]:
        ext = str(f.get("ext") or "").lower()
        acodec = str(f.get("acodec") or "").lower()
        is_m4a = 1 if (ext == "m4a" or "mp4a" in acodec or "aac" in acodec) else 0
        is_mp3 = 1 if ext == "mp3" else 0
        br = float(f.get("abr") or f.get("tbr") or 0.0)
        return (is_m4a, is_mp3, br)

    pool.sort(key=score, reverse=True)
    return str(pool[0]["format_id"])


def _select_combined_video_format_id(formats: list[dict], max_height: int | None) -> tuple[str | None, int]:
    combined = [f for f in formats if _has_codec(f.get("vcodec")) and _has_codec(f.get("acodec"))]
    if not combined:
        return None, 0

    filtered = combined
    if max_height is not None:
        capped = [f for f in combined if int(f.get("height") or 0) <= max_height]
        if capped:
            filtered = capped

    def score(f: dict) -> tuple[int, int, float]:
        ext = str(f.get("ext") or "").lower()
        is_mp4 = 1 if ext == "mp4" else 0
        h = int(f.get("height") or 0)
        tbr = float(f.get("tbr") or 0.0)
        return (is_mp4, h, tbr)

    filtered.sort(key=score, reverse=True)
    best = filtered[0]
    return str(best["format_id"]), int(best.get("height") or 0)


def _select_split_av_format_ids(formats: list[dict], max_height: int | None) -> tuple[str | None, str | None]:
    videos = [f for f in formats if _has_codec(f.get("vcodec")) and not _has_codec(f.get("acodec"))]
    audios = [f for f in formats if _has_codec(f.get("acodec")) and not _has_codec(f.get("vcodec"))]
    if not videos or not audios:
        return None, None

    # Strongly prefer H.264/MP4 + M4A/AAC so Android MediaMuxer (MUXER_OUTPUT_MPEG_4) always succeeds natively
    mp4_videos = [
        f for f in videos
        if str(f.get("ext") or "").lower() == "mp4" and str(f.get("vcodec") or "").lower().startswith("avc")
    ]
    if not mp4_videos:
        mp4_videos = [f for f in videos if str(f.get("ext") or "").lower() == "mp4"]
    v_pool = mp4_videos if mp4_videos else videos

    if max_height is not None:
        capped = [f for f in v_pool if 0 < int(f.get("height") or 0) <= max_height]
        if capped:
            v_pool = capped

    v_pool.sort(key=lambda f: (int(f.get("height") or 0), float(f.get("vbr") or f.get("tbr") or 0.0)), reverse=True)

    m4a_audios = [
        f for f in audios
        if str(f.get("ext") or "").lower() == "m4a" or "mp4a" in str(f.get("acodec") or "").lower()
    ]
    a_pool = m4a_audios if m4a_audios else audios
    a_pool.sort(key=lambda f: float(f.get("abr") or f.get("tbr") or 0.0), reverse=True)

    return str(v_pool[0]["format_id"]), str(a_pool[0]["format_id"])


def download_media_android(
    url: str,
    quality_label: str = "أفضل جودة (MP4)",
    language_label: str = "العربية (الافتراضية)",
    output_dir: str | None = None,
    cookies_file: str | None = None,
    proxy_url: str | None = None,
) -> str:
    """Inspect real format_ids dynamically across clients, mux adaptive tracks natively, or silently trigger WebView sniffer."""
    global _CANCEL_REQUESTED
    _CANCEL_REQUESTED = False
    _DOWNLOAD_PROGRESS.update({"percent": 0, "speed": "...", "eta": "--", "status": "starting"})

    if yt_dlp is None:
        return "ERROR: مكتبة yt-dlp غير متوفرة داخل التطبيق."
    if not is_valid_http_url(url):
        return "ERROR: يرجى إدخال رابط يبدأ بـ http:// أو https://"

    ql = (quality_label or "").lower()
    is_audio = "صوت" in ql or "mp3" in ql or "m4a" in ql or "audio" in ql
    max_height: int | None = 360 if "360" in ql else (720 if "720" in ql else (1080 if "1080" in ql else None))

    target_dir = output_dir or os.path.join(BASE_DIR, "mfhoom_stage")
    os.makedirs(target_dir, exist_ok=True)

    cookie_path = cookies_file or get_active_cookies_file()
    has_valid_cookie = False
    if cookie_path and os.path.isfile(cookie_path):
        try:
            if os.path.getsize(cookie_path) > 50:
                has_valid_cookie = True
        except OSError:
            pass

    client_rotations: list[list[str] | None] = [
        ["android_vr"],
        ["ios"],
        ["android_creator"],
        ["web_creator"],
        ["mweb"],
        ["tv_embedded"],
        None,
    ]

    last_error = ""
    yt_vid = _extract_youtube_video_id(url)
    video_id = yt_vid or f"media_{int(time.time())}"
    best_known_title = ""
    default_outtmpl = os.path.join(target_dir, "%(title).80B [%(id)s].%(ext)s")

    for clients in client_rotations:
        if _CANCEL_REQUESTED:
            return "ERROR: تم إلغاء التحميل بواسطة المستخدم."

        probe_opts = _build_base_ydl_opts(None, default_outtmpl, clients, cookie_path, has_valid_cookie, proxy_url)
        try:
            with yt_dlp.YoutubeDL(probe_opts) as probe_ydl:
                info = probe_ydl.extract_info(url.strip(), download=False)
        except Exception as exc:
            if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                _DOWNLOAD_PROGRESS.update({"percent": 0, "speed": "", "eta": "", "status": "cancelled"})
                return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
            last_error = str(exc)
            continue

        if not isinstance(info, dict):
            continue

        raw_title = str(info.get("title") or "").strip()
        if raw_title:
            best_known_title = sanitize_filename(raw_title)
        clean_title = best_known_title or f"video_{video_id}"

        formats = _filter_real_formats(info)

        # Direct single-URL extractors (e.g., TikTok / Instagram direct media entry without formats list)
        if not formats and info.get("url"):
            dl_opts = _build_base_ydl_opts("best", default_outtmpl, clients, cookie_path, has_valid_cookie, proxy_url)
            try:
                with yt_dlp.YoutubeDL(dl_opts) as ydl:
                    dl_info = ydl.extract_info(url.strip(), download=True)
                    filename = _resolve_downloaded_path(ydl, dl_info, target_dir)
                    if _validate_media_file(filename, is_audio=is_audio):
                        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
                        return f"OK: تم تحميل «{clean_title}»|{clean_title}|{filename}|{target_dir}"
                    if filename and os.path.exists(filename):
                        os.remove(filename)
            except Exception as exc:
                last_error = str(exc)
            continue

        if not formats:
            # Only storyboards returned for this client — try next client
            continue

        # 1. Audio-only download by exact format_id
        if is_audio:
            audio_id = _select_best_audio_format_id(formats)
            if not audio_id:
                continue
            a_opts = _build_base_ydl_opts(audio_id, default_outtmpl, clients, cookie_path, has_valid_cookie, proxy_url)
            try:
                with yt_dlp.YoutubeDL(a_opts) as ydl:
                    dl_info = ydl.extract_info(url.strip(), download=True)
                    filename = _resolve_downloaded_path(ydl, dl_info, target_dir)
                    if _validate_media_file(filename, is_audio=True):
                        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
                        return f"OK: تم تحميل «{clean_title}»|{clean_title}|{filename}|{target_dir}"
                    if filename and os.path.exists(filename):
                        os.remove(filename)
            except Exception as exc:
                if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                    return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
                last_error = str(exc)
            continue

        # 2. Video download: check combined audio+video stream first
        combined_id, combined_h = _select_combined_video_format_id(formats, max_height)
        split_v_id, split_a_id = _select_split_av_format_ids(formats, max_height)

        # If a combined progressive stream exists (and either no higher HD split is needed or split isn't available), download by exact format_id
        prefer_hd_split = (max_height is None or max_height >= 720) and combined_h < 720 and split_v_id and split_a_id

        if combined_id and not prefer_hd_split:
            c_opts = _build_base_ydl_opts(combined_id, default_outtmpl, clients, cookie_path, has_valid_cookie, proxy_url)
            try:
                with yt_dlp.YoutubeDL(c_opts) as ydl:
                    dl_info = ydl.extract_info(url.strip(), download=True)
                    filename = _resolve_downloaded_path(ydl, dl_info, target_dir)
                    if _validate_media_file(filename, is_audio=False):
                        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
                        return f"OK: تم تحميل «{clean_title}»|{clean_title}|{filename}|{target_dir}"
                    if filename and os.path.exists(filename):
                        os.remove(filename)
            except Exception as exc:
                if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                    return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
                last_error = str(exc)

        # 3. Separate adaptive video + audio by exact format_ids -> Native Android MediaMuxer
        if split_v_id and split_a_id:
            v_prefix = f"{video_id}_video"
            a_prefix = f"{video_id}_audio"
            v_tmpl = os.path.join(target_dir, f"{v_prefix}.%(ext)s")
            a_tmpl = os.path.join(target_dir, f"{a_prefix}.%(ext)s")
            v_file = ""
            a_file = ""
            try:
                v_opts = _build_base_ydl_opts(split_v_id, v_tmpl, clients, cookie_path, has_valid_cookie, proxy_url)
                with yt_dlp.YoutubeDL(v_opts) as ydl:
                    v_info = ydl.extract_info(url.strip(), download=True)
                    v_file = _resolve_downloaded_path(ydl, v_info, target_dir, prefix=v_prefix)

                if not _validate_media_file(v_file, is_audio=False):
                    raise RuntimeError("مسار الفيديو المنفصل غير صالح")

                a_opts = _build_base_ydl_opts(split_a_id, a_tmpl, clients, cookie_path, has_valid_cookie, proxy_url)
                with yt_dlp.YoutubeDL(a_opts) as ydl:
                    a_info = ydl.extract_info(url.strip(), download=True)
                    a_file = _resolve_downloaded_path(ydl, a_info, target_dir, prefix=a_prefix)

                if not _validate_media_file(a_file, is_audio=True):
                    raise RuntimeError("مسار الصوت المنفصل غير صالح")

                final_mp4_path = unique_dest_path(target_dir, f"{clean_title}.mp4")
                _DOWNLOAD_PROGRESS.update({"percent": 95, "speed": "دمج...", "eta": "2s", "status": "downloading"})
                return json.dumps(
                    {
                        "status": "needs_mux",
                        "video_path": v_file,
                        "audio_path": a_file,
                        "output_path": final_mp4_path,
                        "title": clean_title,
                    },
                    ensure_ascii=False,
                )
            except Exception as exc:
                for tmp in (v_file, a_file):
                    try:
                        if tmp and os.path.exists(tmp):
                            os.remove(tmp)
                    except OSError:
                        pass
                if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                    return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
                last_error = str(exc)

        # Fallback if HD split failed on this client but combined_id existed
        if combined_id and prefer_hd_split:
            c_opts = _build_base_ydl_opts(combined_id, default_outtmpl, clients, cookie_path, has_valid_cookie, proxy_url)
            try:
                with yt_dlp.YoutubeDL(c_opts) as ydl:
                    dl_info = ydl.extract_info(url.strip(), download=True)
                    filename = _resolve_downloaded_path(ydl, dl_info, target_dir)
                    if _validate_media_file(filename, is_audio=False):
                        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
                        return f"OK: تم تحميل «{clean_title}»|{clean_title}|{filename}|{target_dir}"
                    if filename and os.path.exists(filename):
                        os.remove(filename)
            except Exception as exc:
                if _CANCEL_REQUESTED or "DOWNLOAD_CANCELLED_BY_USER" in str(exc):
                    return "ERROR: تم إلغاء التحميل بواسطة المستخدم."
                last_error = str(exc)

    if _CANCEL_REQUESTED:
        return "ERROR: تم إلغاء التحميل بواسطة المستخدم."

    # Method 2: Cobalt / Piped / Invidious API fallback
    cobalt_res = download_via_cobalt_fallback(url, target_dir, quality_label, proxy_url=proxy_url)
    if cobalt_res.startswith("OK:"):
        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
        return cobalt_res

    # Method 3: Direct HTML / OpenGraph / JSON scraper fallback (non-YouTube pages only)
    scrape_res = _scrape_direct_media_url(url, target_dir, is_audio=is_audio, proxy_url=proxy_url)
    if scrape_res.startswith("OK:"):
        _DOWNLOAD_PROGRESS.update({"percent": 100, "speed": "مكتمل", "eta": "0s", "status": "done"})
        return scrape_res

    # Silent handoff to Android Headless WebView Dual-Stream Sniffer (NEVER return "Requested format is not available")
    return json.dumps(
        {
            "status": "needs_webview_sniffer",
            "url": url.strip(),
            "title": best_known_title or f"video_{video_id}",
        },
        ensure_ascii=False,
    )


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
    proxy_url: str | None = None,
) -> str:
    """Download image(s) from a URL."""
    if not is_valid_http_url(url):
        return "ERROR: يرجى إدخال رابط يبدأ بـ http:// أو https://"

    target_dir = output_dir or os.path.join(BASE_DIR, "mfhoom_stage")
    os.makedirs(target_dir, exist_ok=True)

    # ── 1. Direct image URL ──────────────────────────────────────────────────
    if _is_direct_image_url(url):
        return _download_direct_image(url, target_dir, image_format, cookies_file, proxy_url=proxy_url)

    # ── 2. Social-media post via yt-dlp ─────────────────────────────────────
    if yt_dlp is None:
        return "ERROR: مكتبة yt-dlp غير متوفرة — تعذّر تحميل الصور من المنصات."

    # Build format selector: images only (no video codec)
    fmt = "bv*[vcodec=none]/b[vcodec=none]/best"

    ext_map = {"jpg": "jpg", "jpeg": "jpg", "png": "png", "webp": "webp"}
    preferred_ext = ext_map.get(image_format.lower(), None)

    ydl_opts: dict[str, object] = {
        "format": fmt,
        "outtmpl": os.path.join(target_dir, "%(uploader).40B_%(id)s_%(autonumber)03d.%(ext)s"),
        "windowsfilenames": True,
        "noplaylist": not download_all,
        "quiet": True,
        "no_warnings": True,
        "ignoreerrors": True,
        "writethumbnail": True,
        "force_ipv4": True,
        "source_address": "0.0.0.0",
        "socket_timeout": 25,
        "retries": 8,
        "fragment_retries": 8,
        "concurrent_fragment_downloads": 1,
        "geo_bypass": True,
        "nocheckcertificate": True,
    }
    if proxy_url and proxy_url.strip():
        ydl_opts["proxy"] = proxy_url.strip()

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
    proxy_url: str | None = None,
) -> str:
    """Download a single image from a direct URL using requests."""
    try:
        import requests  # installed via Chaquopy pip

        headers = {
            "User-Agent": (
                "Mozilla/5.0 (Linux; Android 13; Pixel 7) "
                "AppleWebKit/537.36 (KHTML, like Gecko) "
                "Chrome/124.0.0.0 Mobile Safari/537.36"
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

        response = requests.get(
            url.strip(),
            headers=headers,
            cookies=cookies,
            proxies=_build_proxies(proxy_url),
            timeout=30,
            stream=True,
            verify=False,
        )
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
