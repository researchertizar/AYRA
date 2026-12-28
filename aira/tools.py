from __future__ import annotations

import difflib
import json
import os
import re
import shlex
import shutil
import subprocess
import sys
import webbrowser
from dataclasses import dataclass
from pathlib import Path
from typing import Any
from urllib.parse import quote_plus, urlsplit


@dataclass
class AppEntry:
    name: str
    target: str


def _shortcuts() -> list[Path]:
    roots: list[Path] = []
    if os.environ.get("APPDATA"):
        roots.append(Path(os.environ["APPDATA"]) / "Microsoft/Windows/Start Menu/Programs")
    if os.environ.get("PROGRAMDATA"):
        roots.append(Path(os.environ["PROGRAMDATA"]) / "Microsoft/Windows/Start Menu/Programs")
    roots.append(Path(os.environ.get("USERPROFILE", str(Path.home()))) / "Desktop")
    roots.append(Path(os.environ.get("PUBLIC", "C:/Users/Public")) / "Desktop")
    found: list[Path] = []
    for root in roots:
        if root.is_dir():
            try:
                for path in root.rglob("*.lnk"):
                    found.append(path)
                    if len(found) >= 2000:
                        return found
            except OSError:
                pass
    return found


def _registry_target(command: str) -> str | None:
    """Return an existing non-uninstaller .exe path from a registry command, without arguments."""
    raw = command.strip()
    if not raw:
        return None
    if raw.startswith('"'):
        end = raw.find('"', 1)
        candidate = raw[1:end] if end > 1 else ""
    else:
        # App Paths normally contains only the path. DisplayIcon may append ,icon-index.
        candidate = raw.split(",", 1)[0].strip()
        if ".exe" in candidate.casefold():
            candidate = candidate[:candidate.casefold().rfind(".exe") + 4]
        else:
            try:
                candidate = shlex.split(raw, posix=False)[0].strip('"')
            except (ValueError, IndexError):
                return None
    path = Path(os.path.expandvars(candidate)).expanduser()
    if path.suffix.casefold() != ".exe":
        return None
    lower_name = path.name.casefold()
    if lower_name.startswith(("unins", "uninstall")) or lower_name in {"msiexec.exe", "setup.exe"}:
        return None
    return str(path.resolve()) if path.is_file() else None


def _registry_apps() -> list[AppEntry]:
    if sys.platform != "win32":
        return []
    try:
        import winreg
    except ImportError:
        return []
    entries: list[AppEntry] = []
    hives = (winreg.HKEY_CURRENT_USER, winreg.HKEY_LOCAL_MACHINE)
    app_paths = r"Software\Microsoft\Windows\CurrentVersion\App Paths"
    uninstall = r"Software\Microsoft\Windows\CurrentVersion\Uninstall"
    for hive in hives:
        for view in (getattr(winreg, "KEY_WOW64_64KEY", 0), getattr(winreg, "KEY_WOW64_32KEY", 0)):
            access = winreg.KEY_READ | view
            try:
                with winreg.OpenKey(hive, app_paths, 0, access) as root:
                    for index in range(winreg.QueryInfoKey(root)[0]):
                        try:
                            subname = winreg.EnumKey(root, index)
                            with winreg.OpenKey(root, subname) as key:
                                command = winreg.QueryValueEx(key, None)[0]
                            target = _registry_target(str(command))
                            if target:
                                entries.append(AppEntry(Path(subname).stem, target))
                        except OSError:
                            continue
            except OSError:
                pass
            try:
                with winreg.OpenKey(hive, uninstall, 0, access) as root:
                    for index in range(winreg.QueryInfoKey(root)[0]):
                        try:
                            subname = winreg.EnumKey(root, index)
                            with winreg.OpenKey(root, subname) as key:
                                name = winreg.QueryValueEx(key, "DisplayName")[0]
                                try:
                                    icon = winreg.QueryValueEx(key, "DisplayIcon")[0]
                                except OSError:
                                    continue
                            target = _registry_target(str(icon))
                            if target:
                                entries.append(AppEntry(str(name).strip(), target))
                        except OSError:
                            continue
            except OSError:
                pass
    return entries


def _packaged_apps() -> list[AppEntry]:
    """Use Windows' own Start Apps catalogue; never scan the full package store."""
    if sys.platform != "win32":
        return []
    command = ["powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
               "Get-StartApps | Select-Object Name,AppID | ConvertTo-Json -Compress"]
    try:
        result = subprocess.run(command, capture_output=True, text=True, timeout=12, check=False,
                                 creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0), shell=False)
        if result.returncode != 0 or not result.stdout.strip():
            return []
        value = json.loads(result.stdout)
        records = value if isinstance(value, list) else [value]
        return [AppEntry(str(item["Name"]).strip(), "shell:AppsFolder\\" + str(item["AppID"]).strip())
                for item in records if isinstance(item, dict) and item.get("Name") and item.get("AppID")]
    except (OSError, subprocess.TimeoutExpired, ValueError, KeyError, TypeError):
        return []


def discover_apps() -> list[AppEntry]:
    entries: dict[str, AppEntry] = {}
    for path in _shortcuts():
        entries[str(path).casefold()] = AppEntry(path.stem, str(path))
    for name in ("notepad", "calc", "mspaint", "explorer", "write"):
        target = shutil.which(name)
        if target:
            entries[target.casefold()] = AppEntry(name, target)
    for entry in _registry_apps():
        entries.setdefault(entry.target.casefold(), entry)
    for entry in _packaged_apps():
        entries.setdefault(entry.target.casefold(), entry)
    return sorted(entries.values(), key=lambda a: a.name.casefold())


_ALLOWED_CUSTOM_APP_SUFFIXES = {".exe", ".lnk", ".appref-ms", ".msc", ".cpl"}


def register_app(name: str, target: str) -> AppEntry:
    path = Path(target).expanduser().resolve(strict=True)
    if not path.is_file():
        raise ValueError("Choose an application executable or shortcut file.")
    if os.name == "nt" and path.suffix.casefold() not in _ALLOWED_CUSTOM_APP_SUFFIXES:
        raise ValueError("Custom applications on Windows must be .exe or .lnk files.")
    return AppEntry(name.strip(), str(path))


def launch_app(entry: AppEntry) -> str:
    target = Path(entry.target)
    if entry.target.startswith("shell:AppsFolder\\") and "\n" not in entry.target and "\r" not in entry.target:
        if os.name != "nt":
            raise OSError("Packaged Windows applications can be launched only on Windows.")
        os.startfile(entry.target)  # type: ignore[attr-defined]
        return f"Windows accepted a launch request for {entry.name}."
    if not target.exists() and not shutil.which(entry.target):
        raise FileNotFoundError("That application entry no longer exists. Refresh the catalogue.")
    if os.name == "nt":
        os.startfile(entry.target)  # type: ignore[attr-defined]
    else:
        subprocess.Popen([entry.target], start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return f"Launch request sent for {entry.name}."


def validate_root(path: str) -> Path:
    root = Path(path).expanduser().resolve(strict=True)
    if not root.is_dir():
        raise ValueError("Approved locations must be folders.")
    return root


def _normalize_win_path(path: Path) -> Path:
    raw = str(path)
    if raw.startswith("\\\\?\\"):
        return Path(raw[4:])
    return path


def _has_ntfs_ads(path: Path) -> bool:
    raw = str(_normalize_win_path(path))
    # Allow a single drive-letter colon like C:\...; reject any other colon (NTFS ADS)
    if len(raw) >= 2 and raw[1] == ":":
        return ":" in raw[2:]
    return ":" in raw


def within_roots(candidate: Path, roots: list[str]) -> bool:
    if _has_ntfs_ads(candidate):
        return False
    try:
        resolved = _normalize_win_path(candidate.resolve())
    except OSError:
        return False
    if _has_ntfs_ads(resolved):
        return False
    for raw in roots:
        try:
            root_resolved = _normalize_win_path(Path(raw).resolve(strict=True))
            resolved.relative_to(root_resolved)
            return True
        except (ValueError, OSError):
            continue
    return False


def search_files(roots: list[str], query: str, limit: int = 100) -> list[Path]:
    results: list[Path] = []
    # Match every query word independently so phrases also find hyphenated names such as
    # "implementation checklist" -> "implementation-checklist.md".
    needles = [part for part in query.casefold().split() if part]
    if not needles:
        return results
    resolved_roots: list[Path] = []
    for raw in roots:
        try:
            resolved_roots.append(validate_root(raw))
        except (OSError, ValueError):
            continue
    for root in resolved_roots:
        for directory, dirs, files in os.walk(root):
            dirs[:] = [d for d in dirs if not d.startswith(".")]
            for filename in files:
                if all(needle in filename.casefold() for needle in needles):
                    p = Path(directory) / filename
                    try:
                        p_res = _normalize_win_path(p.resolve(strict=True))
                        if not _has_ntfs_ads(p_res) and any(p_res.is_relative_to(_normalize_win_path(r)) for r in resolved_roots):
                            results.append(p)
                            if len(results) >= limit:
                                return results
                    except OSError:
                        continue
    return results


_MAX_EXTRACT_CHARS = 200_000
_MAX_DOCX_BYTES = 25 * 1024 * 1024


def extract_document(path: Path) -> str:
    if _has_ntfs_ads(path):
        raise PermissionError("NTFS alternate data streams are not allowed.")
    suffix = path.suffix.casefold()
    if suffix in {".txt", ".md", ".csv", ".log"}:
        with path.open("r", encoding="utf-8", errors="replace") as handle:
            return handle.read(_MAX_EXTRACT_CHARS)
    if suffix == ".pdf":
        try:
            import fitz
        except ImportError as exc:
            raise RuntimeError("PDF support requires PyMuPDF (pip install PyMuPDF).") from exc
        parts: list[str] = []
        total_chars = 0
        with fitz.open(path) as doc:
            for i, page in enumerate(doc):
                chunk = f"[Page {i + 1}]\n{page.get_text()}"
                parts.append(chunk)
                total_chars += len(chunk) + 2
                if total_chars >= _MAX_EXTRACT_CHARS:
                    break
        return "\n\n".join(parts)[:_MAX_EXTRACT_CHARS]
    if suffix == ".docx":
        try:
            import zipfile

            from docx import Document
        except ImportError as exc:
            raise RuntimeError("DOCX support requires python-docx (pip install python-docx).") from exc
        if path.stat().st_size > _MAX_DOCX_BYTES:
            raise ValueError("DOCX file exceeds the 25 MB safety limit.")
        with zipfile.ZipFile(path, "r") as zf:
            if sum(info.file_size for info in zf.infolist()) > _MAX_DOCX_BYTES * 2:
                raise ValueError("DOCX uncompressed content exceeds the safety limit.")
        doc = Document(path)
        parts = []
        total_chars = 0
        for paragraph in doc.paragraphs:
            if paragraph.text:
                parts.append(paragraph.text)
                total_chars += len(paragraph.text) + 1
                if total_chars >= _MAX_EXTRACT_CHARS:
                    return "\n".join(parts)[:_MAX_EXTRACT_CHARS]
        for table_number, table in enumerate(doc.tables, start=1):
            parts.append(f"[Table {table_number}]")
            total_chars += 16
            for row in table.rows:
                line = " | ".join(cell.text.replace("\n", " / ").strip() for cell in row.cells)
                parts.append(line)
                total_chars += len(line) + 1
                if total_chars >= _MAX_EXTRACT_CHARS:
                    return "\n".join(parts)[:_MAX_EXTRACT_CHARS]
        return "\n".join(parts)[:_MAX_EXTRACT_CHARS]
    raise ValueError("Supported formats: TXT, Markdown, CSV, LOG, PDF and DOCX.")


_STANDARD_USER_FOLDERS: dict[str, str] = {
    "desktop": "Desktop",
    "downloads": "Downloads",
    "download": "Downloads",
    "documents": "Documents",
    "document": "Documents",
    "docs": "Documents",
    "pictures": "Pictures",
    "photos": "Pictures",
    "music": "Music",
    "videos": "Videos",
}

WELL_KNOWN_SITES: dict[str, str] = {
    "youtube": "https://www.youtube.com",
    "yt": "https://www.youtube.com",
    "google": "https://www.google.com",
    "gmail": "https://mail.google.com",
    "google drive": "https://drive.google.com",
    "drive": "https://drive.google.com",
    "google docs": "https://docs.google.com",
    "google calendar": "https://calendar.google.com",
    "github": "https://github.com",
    "chatgpt": "https://chatgpt.com",
    "claude": "https://claude.ai",
    "gemini": "https://gemini.google.com",
    "openrouter": "https://openrouter.ai",
    "whatsapp": "https://web.whatsapp.com",
    "reddit": "https://www.reddit.com",
    "linkedin": "https://www.linkedin.com",
    "twitter": "https://x.com",
    "x": "https://x.com",
    "wikipedia": "https://www.wikipedia.org",
    "stackoverflow": "https://stackoverflow.com",
    "stack overflow": "https://stackoverflow.com",
    "notion": "https://www.notion.so",
    "netflix": "https://www.netflix.com",
    "spotify": "https://open.spotify.com",
    "amazon": "https://www.amazon.com",
}


def _clean_folder_query(query: str) -> str:
    text = query.strip().strip('"\'').strip(" .?!")
    text = re.sub(r"^(?:the|my)\s+", "", text, flags=re.IGNORECASE)
    text = re.sub(r"^(?:folder|directory)\s+(?:named|called)?\s*", "", text, flags=re.IGNORECASE)
    text = re.sub(r"\s+(?:folder|directory)$", "", text, flags=re.IGNORECASE)
    return text.strip()


def resolve_folder(query: str, approved_roots: list[str]) -> Path | None:
    """Resolve an approved folder, approved subfolder, or standard user folder safely."""
    raw = query.strip().strip('"\'')
    if not raw:
        return None
    # 1. Explicit path inside approved roots
    if ("\\" in raw or "/" in raw or (len(raw) >= 2 and raw[1] == ":")) and approved_roots:
        candidate = Path(raw).expanduser()
        if not _has_ntfs_ads(candidate):
            try:
                resolved = _normalize_win_path(candidate.resolve(strict=True))
                if resolved.is_dir() and within_roots(resolved, approved_roots):
                    return resolved
            except OSError:
                pass
    cleaned = _clean_folder_query(raw)
    needle = cleaned.casefold()
    if not needle:
        return None

    # 2. Match approved root folder names directly (exact, substring, or close match)
    valid_roots: list[Path] = []
    for root_raw in approved_roots:
        try:
            valid_roots.append(validate_root(root_raw))
        except (OSError, ValueError):
            continue
    for root in valid_roots:
        if root.name.casefold() == needle:
            return root
    for root in valid_roots:
        if needle in root.name.casefold() or root.name.casefold() in needle:
            return root

    # 3. Match standard Windows user folders (Desktop, Downloads, Documents, Pictures, Music, Videos)
    std_name = _STANDARD_USER_FOLDERS.get(needle)
    if std_name:
        std_path = Path(os.environ.get("USERPROFILE", str(Path.home()))) / std_name
        if std_path.is_dir():
            return std_path

    # 4. Match subfolders inside approved roots (bounded depth <= 3)
    for root in valid_roots:
        root_depth = len(root.parts)
        for directory, dirs, _files in os.walk(root):
            cur = Path(directory)
            if len(cur.parts) - root_depth >= 3:
                dirs[:] = []
                continue
            dirs[:] = [d for d in dirs if not d.startswith(".")]
            for sub in dirs:
                if sub.casefold() == needle or needle in sub.casefold():
                    candidate = cur / sub
                    if within_roots(candidate, approved_roots) and candidate.is_dir():
                        return candidate
    return None


def open_folder(folder: Path) -> str:
    """Open a verified directory in the OS file manager."""
    resolved = _normalize_win_path(folder.resolve(strict=True))
    if _has_ntfs_ads(resolved) or not resolved.is_dir():
        raise ValueError("Target is not a valid folder.")
    if os.name == "nt":
        os.startfile(str(resolved))  # type: ignore[attr-defined]
    else:
        opener = "open" if sys.platform == "darwin" else "xdg-open"
        subprocess.Popen([opener, str(resolved)], start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    return f"Opened folder {resolved}."


def list_folder(folder: Path, limit: int = 40) -> list[str]:
    """List top-level folders and files inside a verified directory."""
    resolved = _normalize_win_path(folder.resolve(strict=True))
    if _has_ntfs_ads(resolved) or not resolved.is_dir():
        raise ValueError("Target is not a valid folder.")
    items: list[str] = []
    try:
        entries = sorted(resolved.iterdir(), key=lambda p: (not p.is_dir(), p.name.casefold()))
    except OSError:
        return []
    for entry in entries:
        if entry.name.startswith("."):
            continue
        items.append(f"{entry.name}/" if entry.is_dir() else entry.name)
        if len(items) >= limit:
            break
    return items


def discover_chrome_profiles(local_state_path: Path | None = None) -> list[tuple[str, str]]:
    """Return [(profile_dir, display_name)] from Chrome's Local State file."""
    path = local_state_path
    if path is None:
        local_app_data = os.environ.get("LOCALAPPDATA", "")
        if not local_app_data:
            return []
        path = Path(local_app_data) / "Google" / "Chrome" / "User Data" / "Local State"
    if not path.is_file():
        return []
    try:
        data = json.loads(path.read_text(encoding="utf-8", errors="replace"))
    except (OSError, ValueError):
        return []
    cache = data.get("profile", {}).get("info_cache", {})
    if not isinstance(cache, dict):
        return []
    profiles: list[tuple[str, str]] = []
    for directory, meta in cache.items():
        if isinstance(directory, str) and isinstance(meta, dict):
            name = str(meta.get("name") or directory).strip()
            profiles.append((directory, name))
    return sorted(profiles, key=lambda item: item[1].casefold())


def _find_chrome_executable() -> Path | None:
    candidates = [
        Path(os.environ.get("PROGRAMFILES", r"C:\Program Files")) / "Google" / "Chrome" / "Application" / "chrome.exe",
        Path(os.environ.get("PROGRAMFILES(X86)", r"C:\Program Files (x86)")) / "Google" / "Chrome" / "Application" / "chrome.exe",
        Path(os.environ.get("LOCALAPPDATA", "")) / "Google" / "Chrome" / "Application" / "chrome.exe",
    ]
    for candidate in candidates:
        if candidate.is_file():
            return candidate
    which = shutil.which("chrome") or shutil.which("chrome.exe")
    return Path(which) if which else None


def match_chrome_profile(query: str, profiles: list[tuple[str, str]]) -> tuple[str, str] | None:
    needle = " ".join(query.casefold().split())
    if not needle or not profiles:
        return None
    for directory, name in profiles:
        if name.casefold() == needle or directory.casefold() == needle:
            return (directory, name)
    for directory, name in profiles:
        if needle in name.casefold() or name.casefold() in needle:
            return (directory, name)
    # Token overlap (e.g. "Ahayas Technology" -> "Ahayas")
    needle_tokens = set(re.findall(r"[a-z0-9]+", needle))
    scored: list[tuple[int, tuple[str, str]]] = []
    for item in profiles:
        name_tokens = set(re.findall(r"[a-z0-9]+", item[1].casefold()))
        overlap = len(needle_tokens & name_tokens)
        if overlap > 0:
            scored.append((overlap, item))
    if scored:
        scored.sort(key=lambda pair: pair[0], reverse=True)
        return scored[0][1]
    names = [name for _d, name in profiles]
    close = difflib.get_close_matches(needle, [n.casefold() for n in names], n=1, cutoff=0.6)
    if close:
        for directory, name in profiles:
            if name.casefold() == close[0]:
                return (directory, name)
    return None


def launch_chrome_profile(
    profile_query: str,
    *,
    local_state_path: Path | None = None,
    chrome_exe: Path | None = None,
    url: str = "",
) -> dict[str, Any]:
    """Launch Google Chrome directly into a matching user profile."""
    profiles = discover_chrome_profiles(local_state_path)
    matched = match_chrome_profile(profile_query, profiles)
    if matched is None:
        return {
            "kind": "not_found",
            "query": profile_query,
            "available": [name for _d, name in profiles],
        }
    directory, display_name = matched
    exe = chrome_exe or _find_chrome_executable()
    if exe is None or not exe.is_file():
        raise FileNotFoundError("Google Chrome executable was not found on this PC.")
    cmd = [str(exe), f"--profile-directory={directory}"]
    if url:
        safe_url = normalize_web_url(url)
        cmd.append(safe_url)
    subprocess.Popen(cmd, start_new_session=True, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, shell=False)
    return {
        "kind": "launched",
        "profile": display_name,
        "directory": directory,
        "message": f"Opened Chrome with profile “{display_name}”.",
    }


def normalize_web_url(raw: str) -> str:
    """Validate and normalize a web URL or well-known site name (http/https only)."""
    cleaned = raw.strip().strip('"\'').strip(" .?!")
    low = cleaned.casefold()
    if low in WELL_KNOWN_SITES:
        return WELL_KNOWN_SITES[low]
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", cleaned):
        if re.fullmatch(r"[a-zA-Z0-9-]+(?:\.[a-zA-Z0-9-]+)+(?:/[^\s]*)?", cleaned):
            cleaned = "https://" + cleaned
        else:
            raise ValueError("Unsupported URL or website name.")
    parsed = urlsplit(cleaned)
    if parsed.scheme.lower() not in {"http", "https"} or not parsed.netloc:
        raise ValueError("Only http:// and https:// URLs are allowed.")
    return cleaned


def open_web_url(url: str) -> str:
    """Open a validated http/https URL in the user's default browser."""
    safe_url = normalize_web_url(url)
    webbrowser.open(safe_url)
    return f"Opened {safe_url} in your browser."


def build_browser_search_url(engine: str, query: str) -> str:
    encoded = quote_plus(query.strip())
    if engine.casefold() == "youtube":
        return f"https://www.youtube.com/results?search_query={encoded}"
    return f"https://www.google.com/search?q={encoded}"
