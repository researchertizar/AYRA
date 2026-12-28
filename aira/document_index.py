from __future__ import annotations

import os
import re
import sqlite3
from collections.abc import Callable
from pathlib import Path

from .tools import extract_document, within_roots

SUPPORTED = {".txt", ".md", ".csv", ".log", ".pdf", ".docx"}
PAGE_MARKER = re.compile(r"(?m)^\[Page\s+(\d+)\]\s*$")
TOKEN = re.compile(r"[\w]+", re.UNICODE)


def _resolve_existing_roots(approved_roots: list[str]) -> list[str]:
    resolved: list[str] = []
    for root in approved_roots:
        try:
            candidate = Path(root).expanduser().resolve(strict=True)
            if candidate.is_dir():
                resolved.append(str(candidate))
        except OSError:
            continue
    return resolved


class DocumentIndex:
    """Rebuildable local full-text index; original documents remain canonical."""

    def __init__(self, database: Path, approved_roots: list[str]):
        database.parent.mkdir(parents=True, exist_ok=True)
        self.roots = _resolve_existing_roots(approved_roots)
        self.db = sqlite3.connect(database, timeout=5.0)
        self.db.execute("PRAGMA busy_timeout=5000")
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=NORMAL")
        self.db.execute("PRAGMA temp_store=MEMORY")
        try:
            self.db.execute("CREATE VIRTUAL TABLE IF NOT EXISTS document_chunks USING fts5(path UNINDEXED, page UNINDEXED, content, tokenize='unicode61')")
        except sqlite3.OperationalError as exc:
            self.db.close()
            raise RuntimeError("This SQLite build does not include FTS5 document search.") from exc

    def index_file(self, path: Path) -> int:
        canonical = path.expanduser().resolve(strict=True)
        if not self.roots or not within_roots(canonical, self.roots):
            raise PermissionError("Document is outside approved folders.")
        if canonical.suffix.casefold() not in SUPPORTED:
            raise ValueError("Unsupported document type.")
        text = extract_document(canonical)
        rows = self._build_chunks(canonical, text)
        with self.db:
            self.db.execute("DELETE FROM document_chunks WHERE path=?", (str(canonical),))
            self.db.executemany("INSERT INTO document_chunks(path,page,content) VALUES(?,?,?)", rows)
            return len(rows)

    def set_approved_roots(self, roots: list[str]) -> None:
        self.roots = _resolve_existing_roots(roots)
        stale = [row[0] for row in self.db.execute("SELECT DISTINCT path FROM document_chunks")
                 if not self.roots or not within_roots(Path(row[0]), self.roots)]
        with self.db:
            self.db.executemany("DELETE FROM document_chunks WHERE path=?", ((path,) for path in stale))

    @staticmethod
    def _build_chunks(path: Path, text: str, chunk_size: int = 1200) -> list[tuple[str, str, str]]:
        resolved_str = str(path.resolve())
        markers = list(PAGE_MARKER.finditer(text))
        sections: list[tuple[str, str | None]] = []
        if markers:
            if text[:markers[0].start()].strip():
                sections.append((text[:markers[0].start()], None))
            for i, marker in enumerate(markers):
                end = markers[i + 1].start() if i + 1 < len(markers) else len(text)
                sections.append((text[marker.end():end].strip(), marker.group(1)))
        else:
            sections.append((text, None))
        rows: list[tuple[str, str, str]] = []
        for section, page in sections:
            paragraph_parts = [part.strip() for part in re.split(r"\n\s*\n", section) if part.strip()]
            current = ""
            page_str = page or ""
            for part in paragraph_parts:
                while len(part) > chunk_size:
                    if current:
                        rows.append((resolved_str, page_str, current))
                        current = ""
                    rows.append((resolved_str, page_str, part[:chunk_size]))
                    part = part[chunk_size:]
                candidate = f"{current}\n\n{part}".strip()
                if current and len(candidate) > chunk_size:
                    rows.append((resolved_str, page_str, current))
                    current = part
                else:
                    current = candidate
            if current:
                rows.append((resolved_str, page_str, current))
        return rows

    _SKIP_DIRS = frozenset({"node_modules", "venv", ".venv", "dist", "build", "target", "__pycache__"})

    def _insert_chunks(self, path: Path, text: str, chunk_size: int = 1200) -> int:
        rows = self._build_chunks(path, text, chunk_size=chunk_size)
        self.db.executemany("INSERT INTO document_chunks(path,page,content) VALUES(?,?,?)", rows)
        return len(rows)

    def rebuild(self, *, progress: Callable[[int, int], None] | None = None,
                cancelled: Callable[[], bool] | None = None) -> dict[str, object]:
        files: list[Path] = []
        for raw in self.roots:
            try:
                root = Path(raw).resolve(strict=True)
            except OSError:
                continue
            for directory, dirs, names in os.walk(root):
                dirs[:] = [
                    name for name in dirs
                    if not name.startswith(".") and name.casefold() not in self._SKIP_DIRS
                ]
                files.extend(Path(directory) / name for name in names if Path(name).suffix.casefold() in SUPPORTED)
        total = len(files)
        warnings: list[str] = []
        was_cancelled = False
        chunks_indexed = 0
        pending_batch: list[tuple[str, str, str]] = []
        # Stream chunks in bounded batches to avoid holding an entire corpus in RAM on 8 GB laptops.
        with self.db:
            self.db.execute("DELETE FROM document_chunks")
        for number, path in enumerate(files, start=1):
            if cancelled is not None and cancelled():
                was_cancelled = True
                break
            try:
                if within_roots(path, self.roots):
                    pending_batch.extend(self._build_chunks(path, extract_document(path)))
                    if len(pending_batch) >= 200:
                        with self.db:
                            self.db.executemany(
                                "INSERT INTO document_chunks(path,page,content) VALUES(?,?,?)",
                                pending_batch,
                            )
                        chunks_indexed += len(pending_batch)
                        pending_batch.clear()
            except Exception as exc:  # noqa: BLE001 - per-file extraction isolation preserves batch indexing
                warnings.append(f"{path}: {type(exc).__name__}: {exc}")
            if progress:
                progress(number, total)
        if was_cancelled:
            with self.db:
                self.db.execute("DELETE FROM document_chunks")
            return {"files_seen": total, "chunks_indexed": 0, "warnings": warnings, "cancelled": True}
        if pending_batch:
            with self.db:
                self.db.executemany(
                    "INSERT INTO document_chunks(path,page,content) VALUES(?,?,?)",
                    pending_batch,
                )
            chunks_indexed += len(pending_batch)
        return {"files_seen": total, "chunks_indexed": chunks_indexed, "warnings": warnings, "cancelled": False}

    def search(self, query: str, limit: int = 30) -> list[dict[str, object]]:
        tokens = TOKEN.findall(query)[:24]
        if not tokens or not self.roots:
            return []
        bounded_limit = max(1, min(limit, 100))
        match = " AND ".join(f'"{token.replace(chr(34), chr(34) * 2)}"' for token in tokens)
        try:
            rows = self.db.execute("""SELECT path,page,snippet(document_chunks,2,'[',']','…',18)
                FROM document_chunks WHERE document_chunks MATCH ? LIMIT ?""", (match, bounded_limit * 3)).fetchall()
        except sqlite3.OperationalError:
            return []
        results: list[dict[str, object]] = []
        for row in rows:
            if within_roots(Path(row[0]), self.roots):
                results.append({"path": row[0], "page": int(row[1]) if row[1] else None, "snippet": row[2]})
                if len(results) >= bounded_limit:
                    break
        return results

    def close(self) -> None:
        self.db.close()
