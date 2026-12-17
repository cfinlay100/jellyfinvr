"""Collect the player's corresponding source: pinned archives, build recipe, configurations and licences.

Attach build/native/player-review.zip to each GitHub release that ships an APK.
"""
import hashlib
from pathlib import Path
import zipfile

RECIPE = Path(__file__).resolve().parent
WORK = RECIPE.parents[1] / "build/native"
TREE = WORK / "tree"
DEPS = TREE / "buildscripts/deps"


def main():
    with zipfile.ZipFile(WORK / "player-review.zip", "w") as archive:
        for row in (RECIPE / "sources.lock").read_text().splitlines():
            digest, name, _ = row.split()
            source = WORK / "sources" / name
            if hashlib.sha256(source.read_bytes()).hexdigest() != digest:
                raise ValueError(name)
            archive.write(source, "build/native/sources/" + name)
        for file in RECIPE.iterdir():
            if file.is_file():
                archive.write(file, "scripts/native/" + file.name)
        archive.write(TREE / "LICENSE", "licenses/binding/LICENSE")
        for name in (
            "mpv/Copyright", "mpv/LICENSE.LGPL", "ffmpeg/LICENSE.md", "ffmpeg/COPYING.LGPLv2.1",
            "libxml2/Copyright", "dav1d/COPYING", "freetype2/LICENSE.TXT", "freetype2/docs/FTL.TXT",
            "fribidi/COPYING", "harfbuzz/COPYING", "unibreak/LICENCE", "libass/COPYING",
            "libplacebo/LICENSE", "libplacebo/3rdparty/glad/LICENSE",
            "libplacebo/3rdparty/fast_float/LICENSE-MIT",
        ):
            archive.write(DEPS / name, "licenses/" + name)
        for name in ("mpv", "ffmpeg"):
            archive.write(DEPS / name / "_build-arm64/config.h", "config/" + name + ".h")
        archive.write(DEPS / "ffmpeg/_build-arm64/config_components.h", "config/components.h")
        archive.write(WORK / "android-ndk-r29/NOTICE", "licenses/ndk/NOTICE")


if __name__ == "__main__":
    main()
