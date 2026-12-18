"""Build or verify the stored ZIP used for per-motion HTTP Range downloads."""

import argparse
import hashlib
import io
import json
import math
from pathlib import Path
import re
import struct
from tempfile import TemporaryDirectory
from zipfile import ZIP_STORED, ZipFile, ZipInfo

from PIL import Image

from subtask_glowfix_normalize_typing import normalize_typing, read_durations

ROOT = Path(__file__).resolve().parents[1]
MANIFEST = ROOT / "app/app/src/main/assets/motion_pack.json"
SERVICE = ROOT / "app/app/src/main/java/jp/hiromu/myuchan/mascot/MascotService.kt"
CORE = {
    "mascot_still.png", "anim_idle_main.webp", "anim_drag_grab.webp",
    "anim_drag_move.webp", "anim_drag_release.webp", "anim_drag_release_tuck2_pre.webp",
    "anim_drag_release_tail7_pre.webp", "anim_drag_release_tuck2.webp",
    "anim_drag_release_tail7.webp", "anim_drag_release_flail6.webp",
    "anim_drag_release_take5_pre.webp", "anim_drag_release_jump4_pre.webp",
}
TYPING = "anim_browser_typing.webp"
UNNORMALIZED_TYPING = (0.183, 0.007, 0.815, 0.993)
TOLERANCE = 0.01
CANVAS = (600, 599)
ALPHA_MASK = [0 if alpha <= 10 else 255 for alpha in range(256)]


def load_bounds():
    text = SERVICE.read_text(encoding="utf-8")
    table = text.split("private val VISUAL_BOUNDS:", 1)[1].split(
        "private val ARTWORK_MOTION_BOUNDS", 1
    )[0]
    entries = re.findall(r"R\.drawable\.(\w+) to floatArrayOf\(([^)]+)\)", table)
    return {
        name: tuple(float(value.strip().removesuffix("f")) for value in values.split(","))
        for name, values in entries
    }


def measure_bounds(source, expected_size=CANVAS):
    with Image.open(source) as image:
        if image.size != expected_size:
            raise ValueError(f"canvas {image.size}, expected {expected_size}")
        left, top, right, bottom = image.width, image.height, 0, 0
        for index in range(image.n_frames):
            image.seek(index)
            alpha = image.convert("RGBA").getchannel("A")
            box = alpha.point(ALPHA_MASK).getbbox()
            if box:
                left, top = min(left, box[0]), min(top, box[1])
                right, bottom = max(right, box[2]), max(bottom, box[3])
        if right <= left or bottom <= top:
            raise ValueError("no nontransparent pixels")
        return left / image.width, top / image.height, right / image.width, bottom / image.height


def max_delta(actual, expected):
    return max(abs(a - b) for a, b in zip(actual, expected, strict=True))


def bounds_ok(actual, expected):
    gap = max_delta(actual, expected)
    return gap <= TOLERANCE or math.isclose(gap, TOLERANCE, abs_tol=1e-12, rel_tol=0)


def fix_typing(directory):
    path = directory / TYPING
    expected = load_bounds()[path.stem]
    actual = measure_bounds(path)
    if bounds_ok(actual, expected):
        print(f"{TYPING}: already normalized")
        return
    if not bounds_ok(actual, UNNORMALIZED_TYPING):
        raise ValueError(f"{TYPING}: unexpected source bounds {actual}, expected {expected}")
    before = read_durations(path)
    repaired = directory / "typing-normalized.tmp"
    try:
        normalize_typing(path, repaired)
        after = measure_bounds(repaired)
        if not bounds_ok(after, expected):
            raise ValueError(f"{TYPING}: normalized bounds {after}, expected {expected}")
        if read_durations(repaired) != before:
            raise ValueError(f"{TYPING}: frame durations changed")
        print(f"{TYPING}: {actual} -> {after}, max delta {max_delta(after, expected):.6f}")
        repaired.replace(path)
    finally:
        repaired.unlink(missing_ok=True)


def manifest_entries(manifest):
    files = manifest["files"]
    names = {row["file"] for row in files}
    if len(files) != 60 or len(names) != 60 or names & CORE:
        raise ValueError("expected 60 distinct downloadable motions outside the core")
    for row in files:
        name = row["name"]
        if not re.fullmatch(r"anim_[a-z0-9_]+", name) or row["file"] != name + ".webp":
            raise ValueError(f"unexpected motion filename: {row['file']}")
    if TYPING not in names:
        raise ValueError(f"missing {TYPING}")
    return files


def expected_filenames(manifest):
    return CORE | {row["file"] for row in manifest_entries(manifest)}


def file_sha256(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def stored_entry(path, info):
    if info.compress_type != ZIP_STORED or info.file_size != info.compress_size:
        raise ValueError(f"{info.filename}: ZIP entry must be stored without compression")
    with path.open("rb") as stream:
        stream.seek(info.header_offset)
        signature, filename_length, extra_length = struct.unpack("<4s22xHH", stream.read(30))
    if signature != b"PK\x03\x04":
        raise ValueError(f"{info.filename}: invalid ZIP local header")
    return info.header_offset + 30 + filename_length + extra_length


def verify(path, manifest, *, check_bounds=True):
    if path.stat().st_size != manifest["zipSize"] or file_sha256(path) != manifest["zipSha256"]:
        raise ValueError("ZIP size or SHA-256 differs from manifest")
    files = manifest_entries(manifest)
    expected_bounds = load_bounds() if check_bounds else {}
    mismatches = []
    maximum = 0.0
    with ZipFile(path) as archive:
        if len(archive.infolist()) != 72 or set(archive.namelist()) != expected_filenames(manifest):
            raise ValueError("expected the 72 canonical ZIP filenames")
        for name in CORE:
            stored_entry(path, archive.getinfo(name))
        for row in files:
            name, filename = row["name"], row["file"]
            info = archive.getinfo(filename)
            offset = stored_entry(path, info)
            data = archive.read(info)
            if (offset != row["offset"] or len(data) != row["size"] or
                    hashlib.sha256(data).hexdigest() != row["sha256"]):
                raise ValueError(f"{filename}: ZIP bytes or range differ from manifest")
            if check_bounds:
                if name not in expected_bounds:
                    mismatches.append(f"{filename}: VISUAL_BOUNDS entry missing")
                    continue
                actual = measure_bounds(io.BytesIO(data))
                expected = expected_bounds[name]
                error = max_delta(actual, expected)
                maximum = max(maximum, error)
                if not bounds_ok(actual, expected):
                    mismatches.append(f"{filename}: {actual} vs {expected}, max delta {error:.6f}")
                if filename == TYPING:
                    print(f"{filename}: {actual} vs {expected}, max delta {error:.6f}")
    if mismatches:
        raise ValueError("VISUAL_BOUNDS mismatches:\n" + "\n".join(mismatches))
    if check_bounds:
        print(f"Verified 60 motion bounds (alpha > 10, maximum delta {maximum:.6f})")
    print("Verified ZIP SHA-256 and 60 downloadable motion ranges")


def build(directory, destination, manifest_output, url, layout):
    names = expected_filenames(layout)
    if {path.name for path in directory.iterdir()} != names:
        raise ValueError("input must contain the 72 canonical filenames only")
    with ZipFile(destination, "x", compression=ZIP_STORED) as archive:
        for name in sorted(names):
            archive.writestr(ZipInfo(name), (directory / name).read_bytes())
    entries = []
    with ZipFile(destination) as archive:
        for row in manifest_entries(layout):
            info = archive.getinfo(row["file"])
            entries.append({
                "name": row["name"], "file": row["file"], "size": info.file_size,
                "sha256": file_sha256(directory / row["file"]),
                "offset": stored_entry(destination, info),
            })
    manifest = {
        "source": "GitHub pre-release (600x599 assets, stored zip, read per file with HTTP Range)",
        "url": url, "zipSize": destination.stat().st_size, "zipSha256": file_sha256(destination),
        "files": entries,
    }
    verify(destination, manifest)
    manifest_output.write_text(json.dumps(manifest, indent=1, ensure_ascii=False) + "\n", encoding="utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    commands = parser.add_subparsers(dest="command", required=True)
    check = commands.add_parser("verify")
    check.add_argument("archive", type=Path)
    check.add_argument("--manifest", type=Path, default=MANIFEST)
    for command in ("build", "repack"):
        build_parser = commands.add_parser(command)
        build_parser.add_argument("source", type=Path)
        build_parser.add_argument("archive", type=Path)
        build_parser.add_argument("output_manifest", type=Path)
        build_parser.add_argument("url")
        build_parser.add_argument("--manifest", type=Path, default=MANIFEST)
    args = parser.parse_args()
    layout = json.loads(args.manifest.read_text(encoding="utf-8"))
    if args.command == "verify":
        verify(args.archive, layout)
    elif args.command == "build":
        build(args.source, args.archive, args.output_manifest, args.url, layout)
    else:
        verify(args.source, layout, check_bounds=False)
        with TemporaryDirectory(dir=args.archive.parent) as temp:
            directory = Path(temp)
            with ZipFile(args.source) as archive:
                for name in expected_filenames(layout):
                    (directory / name).write_bytes(archive.read(name))
            fix_typing(directory)
            build(directory, args.archive, args.output_manifest, args.url, layout)


if __name__ == "__main__":
    main()
