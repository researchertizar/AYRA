import tempfile
import unittest
from pathlib import Path

from aira.store import Store


class MemoryFeatureTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.store = Store(self.base / "aira.sqlite3")

    def tearDown(self):
        self.store.close()
        self.temp.cleanup()

    def test_preferences_can_be_created_edited_listed_and_deleted(self):
        preference_id = self.store.save_preference("I prefer concise answers")
        self.assertEqual(self.store.preferences()[0][1], "I prefer concise answers")
        self.store.update_preference(preference_id, "I prefer short answers")
        self.assertEqual(self.store.preferences()[0][1], "I prefer short answers")
        self.store.delete_preference(preference_id)
        self.assertEqual(self.store.preferences(), [])

    def test_transcript_search_returns_matching_local_messages(self):
        self.store.add_message("c1", "user", "find my biology notes")
        self.store.add_message("c1", "assistant", "No biology files found")
        self.store.add_message("c2", "user", "open calculator")
        self.assertEqual(len(self.store.search_messages("biology")), 2)

    def test_database_backup_and_restore(self):
        self.store.add_message("c1", "user", "before backup")
        backup = self.base / "backup.sqlite3"
        self.store.backup_to(backup)
        self.store.add_message("c1", "user", "after backup")
        safety_copy = self.store.restore_from(backup)
        texts = [row[1] for row in self.store.history()]
        self.assertIn("before backup", texts)
        self.assertNotIn("after backup", texts)
        self.assertTrue(safety_copy.is_file())

    def test_restore_rejects_non_aira_database_without_changing_current_data(self):
        self.store.add_message("c1", "user", "keep this")
        invalid = self.base / "not-aira.sqlite3"
        import sqlite3
        connection = sqlite3.connect(invalid)
        connection.execute("CREATE TABLE unrelated(value TEXT)")
        connection.commit()
        connection.close()
        with self.assertRaises(ValueError):
            self.store.restore_from(invalid)
        self.assertEqual(self.store.history()[0][1], "keep this")


if __name__ == "__main__":
    unittest.main()
