"""Verify offline wake-word assets and the runtime download policy."""
import hashlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest import mock

from build_native import NativeBuildError, ROOT, fetch
from fetch_sherpa import SHERPA


class SherpaTests(unittest.TestCase):
    def test_sherpa_cannot_use_an_unverified_download(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            with mock.patch("urllib.request.urlopen", return_value=io.BytesIO(b"wrong AAR")) as open_url:
                with self.assertRaisesRegex(NativeBuildError, "SHA-256"):
                    fetch(SHERPA, root)
                self.assertEqual(open_url.call_args.args[0].full_url, SHERPA.url)
            self.assertFalse((root / SHERPA.file).exists())
            with mock.patch("urllib.request.urlopen") as open_url:
                with self.assertRaisesRegex(NativeBuildError, "--offline"):
                    fetch(SHERPA, root, offline=True)
                open_url.assert_not_called()

    def test_model_matches_gigaspeech_zipformer_3_3m_2024_01_01(self):
        # From k2-fsa/sherpa-onnx, tag kws-models. Only filenames were shortened.
        folder = ROOT / "app/src/main/assets/kws"
        # SHA-256 and relative path, in checksum file order.
        expected = [
            ("f61ebd3eed3773a44d088d53dfae92dbb6aec4839f4dcaee2d402414741663a3", "decoder.onnx"),
            ("1e721676515bcd42a186979733981213c66c80db680e1cc582dfedf3be76e678", "encoder.int8.onnx"),
            ("eae9da0c7e1e6c6a3f4cc42d167899c388f6c6701b94cb96320e4f55df79624c", "joiner.int8.onnx"),
            ("fd2ded4050a55d2b1578870ba8697d02371980217806b7558bd0a5cc60f3ba53", "tokens.txt"),
        ]
        for digest, name in expected:
            contents = (folder / name).read_bytes()
            if name == "tokens.txt":
                contents = contents.replace(b"\r\n", b"\n")
            self.assertEqual(hashlib.sha256(contents).hexdigest(), digest, name)

    def test_eddy_keywords_use_model_vocabulary(self):
        folder = ROOT / "app/src/main/assets/kws"
        tokens = (folder / "tokens.txt").read_text(encoding="utf-8").splitlines()
        vocabulary = {line.split()[0] for line in tokens}
        keywords = (folder / "keywords.txt").read_text(encoding="utf-8").splitlines()
        self.assertTrue(keywords)
        for line in keywords:
            *pieces, phrase = line.split()
            self.assertTrue(phrase.startswith("@"))
            self.assertTrue(pieces)
            self.assertEqual(set(pieces) - vocabulary, set(), line)
