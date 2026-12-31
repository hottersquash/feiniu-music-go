from pathlib import Path
import tempfile
import unittest
from release import check_history, code, metadata, notes


class Releases(unittest.TestCase):
    def test_versions(self):
        self.assertEqual(code("v0.1.1"), 101)
        self.assertEqual(code("v12.34.56"), 123456)
        for tag in ["v1.0", "v01.0.1", "v0.0.1", "1.2.3", "v1.0.0-rc", "v0.100.1", "v1.2.100", "v210000.0.1"]:
            with self.assertRaises(ValueError):
                code(tag)

    def test_history(self):
        old = dict(tag_name="v0.1.0", draft=False, prerelease=False)
        check_history("v0.1.1", [old, dict(old, tag_name="v2.0.0", prerelease=True)])
        for row in [dict(old, tag_name="v0.1.1"), dict(old, tag_name="v0.1.1", draft=True),
                    dict(old, tag_name="v1.0.0")]:
            with self.assertRaises(ValueError):
                check_history("v0.1.1", [row])

    def test_changelog_and_final_bytes(self):
        tag = "v0.1.1"
        section = "## 0.1.1\n\n- a\n- b\n"
        self.assertEqual(["a", "b"], notes(tag, section + "## 0.1.0\n- c"))
        for content in ["", section * 2, "## 0.1.1\n", "## 0.1.1\nno bullets"]:
            with self.assertRaises(ValueError):
                notes(tag, content)
        with tempfile.TemporaryDirectory() as temp:
            apk = Path(temp) / "FeiniuMusicGo-0.1.1.apk"
            apk.write_bytes(b"abc")
            item = metadata(apk, tag, ["a", "b"])
            self.assertEqual(3, item["fileSize"])
            self.assertEqual("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", item["sha256"])
