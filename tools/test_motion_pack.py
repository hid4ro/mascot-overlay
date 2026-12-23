import io
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from zipfile import ZIP_DEFLATED, ZipFile

from PIL import Image

from tools.motion_pack import (
    TYPING, UNNORMALIZED_TYPING, bounds_ok, expected_filenames, load_bounds,
    measure_bounds, stored_entry,
)


class MotionPackTest(unittest.TestCase):
    def test_bounds_include_every_frame_and_ignore_alpha_ten(self):
        images = [
            Image.new("RGBA", (20, 20), (0, 0, 0, 0)),
            Image.new("RGBA", (20, 20), (0, 0, 0, 0)),
        ]
        images[0].putpixel((3, 7), (10, 20, 30, 255))
        images[0].putpixel((0, 0), (10, 20, 30, 10))
        images[1].putpixel((16, 12), (10, 20, 30, 255))
        images[1].putpixel((19, 19), (10, 20, 30, 10))
        data = io.BytesIO()
        images[0].save(data, "WEBP", save_all=True, append_images=images[1:],
                       duration=[41, 42], lossless=True)
        self.assertEqual(measure_bounds(data, (20, 20)), (0.15, 0.35, 0.85, 0.65))

    def test_pre_fix_typing_fails_the_real_bounds(self):
        normal = load_bounds()[Path(TYPING).stem]
        self.assertFalse(bounds_ok(UNNORMALIZED_TYPING, normal))
        self.assertTrue(bounds_ok((0.219, 0.026, 0.780, 0.901), normal))
        self.assertTrue(bounds_ok((0.23, 0.10, 0.78, 0.90), (0.22, 0.10, 0.78, 0.90)))

    def test_range_download_needs_a_stored_entry(self):
        with TemporaryDirectory() as temp:
            path = Path(temp) / "pack.zip"
            with ZipFile(path, "w", compression=ZIP_DEFLATED) as archive:
                archive.writestr(TYPING, b"typing")
            with ZipFile(path) as archive:
                with self.assertRaisesRegex(ValueError, "ZIP entry must be stored"):
                    stored_entry(path, archive.getinfo(TYPING))

    def test_pack_manifest_rejects_a_typing_backup_filename(self):
        files = [{"name": f"anim_{index}", "file": f"anim_{index}.webp"} for index in range(59)]
        files.append({"name": "anim_browser_typing", "file": TYPING + ".orig"})
        with self.assertRaisesRegex(ValueError, "unexpected motion filename"):
            expected_filenames({"files": files})


if __name__ == "__main__":
    unittest.main()
