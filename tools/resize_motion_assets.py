"""Make the 600px motion assets (v3.9.69).

The mascot is shown at most ~200dp, about 600px on a 3x phone, so the
780x779 masters are downscaled to 600x599 at the same lossy quality.
Frame count and every frame duration are kept, so the duration tables in
MascotService.kt stay valid. The app scales by the drawable's intrinsic
size (applyLayerMatrix), so no geometry changes are needed.

usage: python3 -m tools.resize_motion_assets <in_dir> <out_dir>
"""
import json
import os
from pathlib import Path
import sys

from PIL import Image

from tools.motion_pack import MANIFEST, expected_filenames, fix_typing

WIDTH, HEIGHT = 600, 599
QUALITY = 80


def frames_of(path):
    im = Image.open(path)
    frames, durations = [], []
    for i in range(getattr(im, "n_frames", 1)):
        im.seek(i)
        frames.append(im.convert("RGBA").copy())
        durations.append(im.info.get("duration", 0))
    return im.size, frames, durations


def main(src, dst):
    os.makedirs(dst, exist_ok=True)
    names = sorted(os.listdir(src))
    manifest = json.loads(MANIFEST.read_text(encoding="utf-8"))
    if set(names) != expected_filenames(manifest):
        raise ValueError("master archive must contain the 72 canonical filenames only")
    before = after = 0
    for name in names:
        path = os.path.join(src, name)
        size, frames, durations = frames_of(path)
        assert size == (780, 779), (name, size)
        small = [f.resize((WIDTH, HEIGHT), Image.LANCZOS) for f in frames]
        out = os.path.join(dst, name)
        if name.endswith(".png"):
            assert len(small) == 1
            small[0].save(out, optimize=True)
        else:
            small[0].save(out, save_all=True, append_images=small[1:], duration=durations,
                          loop=0, quality=QUALITY, method=4, lossless=False)
            _, check, check_durations = frames_of(out)
            assert len(check) == len(frames) and check_durations == durations, name
        before += os.path.getsize(path)
        after += os.path.getsize(out)
        print(f"{name}: {len(frames)} frames, {sum(durations)} ms, "
              f"{os.path.getsize(path):,} -> {os.path.getsize(out):,}")
    print(f"total {before:,} -> {after:,} bytes")
    fix_typing(Path(dst))


if __name__ == "__main__":
    main(sys.argv[1], sys.argv[2])
