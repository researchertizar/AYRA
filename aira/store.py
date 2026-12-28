from __future__ import annotations

import sqlite3
import threading
import time
import urllib.parse
import uuid
from datetime import UTC, datetime
from pathlib import Path


def _escape_csv_cell(value: object) -> object:
    if isinstance(value, str) and value and value[0] in ("=", "+", "-", "@", "\t", "\r", "\n"):
        return "'" + value
    return value


class Store:
    def __init__(self, path: Path):
        path.parent.mkdir(parents=True, exist_ok=True)
        self.path = path.resolve(strict=False)
        self._lock = threading.RLock()
        self.db = self._connect()
        self._initialize_schema()

    def _connect(self) -> sqlite3.Connection:
        conn = sqlite3.connect(self.path, check_same_thread=False, timeout=5.0)
        conn.execute("PRAGMA busy_timeout=5000")
        conn.execute("PRAGMA journal_mode=WAL")
        conn.execute("PRAGMA synchronous=NORMAL")
        conn.execute("PRAGMA temp_store=MEMORY")
        return conn

    def _initialize_schema(self) -> None:
        with self._lock:
            self.db.execute("PRAGMA foreign_keys=ON")
            self.db.executescript("""
                CREATE TABLE IF NOT EXISTS messages (
                  id INTEGER PRIMARY KEY, conversation_id TEXT NOT NULL, role TEXT NOT NULL,
                  text TEXT NOT NULL, created_at TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS tasks (
                  id INTEGER PRIMARY KEY, summary TEXT NOT NULL, status TEXT NOT NULL,
                  detail TEXT NOT NULL DEFAULT '', created_at TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS file_operations (
                  operation_id TEXT PRIMARY KEY, action TEXT NOT NULL, source TEXT NOT NULL,
                  destination TEXT NOT NULL, status TEXT NOT NULL, error TEXT NOT NULL DEFAULT '',
                  created_at TEXT NOT NULL, updated_at TEXT NOT NULL
                );
                CREATE TABLE IF NOT EXISTS preferences (
                  preference_id TEXT PRIMARY KEY, content TEXT NOT NULL,
                  created_at TEXT NOT NULL, updated_at TEXT NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_messages_time ON messages(created_at);
                CREATE INDEX IF NOT EXISTS idx_messages_conv ON messages(conversation_id, id);
                CREATE INDEX IF NOT EXISTS idx_preferences_updated ON preferences(updated_at);
            """)
            self.db.commit()

    def quick_check(self) -> str:
        with self._lock:
            row = self.db.execute("PRAGMA quick_check").fetchone()
            return str(row[0]) if row else "unknown"

    @staticmethod
    def now() -> str:
        return datetime.now(UTC).isoformat()

    def add_message(self, conversation_id: str, role: str, text: str) -> int:
        with self._lock, self.db:
            cur = self.db.execute(
                "INSERT INTO messages(conversation_id,role,text,created_at) VALUES(?,?,?,?)",
                (conversation_id, role, text, self.now()),
            )
            return int(cur.lastrowid or 0)

    def history(
        self,
        limit: int = 200,
        *,
        conversation_id: str | None = None,
        exclude_id: int | None = None,
    ) -> list[tuple[str, str, str]]:
        clauses: list[str] = []
        params: list[object] = []
        if conversation_id is not None:
            clauses.append("conversation_id = ?")
            params.append(conversation_id)
        if exclude_id is not None:
            clauses.append("id != ?")
            params.append(exclude_id)
        where = f"WHERE {' AND '.join(clauses)} " if clauses else ""
        params.append(limit)
        with self._lock:
            rows = self.db.execute(
                f"SELECT role,text,created_at FROM messages {where}ORDER BY id DESC LIMIT ?",
                params,
            ).fetchall()
        return list(reversed(rows))

    def search_messages(self, query: str, limit: int = 100) -> list[dict[str, str]]:
        query = query.strip()
        if not query:
            return []
        escaped = query.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        with self._lock:
            rows = self.db.execute("""SELECT conversation_id,role,text,created_at FROM messages
                WHERE text LIKE ? ESCAPE '\\' ORDER BY id DESC LIMIT ?""", (f"%{escaped}%", max(1, min(limit, 500)))).fetchall()
        return [{"conversation_id": row[0], "role": row[1], "text": row[2], "created_at": row[3]} for row in rows]

    def save_preference(self, content: str) -> str:
        content = content.strip()
        if not content or len(content) > 2000:
            raise ValueError("Preference must contain 1 to 2000 characters.")
        preference_id = str(uuid.uuid4())
        now = self.now()
        with self._lock, self.db:
            self.db.execute("INSERT INTO preferences(preference_id,content,created_at,updated_at) VALUES(?,?,?,?)",
                            (preference_id, content, now, now))
        return preference_id

    def preferences(self) -> list[tuple[str, str, str, str]]:
        with self._lock:
            return self.db.execute("SELECT preference_id,content,created_at,updated_at FROM preferences ORDER BY updated_at DESC").fetchall()

    def update_preference(self, preference_id: str, content: str) -> None:
        content = content.strip()
        if not content or len(content) > 2000:
            raise ValueError("Preference must contain 1 to 2000 characters.")
        with self._lock, self.db:
            cursor = self.db.execute("UPDATE preferences SET content=?,updated_at=? WHERE preference_id=?",
                                     (content, self.now(), preference_id))
        if cursor.rowcount == 0:
            raise KeyError("Preference was not found.")

    def delete_preference(self, preference_id: str) -> None:
        with self._lock, self.db:
            self.db.execute("DELETE FROM preferences WHERE preference_id=?", (preference_id,))

    def add_task(self, summary: str, status: str, detail: str = "") -> None:
        with self._lock, self.db:
            self.db.execute("INSERT INTO tasks(summary,status,detail,created_at) VALUES(?,?,?,?)",
                            (summary, status, detail, self.now()))

    def tasks(self, limit: int = 100) -> list[tuple[str, str, str, str]]:
        with self._lock:
            return self.db.execute("SELECT summary,status,detail,created_at FROM tasks ORDER BY id DESC LIMIT ?", (limit,)).fetchall()

    def export_transcripts(self, path: Path) -> None:
        import csv
        with self._lock:
            rows = self.db.execute("SELECT conversation_id,role,text,created_at FROM messages ORDER BY id").fetchall()
        with path.open("w", encoding="utf-8-sig", newline="") as f:
            writer = csv.writer(f)
            writer.writerow(["conversation_id", "role", "text", "created_at"])
            for row in rows:
                writer.writerow([_escape_csv_cell(cell) for cell in row])

    def delete_transcripts(self) -> None:
        with self._lock:
            with self.db:
                self.db.execute("DELETE FROM messages")
            try:
                self.db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                self.db.execute("VACUUM")
            except sqlite3.OperationalError:
                pass

    def backup_to(self, path: Path) -> None:
        path = path.expanduser().resolve(strict=False)
        if path == self.path:
            raise ValueError("Backup destination must differ from the active database.")
        path.parent.mkdir(parents=True, exist_ok=True)
        with self._lock:
            target = sqlite3.connect(path)
            try:
                self.db.backup(target)
            finally:
                target.close()

    def restore_from(self, path: Path) -> Path:
        source_path = path.expanduser().resolve(strict=True)
        if source_path == self.path:
            raise ValueError("Choose a backup file, not the active database.")
        clean_posix = source_path.as_posix().removeprefix("//?/")
        encoded_uri = f"file:{urllib.parse.quote(clean_posix, safe='/:')}?mode=ro"
        staged_path = self.path.with_name(f"{self.path.stem}.restore-{uuid.uuid4().hex}.sqlite3")
        with self._lock:
            source = sqlite3.connect(encoded_uri, uri=True)
            try:
                check = source.execute("PRAGMA quick_check").fetchone()
                if not check or check[0] != "ok":
                    raise ValueError("Backup database failed its integrity check.")
                tables = {row[0] for row in source.execute("SELECT name FROM sqlite_master WHERE type='table'")}
                if "messages" not in tables or "tasks" not in tables:
                    raise ValueError("Selected file is not an AIRA database backup.")
                triggers = source.execute("SELECT name FROM sqlite_master WHERE type='trigger'").fetchall()
                if triggers:
                    raise ValueError("Backup database contains unsupported SQLite triggers.")
                staged = sqlite3.connect(staged_path)
                try:
                    source.backup(staged)
                finally:
                    staged.close()
            except Exception:
                staged_path.unlink(missing_ok=True)
                raise
            finally:
                source.close()
            # Keep a recoverable copy of current data before replacing the active database.
            before_restore = self.path.with_name(f"{self.path.stem}.before-restore-{int(time.time())}-{uuid.uuid4().hex[:8]}.sqlite3")
            closed = False
            try:
                self.backup_to(before_restore)
                try:
                    self.db.execute("PRAGMA wal_checkpoint(TRUNCATE)")
                except sqlite3.OperationalError:
                    pass
                self.db.close()
                closed = True
                for suffix in ("-wal", "-shm"):
                    Path(f"{self.path}{suffix}").unlink(missing_ok=True)
                staged_path.replace(self.path)
            except Exception:
                staged_path.unlink(missing_ok=True)
                if closed:
                    self.db = self._connect()
                    self._initialize_schema()
                raise
            self.db = self._connect()
            self._initialize_schema()
            return before_restore

    def record_file_operation(self, operation_id: str, action: str, source: str, destination: str, status: str, error: str = "") -> None:
        now = self.now()
        with self._lock, self.db:
            self.db.execute("""INSERT INTO file_operations
                (operation_id,action,source,destination,status,error,created_at,updated_at)
                VALUES(?,?,?,?,?,?,?,?)""", (operation_id, action, source, destination, status, error, now, now))

    def update_file_operation(self, operation_id: str, status: str, error: str = "") -> None:
        with self._lock, self.db:
            self.db.execute("UPDATE file_operations SET status=?,error=?,updated_at=? WHERE operation_id=?",
                            (status, error, self.now(), operation_id))

    def get_file_operation(self, operation_id: str) -> dict[str, str] | None:
        with self._lock:
            row = self.db.execute("SELECT operation_id,action,source,destination,status,error,created_at,updated_at FROM file_operations WHERE operation_id=?",
                                  (operation_id,)).fetchone()
        if row is None:
            return None
        keys = ("operation_id", "action", "source", "destination", "status", "error", "created_at", "updated_at")
        return dict(zip(keys, row))

    def recent_file_operations(self, limit: int = 100) -> list[dict[str, str]]:
        with self._lock:
            rows = self.db.execute("SELECT operation_id,action,source,destination,status,error,created_at,updated_at FROM file_operations ORDER BY rowid DESC LIMIT ?", (limit,)).fetchall()
        keys = ("operation_id", "action", "source", "destination", "status", "error", "created_at", "updated_at")
        return [dict(zip(keys, row)) for row in rows]

    def close(self) -> None:
        with self._lock:
            self.db.close()
