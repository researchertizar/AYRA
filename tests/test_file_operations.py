import tempfile
import unittest
from pathlib import Path

from aira.filesystem import FileOperationService
from aira.store import Store


class FileOperationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        base = Path(self.temp.name)
        self.root = base / "allowed"
        self.root.mkdir()
        self.store = Store(base / "aira.sqlite3")
        self.service = FileOperationService([str(self.root)], self.store)

    def tearDown(self):
        self.store.close()
        self.temp.cleanup()

    def test_move_is_journaled_and_can_be_undone(self):
        source = self.root / "before.txt"
        destination = self.root / "folder" / "after.txt"
        source.write_text("sample", encoding="utf-8")
        op = self.service.move(source, destination)
        self.assertEqual(op["status"], "completed")
        self.assertEqual(destination.read_text(encoding="utf-8"), "sample")
        self.assertTrue(self.service.undo(op["operation_id"]))
        self.assertEqual(source.read_text(encoding="utf-8"), "sample")
        self.assertFalse(destination.exists())

    def test_move_rejects_outside_root_and_collision(self):
        source = self.root / "before.txt"
        source.write_text("sample", encoding="utf-8")
        with self.assertRaises(PermissionError):
            self.service.move(source, Path(self.temp.name) / "outside.txt")
        existing = self.root / "exists.txt"
        existing.write_text("keep", encoding="utf-8")
        with self.assertRaises(FileExistsError):
            self.service.move(source, existing)
        self.assertEqual(existing.read_text(encoding="utf-8"), "keep")

    def test_undo_refuses_to_overwrite_a_new_file(self):
        source = self.root / "before.txt"
        destination = self.root / "after.txt"
        source.write_text("sample", encoding="utf-8")
        op = self.service.move(source, destination)
        source.write_text("new data", encoding="utf-8")
        with self.assertRaises(FileExistsError):
            self.service.undo(op["operation_id"])
        self.assertEqual(source.read_text(encoding="utf-8"), "new data")

    def test_recovery_reconciles_move_completed_before_database_update(self):
        source = self.root / "before.txt"
        destination = self.root / "after.txt"
        source.write_text("sample", encoding="utf-8")
        self.store.record_file_operation("interrupted", "move", str(source), str(destination), "prepared")
        source.rename(destination)
        self.assertEqual(self.service.recover_pending(), ["interrupted"])
        record = self.store.get_file_operation("interrupted")
        self.assertEqual(record["status"], "completed")

    def test_create_file_is_confined_and_journaled(self):
        destination = self.root / "notes" / "new.txt"
        operation = self.service.create_file(destination, "hello")
        self.assertEqual(destination.read_text(encoding="utf-8"), "hello")
        self.assertEqual(operation["action"], "create")
        self.assertEqual(operation["status"], "completed")
        with self.assertRaises(FileExistsError):
            self.service.create_file(destination)
        with self.assertRaises(PermissionError):
            self.service.create_file(Path(self.temp.name) / "outside.txt")

    def test_create_undo_removes_only_the_unchanged_file(self):
        destination = self.root / "empty.txt"
        operation = self.service.create_file(destination)
        self.assertTrue(self.service.undo(operation["operation_id"]))
        self.assertFalse(destination.exists())

        changed = self.root / "changed.txt"
        operation = self.service.create_file(changed)
        changed.write_text("new user data", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "changed after creation"):
            self.service.undo(operation["operation_id"])
        self.assertEqual(changed.read_text(encoding="utf-8"), "new user data")

    def test_rename_is_journaled_and_can_be_undone(self):
        source = self.root / "before.txt"
        source.write_text("sample", encoding="utf-8")
        operation = self.service.rename(source, "after.txt")
        destination = self.root / "after.txt"
        self.assertEqual(operation["action"], "rename")
        self.assertTrue(destination.exists())
        self.assertTrue(self.service.undo(operation["operation_id"]))
        self.assertEqual(source.read_text(encoding="utf-8"), "sample")
        self.assertFalse(destination.exists())

    def test_rename_rejects_path_names_and_collisions(self):
        source = self.root / "before.txt"
        source.write_text("sample", encoding="utf-8")
        (self.root / "taken.txt").write_text("keep", encoding="utf-8")
        with self.assertRaises(ValueError):
            self.service.rename(source, "../taken.txt")
        with self.assertRaises(FileExistsError):
            self.service.rename(source, "taken.txt")
        self.assertTrue(source.exists())

    def test_blocks_executable_extensions_on_create_rename_and_move_and_verifies_move_undo_hash(self):
        from aira.tools import within_roots

        with self.assertRaises(PermissionError):
            self.service.create_file(self.root / "drop.bat", "calc.exe")
        note = self.root / "note.txt"
        self.service.create_file(note, "original")
        with self.assertRaises(PermissionError):
            self.service.rename(note, "note.bat")
        with self.assertRaises(PermissionError):
            self.service.move(note, self.root / "run.ps1")

        # NTFS ADS rejected; extended \\?\ path accepted
        self.assertFalse(within_roots(Path(f"{self.root}\\note.txt:hidden.txt"), [str(self.root)]))
        self.assertTrue(within_roots(Path(f"\\\\?\\{note.resolve()}"), [str(self.root)]))

        # Move undo refuses if destination was replaced with different content
        moved_dest = self.root / "moved.txt"
        op = self.service.move(note, moved_dest)
        moved_dest.write_text("completely different file", encoding="utf-8")
        with self.assertRaisesRegex(ValueError, "changed after the operation"):
            self.service.undo(op["operation_id"])


if __name__ == "__main__":
    unittest.main()
