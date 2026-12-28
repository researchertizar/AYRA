import os
import sys
import types
import unittest
from pathlib import Path
from unittest.mock import patch

from aira.ocr import _find_tesseract, ocr_document


class FakePage:
    def __init__(self, text):
        self.text = text
        self.ocr_calls = []

    def get_text(self, kind, textpage=None):
        return textpage if textpage is not None else self.text

    def get_textpage_ocr(self, **kwargs):
        self.ocr_calls.append(kwargs)
        return "recognized scan text"


class OcrTests(unittest.TestCase):
    def test_reports_missing_tesseract_without_crashing(self):
        fake_fitz = types.SimpleNamespace(open=lambda _path: [FakePage("")])
        with patch.dict(sys.modules, {"fitz": fake_fitz}), patch("aira.ocr._find_tesseract", return_value=None):
            result = ocr_document(Path("scan.pdf"))
        self.assertIn("Tesseract is not installed", result["warnings"][0])
        self.assertEqual(result["text"], "")

    def test_ocr_only_pages_without_text_and_reports_page_numbers(self):
        pages = [FakePage("digital page"), FakePage("")]
        fake_fitz = types.SimpleNamespace(open=lambda _path: pages)
        progress = []
        with patch.dict(sys.modules, {"fitz": fake_fitz}), patch("aira.ocr._find_tesseract", return_value="C:/tesseract.exe"):
            result = ocr_document(Path("scan.pdf"), languages="eng", progress=lambda current, total: progress.append((current, total)))
        self.assertIn("[Page 1]\ndigital page", result["text"])
        self.assertIn("[Page 2]\nrecognized scan text", result["text"])
        self.assertEqual(result["ocr_pages"], [2])
        self.assertEqual(pages[1].ocr_calls[0]["language"], "eng")
        self.assertEqual(progress, [(1, 2), (2, 2)])

    def test_rejects_non_english_language(self):
        with (
            patch("aira.ocr._find_tesseract", return_value="C:/tesseract.exe"),
            self.assertRaises(ValueError),
        ):
            ocr_document(Path("scan.pdf"), languages="mal")

    def test_stops_between_pages_when_cancelled(self):
        pages = [FakePage("page one"), FakePage("page two")]
        fake_fitz = types.SimpleNamespace(open=lambda _path: pages)
        with patch.dict(sys.modules, {"fitz": fake_fitz}):
            result = ocr_document(Path("digital.pdf"), cancelled=lambda: True)
        self.assertTrue(result["cancelled"])
        self.assertEqual(result["text"], "")

    def test_finds_standard_windows_install_without_changing_machine_path(self):
        before = os.environ.get("PATH")
        original_path = "base-path"
        with patch.dict("os.environ", {"PATH": original_path, "ProgramFiles": "C:/Program Files"}), \
             patch("aira.ocr.shutil.which", return_value=None), \
             patch("aira.ocr.Path.is_file", return_value=True):
            found = _find_tesseract()
            self.assertEqual(found, r"C:\Program Files\Tesseract-OCR\tesseract.exe")
            self.assertIn("Tesseract-OCR", __import__("os").environ["PATH"])
        self.assertEqual(os.environ.get("PATH"), before)


if __name__ == "__main__":
    unittest.main()
