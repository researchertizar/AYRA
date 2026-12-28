from __future__ import annotations

import hashlib
import os
import shutil
import uuid
from pathlib import Path
from typing import Protocol

from .tools import within_roots

BLOCKED_EXECUTABLE_SUFFIXES = frozenset({
    ".bat", ".cmd", ".ps1", ".psm1", ".psd1", ".vbs", ".vbe", ".js", ".jse",
    ".wsf", ".wsh", ".hta", ".exe", ".com", ".scr", ".msi", ".msp", ".pif",
    ".reg", ".dll", ".py", ".pyw", ".lnk", ".url", ".scf", ".inf", ".cpl",
    ".msc", ".chm", ".appref-ms", ".jar", ".docm", ".xlsm",
})


class FileJournal(Protocol):
    def record_file_operation(self, operation_id: str, action: str, source: str, destination: str, status: str, error: str = "") -> None: ...
    def update_file_operation(self, operation_id: str, status: str, error: str = "") -> None: ...
    def get_file_operation(self, operation_id: str) -> dict[str, str] | None: ...
    def recent_file_operations(self, limit: int = 100) -> list[dict[str, str]]: ...


_WINDOWS_RESERVED_NAMES = {
    "con", "prn", "aux", "nul",
    *(f"com{i}" for i in range(1, 10)),
    *(f"lpt{i}" for i in range(1, 10)),
}


def _is_link(path: Path) -> bool:
    is_junction = getattr(path, "is_junction", None)
    return path.is_symlink() or (callable(is_junction) and bool(is_junction()))


def _validate_filename(name: str, *, allow_executable: bool = False) -> str:
    if name != name.strip():
        raise ValueError("File names cannot start or end with spaces.")
    cleaned = name
    if (
        not cleaned
        or cleaned in {".", ".."}
        or any(char in cleaned for char in '<>:"/\\|?*')
        or any(ord(char) < 32 for char in cleaned)
        or cleaned.endswith((".", " "))
    ):
        raise ValueError("Enter a valid file name without a folder path.")
    stem = cleaned.split(".", 1)[0].casefold()
    is_reserved = getattr(os.path, "isreserved", None)
    if stem in _WINDOWS_RESERVED_NAMES or (callable(is_reserved) and bool(is_reserved(cleaned))):
        raise ValueError("That file name is reserved by Windows.")
    if not allow_executable and Path(cleaned).suffix.casefold() in BLOCKED_EXECUTABLE_SUFFIXES:
        raise PermissionError("AIRA will not create, rename, or move executable or script files.")
    return cleaned


def _file_digest(path: Path) -> str:
    h = hashlib.sha256()
    size = 0
    with path.open("rb") as handle:
        while chunk := handle.read(65536):
            h.update(chunk)
            size += len(chunk)
    return f"sha256={h.hexdigest()};size={size}"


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


class FileOperationService:
    """Approved-root file moves with a durable audit journal and guarded undo."""

    def __init__(self, approved_roots: list[str], journal: FileJournal):
        self.approved_roots = _resolve_existing_roots(approved_roots)
        self.journal = journal

    def move(self, source: Path, destination: Path) -> dict[str, str]:
        return self._move("move", source, destination)

    def rename(self, source: Path, new_name: str) -> dict[str, str]:
        name = _validate_filename(new_name)
        return self._move("rename", source, source.expanduser().parent / name)

    def _move(self, action: str, source: Path, destination: Path) -> dict[str, str]:
        if _is_link(source):
            raise PermissionError("Symbolic links cannot be moved or renamed by AIRA.")
        if _is_link(destination):
            raise PermissionError("AIRA will not replace a symbolic link.")
        _validate_filename(destination.name)
        source = source.expanduser().resolve(strict=True)
        destination = destination.expanduser().resolve(strict=False)
        if not within_roots(source, self.approved_roots) or not within_roots(destination.parent, self.approved_roots):
            raise PermissionError("Both source and destination must be inside approved folders.")
        if not source.is_file():
            raise ValueError("Source must be a file.")
        if destination.exists() or _is_link(destination):
            raise FileExistsError("Destination already exists; choose a different name.")

        operation_id = str(uuid.uuid4())
        metadata = _file_digest(source)
        self.journal.record_file_operation(operation_id, action, str(source), str(destination), "prepared", metadata)
        try:
            destination.parent.mkdir(parents=True, exist_ok=True)
            # Recheck after creating parents; root links or permissions may have changed.
            if not within_roots(destination.parent, self.approved_roots) or destination.exists() or _is_link(destination):
                raise PermissionError("Destination changed during the operation; move was stopped.")
            shutil.move(str(source), str(destination))
            self.journal.update_file_operation(operation_id, "completed", metadata)
        except Exception as exc:
            self.journal.update_file_operation(operation_id, "failed", f"{type(exc).__name__}: {exc}")
            raise
        record = self.journal.get_file_operation(operation_id)
        if record is None:
            raise RuntimeError("Move completed, but its audit record could not be read.")
        return record

    def create_file(self, destination: Path, content: str = "") -> dict[str, str]:
        candidate = destination.expanduser()
        if _is_link(candidate):
            raise PermissionError("AIRA will not create or replace a symbolic link.")
        _validate_filename(candidate.name)
        target = candidate.resolve(strict=False)
        if not within_roots(target.parent, self.approved_roots):
            raise PermissionError("The new file must be inside an approved folder.")
        if target.exists() or _is_link(target):
            raise FileExistsError("That path already exists; choose a different name.")
        if len(content) > 200_000:
            raise ValueError("New file content is limited to 200,000 characters.")
        operation_id = str(uuid.uuid4())
        encoded = content.encode("utf-8")
        digest = hashlib.sha256(encoded).hexdigest()
        metadata = f"sha256={digest};size={len(encoded)}"
        self.journal.record_file_operation(operation_id, "create", "", str(target), "prepared", metadata)
        try:
            target.parent.mkdir(parents=True, exist_ok=True)
            if not within_roots(target.parent, self.approved_roots):
                raise PermissionError("The destination changed during creation; operation stopped.")
            with target.open("x", encoding="utf-8", newline="") as stream:
                stream.write(content)
            self.journal.update_file_operation(operation_id, "completed", metadata)
        except Exception as exc:
            self.journal.update_file_operation(operation_id, "failed", f"{type(exc).__name__}: {exc}")
            raise
        record = self.journal.get_file_operation(operation_id)
        if record is None:
            raise RuntimeError("File was created, but its audit record could not be read.")
        return record

    def delete_to_recycle_bin(self, path: Path, *, deleter=None) -> dict[str, str]:
        candidate = path.expanduser()
        if _is_link(candidate):
            raise PermissionError("Symbolic links cannot be deleted by AIRA.")
        target = candidate.resolve(strict=True)
        if not within_roots(target, self.approved_roots):
            raise PermissionError("The file is outside AIRA's approved folders.")
        if not target.is_file():
            raise ValueError("Only one regular file can be sent to the Recycle Bin.")
        if deleter is None:
            from .windows_actions import recycle_file
            deleter = recycle_file
        operation_id = str(uuid.uuid4())
        self.journal.record_file_operation(operation_id, "delete", str(target), "Windows Recycle Bin", "prepared")
        try:
            result = deleter(target, self.approved_roots)
            self.journal.update_file_operation(operation_id, "completed")
        except Exception as exc:
            self.journal.update_file_operation(operation_id, "failed", f"{type(exc).__name__}: {exc}")
            raise
        record = self.journal.get_file_operation(operation_id)
        if record is None:
            raise RuntimeError("File was recycled, but its audit record could not be read.")
        return {**record, **result}

    def undo(self, operation_id: str) -> bool:
        operation = self.journal.get_file_operation(operation_id)
        if operation is None:
            raise KeyError("File operation was not found.")
        if operation["status"] != "completed" or operation["action"] not in {"move", "rename", "create"}:
            raise ValueError("Only a completed create, move, or rename can be undone.")
        if operation["action"] == "create":
            candidate = Path(operation["destination"])
            if _is_link(candidate):
                raise PermissionError("The created file was replaced by a symbolic link; undo stopped.")
            target = candidate.resolve(strict=True)
            if not within_roots(target, self.approved_roots) or not target.is_file():
                raise PermissionError("The created file is no longer a regular file inside an approved folder.")
            try:
                expected_hash, expected_size_str = operation["error"].removeprefix("sha256=").split(";size=", 1)
                expected_size = int(expected_size_str)
            except (ValueError, TypeError):
                raise ValueError("Creation record has no safe undo verification data.") from None
            if target.stat().st_size != expected_size:
                raise ValueError("The file changed after creation; undo will not remove its contents.")
            content = target.read_bytes()
            if len(content) != expected_size or hashlib.sha256(content).hexdigest() != expected_hash:
                raise ValueError("The file changed after creation; undo will not remove its contents.")
            self.journal.update_file_operation(operation_id, "undoing")
            try:
                target.unlink()
                self.journal.update_file_operation(operation_id, "undone")
                return True
            except Exception as exc:
                self.journal.update_file_operation(operation_id, "undo_failed", f"{type(exc).__name__}: {exc}")
                raise
        source_path = Path(operation["source"])
        destination_path = Path(operation["destination"])
        if _is_link(source_path) or _is_link(destination_path):
            raise PermissionError("Undo paths cannot be symbolic links.")
        source = source_path.resolve(strict=False)
        destination = destination_path.resolve(strict=True)
        if not within_roots(source.parent, self.approved_roots) or not within_roots(destination, self.approved_roots):
            raise PermissionError("Undo paths are no longer inside approved folders.")
        if source.exists() or _is_link(source):
            raise FileExistsError("The original path now contains a file; undo would overwrite it.")
        if (
            operation["error"].startswith("sha256=")
            and ";size=" in operation["error"]
            and _file_digest(destination) != operation["error"]
        ):
            raise ValueError("The moved file changed after the operation; undo stopped to avoid moving a different file.")
        self.journal.update_file_operation(operation_id, "undoing", operation["error"])
        try:
            source.parent.mkdir(parents=True, exist_ok=True)
            if source.exists() or not within_roots(source.parent, self.approved_roots):
                raise PermissionError("Original path changed during undo; operation was stopped.")
            shutil.move(str(destination), str(source))
            self.journal.update_file_operation(operation_id, "undone")
            return True
        except Exception as exc:
            self.journal.update_file_operation(operation_id, "undo_failed", f"{type(exc).__name__}: {exc}")
            raise

    def recover_pending(self) -> list[str]:
        """Reconcile operations interrupted between the filesystem and database writes."""
        reconciled: list[str] = []
        for operation in self.journal.recent_file_operations():
            if operation["status"] not in {"prepared", "undoing"}:
                continue
            source = Path(operation["source"])
            destination = Path(operation["destination"])
            if (
                operation["destination"]
                and operation["destination"] != "Windows Recycle Bin"
                and not within_roots(destination.parent, self.approved_roots)
            ):
                self.journal.update_file_operation(
                    operation["operation_id"], "unknown", "Path is outside current approved folders; skipped recovery."
                )
                reconciled.append(operation["operation_id"])
                continue
            if operation["source"] and not within_roots(source.parent, self.approved_roots):
                self.journal.update_file_operation(
                    operation["operation_id"], "unknown", "Source path is outside current approved folders; skipped recovery."
                )
                reconciled.append(operation["operation_id"])
                continue
            if operation["status"] == "prepared":
                if operation["action"] == "create":
                    try:
                        expected_hash, expected_size_str = operation["error"].removeprefix("sha256=").split(";size=", 1)
                        expected_size = int(expected_size_str)
                        completed_create = (
                            not _is_link(destination)
                            and destination.is_file()
                            and destination.stat().st_size == expected_size
                            and hashlib.sha256(destination.read_bytes()).hexdigest() == expected_hash
                        )
                    except (OSError, ValueError):
                        completed_create = False
                    if completed_create:
                        status, error = "completed", operation["error"]
                    elif not destination.exists():
                        status, error = "failed", "Create was interrupted before a file appeared."
                    else:
                        status, error = "unknown", "Created file differs from its expected contents; inspect it manually."
                elif operation["action"] == "delete":
                    if not source.exists():
                        status, error = "completed", "Recycle Bin deletion recovered after interruption."
                    else:
                        status, error = "failed", "Delete did not complete before interruption."
                elif destination.exists() and not source.exists():
                    status, error = "completed", "Recovered after interrupted database update."
                elif source.exists() and not destination.exists():
                    status, error = "failed", "Move did not complete before interruption."
                else:
                    status, error = "unknown", "Could not determine move outcome; inspect both paths."
            else:
                if operation["action"] == "create":
                    if not destination.exists():
                        status, error = "undone", "Created file removal recovered after interruption."
                    else:
                        status, error = "completed", operation["error"]
                elif source.exists() and not destination.exists():
                    status, error = "undone", "Undo recovered after interrupted database update."
                elif destination.exists() and not source.exists():
                    status, error = "completed", "Undo did not complete before interruption."
                else:
                    status, error = "unknown", "Could not determine undo outcome; inspect both paths."
            self.journal.update_file_operation(operation["operation_id"], status, error)
            reconciled.append(operation["operation_id"])
        return reconciled
