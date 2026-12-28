import tempfile
import unittest
from pathlib import Path

from aira.document_index import DocumentIndex


class DocumentIndexTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        base = Path(self.temp.name)
        self.root = base / "approved"
        self.root.mkdir()
        self.db = base / "index.sqlite3"

    def tearDown(self):
        self.temp.cleanup()

    def test_indexes_text_and_returns_source_reference(self):
        document = self.root / "chapter.md"
        document.write_text("Opening notes.\n\nAIRA local document search stores this distinctive passage.", encoding="utf-8")
        index = DocumentIndex(self.db, [str(self.root)])
        index.index_file(document)
        matches = index.search("distinctive passage")
        self.assertEqual(len(matches), 1)
        self.assertEqual(matches[0]["path"], str(document.resolve()))
        self.assertIn("distinctive", matches[0]["snippet"])
        self.assertIn("passage", matches[0]["snippet"])
        index.close()

    def test_rejects_documents_outside_approved_roots(self):
        outside = Path(self.temp.name) / "secret.txt"
        outside.write_text("private text", encoding="utf-8")
        index = DocumentIndex(self.db, [str(self.root)])
        with self.assertRaises(PermissionError):
            index.index_file(outside)
        index.close()

    def test_pdf_page_marker_is_preserved_as_citation(self):
        document = self.root / "fake.pdf"
        document.write_bytes(b"placeholder")
        index = DocumentIndex(self.db, [str(self.root)])
        index._insert_chunks(document, "[Page 4]\nThe indexed evidence appears on this page.")
        matches = index.search("indexed evidence")
        self.assertEqual(matches[0]["page"], 4)
        index.close()

    def test_revoking_a_root_removes_its_indexed_content(self):
        document = self.root / "private.md"
        document.write_text("secret indexed phrase", encoding="utf-8")
        index = DocumentIndex(self.db, [str(self.root)])
        index.index_file(document)
        self.assertTrue(index.search("secret phrase"))
        index.set_approved_roots([])
        self.assertEqual(index.search("secret phrase"), [])
        index.close()

    def test_rebuild_can_be_cancelled(self):
        (self.root / "one.txt").write_text("first indexed text", encoding="utf-8")
        index = DocumentIndex(self.db, [str(self.root)])
        result = index.rebuild(cancelled=lambda: True)
        self.assertTrue(result["cancelled"])
        self.assertEqual(result["chunks_indexed"], 0)
        index.close()


if __name__ == "__main__":
    unittest.main()
