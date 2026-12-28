import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from aira.assistant import Assistant
from aira.config import Settings
from aira.filesystem import FileOperationService
from aira.store import Store
from aira.tools import (
    AppEntry,
    _packaged_apps,
    _registry_target,
    extract_document,
    register_app,
    search_files,
    within_roots,
)


class FoundationTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.base = Path(self.temp.name)
        self.root = self.base / "approved"
        self.root.mkdir()
        self.db = Store(self.base / "data.sqlite3")

    def tearDown(self):
        self.db.close()
        self.temp.cleanup()

    def test_transcripts_round_trip_and_delete(self):
        self.db.add_message("c1", "user", "hello")
        self.db.add_message("c1", "assistant", "hi")
        rows = self.db.history()
        self.assertEqual([r[0] for r in rows], ["user", "assistant"])
        output = self.base / "export.csv"
        self.db.export_transcripts(output)
        self.assertIn("hello", output.read_text(encoding="utf-8-sig"))
        self.db.delete_transcripts()
        self.assertEqual(self.db.history(), [])

    def test_packaged_apps_are_read_from_windows_start_app_catalogue(self):
        response = type("Result", (), {"returncode": 0,
            "stdout": json.dumps({"Name": "Calculator", "AppID": "Microsoft.WindowsCalculator_8wekyb3d8bbwe!App"})})()
        with patch("aira.tools.sys.platform", "win32"), patch("aira.tools.subprocess.run", return_value=response) as run:
            entries = _packaged_apps()
        self.assertEqual(entries, [AppEntry("Calculator", "shell:AppsFolder\\Microsoft.WindowsCalculator_8wekyb3d8bbwe!App")])
        self.assertEqual(run.call_args.kwargs["shell"], False)
        self.assertLessEqual(run.call_args.kwargs["timeout"], 12)

    def test_search_is_limited_to_approved_roots(self):
        approved_file = self.root / "research-notes.txt"
        approved_file.write_text("local notes", encoding="utf-8")
        outside = self.base / "research-secret.txt"
        outside.write_text("private", encoding="utf-8")
        matches = search_files([str(self.root)], "research")
        self.assertEqual(matches, [approved_file])
        self.assertFalse(within_roots(outside, [str(self.root)]))

    def test_search_matches_words_across_hyphenated_filename(self):
        file = self.root / "implementation-checklist.md"
        file.write_text("AIRA project steps", encoding="utf-8")
        self.assertEqual(search_files([str(self.root)], "implementation checklist"), [file])

    def test_file_move_requires_both_paths_inside_roots(self):
        source = self.root / "source.txt"
        source.write_text("content", encoding="utf-8")
        target = self.root / "nested" / "target.txt"
        store = Store(self.base / "move.sqlite3")
        try:
            service = FileOperationService([str(self.root)], store)
            record = service.move(source, target)
            self.assertEqual(record["status"], "completed")
            self.assertTrue(target.exists())
            self.assertFalse(source.exists())
            with self.assertRaises(PermissionError):
                service.move(target, self.base / "escaped.txt")
        finally:
            store.close()

    def test_text_document_extraction(self):
        path = self.root / "chapter.txt"
        path.write_text("Chapter body", encoding="utf-8")
        self.assertEqual(extract_document(path), "Chapter body")
        with self.assertRaises(ValueError):
            extract_document(self.root / "unsupported.xyz")

    def test_docx_extraction_includes_table_cells_when_support_is_installed(self):
        try:
            from docx import Document
        except ImportError:
            self.skipTest("optional python-docx dependency is not installed")
        document = Document()
        document.add_paragraph("Chapter text")
        table = document.add_table(rows=1, cols=2)
        table.cell(0, 0).text = "Term"
        table.cell(0, 1).text = "Definition"
        path = self.root / "chapter.docx"
        document.save(path)
        result = extract_document(path)
        self.assertIn("Chapter text", result)
        self.assertIn("Term | Definition", result)

    def test_assistant_search_and_summary_are_local(self):
        document = self.root / "notes.txt"
        document.write_text("First sentence has enough characters for selection. Second sentence also contains enough detail to include.", encoding="utf-8")
        assistant = Assistant(Settings(approved_roots=[str(self.root)]), self.db)
        self.assertIn("notes.txt", assistant.ask("find notes"))
        summary = assistant.ask(f'summarize "{document}"')
        self.assertIn("without an AI model", summary)
        self.assertIn("First sentence", summary)

    def test_custom_app_registration_requires_existing_file(self):
        executable = self.root / "tool.exe"
        executable.write_bytes(b"stub")
        entry = register_app("Tool", str(executable))
        self.assertEqual(entry, AppEntry("Tool", str(executable.resolve())))
        with self.assertRaises(FileNotFoundError):
            register_app("Missing", str(self.root / "missing.exe"))

    def test_registry_command_parser_keeps_quoted_executable_path(self):
        executable = self.root / "Program Files" / "sample.exe"
        executable.parent.mkdir()
        executable.write_bytes(b"stub")
        self.assertEqual(_registry_target(f'"{executable}",0'), str(executable.resolve()))
        self.assertEqual(_registry_target(f'"{executable}" /launch'), str(executable.resolve()))
        self.assertIsNone(_registry_target(str(self.root / "missing.exe")))

    @patch("aira.assistant.launch_app", return_value="Launch request sent for Notepad.")
    @patch("aira.assistant.discover_apps", return_value=[AppEntry("Notepad", "notepad.exe")])
    def test_app_launch_is_recorded_as_a_registered_tool_task(self, _apps, _launch):
        assistant = Assistant(Settings(), self.db)
        self.assertIn("Launch request sent", assistant.ask("open Notepad"))
        _summary, _status, detail, _created = self.db.tasks(1)[0]
        self.assertIn("apps.launch", detail)

    def test_task_audit_does_not_copy_raw_search_phrase(self):
        assistant = Assistant(Settings(approved_roots=[str(self.root)]), self.db)
        assistant.ask("find private research phrase")
        summary, _status, detail, _created = self.db.tasks(1)[0]
        self.assertNotIn("private research phrase", summary)
        self.assertNotIn("private research phrase", detail)

    def test_remember_request_saves_reviewable_preference(self):
        assistant = Assistant(Settings(), self.db)
        answer = assistant.ask("remember that I prefer concise explanations")
        self.assertIn("saved that preference locally", answer)
        self.assertEqual(self.db.preferences()[0][1], "I prefer concise explanations")


if __name__ == "__main__":
    unittest.main()
