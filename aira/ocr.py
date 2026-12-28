from __future__ import annotations

import os
import shutil
import threading
from collections.abc import Callable
from pathlib import Path

_PATH_LOCK = threading.Lock()


def _find_tesseract() -> str | None:
    # Search PATH excluding current working directory to prevent CWD hijacking.
    path_entries = [p for p in os.environ.get("PATH", "").split(os.pathsep) if p and p != "."]
    executable = shutil.which("tesseract", path=os.pathsep.join(path_entries))
    if executable:
        return executable
    candidates = [
        Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Tesseract-OCR" / "tesseract.exe",
        Path(os.environ.get("LOCALAPPDATA", Path.home())) / "Programs" / "Tesseract-OCR" / "tesseract.exe",
    ]
    for candidate in candidates:
        if candidate.is_file():
            with _PATH_LOCK:
                current = os.environ.get("PATH", "")
                parent = str(candidate.parent)
                if parent not in current.split(os.pathsep):
                    os.environ["PATH"] = parent + os.pathsep + current
            return str(candidate)
    return None


def ocr_document(
    path: Path,
    *,
    languages: str = "eng",
    tessdata: Path | None = None,
    dpi: int = 180,
    approved_roots: list[str] | None = None,
    progress: Callable[[int, int], None] | None = None,
    cancelled: Callable[[], bool] | None = None,
) -> dict[str, object]:
    """Extract page text and OCR pages with no selectable text using local Tesseract."""
    if languages != "eng":
        raise ValueError("AIRA v1 OCR supports English only (Tesseract language code 'eng').")
    if not 72 <= dpi <= 300:
        raise ValueError("OCR resolution must be between 72 and 300 DPI.")
    expanded = path.expanduser()
    if expanded.is_symlink():
        raise PermissionError("Symbolic links cannot be OCR'd by AIRA.")
    if approved_roots is not None:
        from .tools import within_roots
        if not within_roots(expanded, approved_roots):
            raise PermissionError("OCR target file is outside AIRA's approved folders.")
    try:
        import fitz
    except ImportError as exc:
        raise RuntimeError("PDF/image OCR support requires PyMuPDF (pip install PyMuPDF).") from exc

    tessdata_str: str | None = None
    if tessdata is not None:
        data_path = tessdata.expanduser().resolve(strict=True)
        if not data_path.is_dir():
            raise ValueError("Tesseract data path must be a folder.")
        tessdata_str = str(data_path)

    target_path = expanded.resolve(strict=True) if approved_roots is not None else expanded
    document = fitz.open(str(target_path))
    try:
        total = len(document)
        text_parts: list[str] = []
        ocr_pages: list[int] = []
        warnings: list[str] = []
        was_cancelled = False
        tesseract_checked = False
        tesseract_executable: str | None = None
        total_chars = 0
        for index, page in enumerate(document):
            if cancelled is not None and cancelled():
                was_cancelled = True
                break
            number = index + 1
            try:
                text = page.get_text("text").strip()
                if not text:
                    if not tesseract_checked:
                        tesseract_executable = _find_tesseract()
                        tesseract_checked = True
                    if not tesseract_executable:
                        warnings.append(f"Page {number}: RuntimeError: Tesseract is not installed or is not on PATH.")
                        if progress is not None:
                            progress(number, total)
                        continue
                    kwargs: dict[str, object] = {"language": languages, "dpi": dpi}
                    if tessdata_str is not None:
                        kwargs["tessdata"] = tessdata_str
                    text_page = page.get_textpage_ocr(**kwargs)
                    text = page.get_text("text", textpage=text_page).strip()
                    ocr_pages.append(number)
                    if not text:
                        warnings.append(f"Page {number}: OCR returned no readable text.")
                block = f"[Page {number}]\n{text}"
                text_parts.append(block)
                total_chars += len(block) + 2
                if total_chars >= 200_000:
                    if progress is not None:
                        progress(number, total)
                    break
            except Exception as exc:  # noqa: BLE001 - per-page OCR isolation preserves partial text
                warnings.append(f"Page {number}: {type(exc).__name__}: {exc}")
            if progress is not None:
                progress(number, total)
    finally:
        if hasattr(document, "close"):
            document.close()
    return {
        "text": "\n\n".join(text_parts)[:200_000],
        "page_count": total,
        "ocr_pages": ocr_pages,
        "warnings": warnings,
        "cancelled": was_cancelled,
    }
