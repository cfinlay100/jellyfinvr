"""Write the open-source notices shown in Finema from the licence files of the source build.

Run after scripts/native/build.sh. The output is committed so app builds do not need the native tree.
"""
from pathlib import Path
import re

ROOT = Path(__file__).resolve().parents[2]
DEPS = ROOT / "build/native/tree/buildscripts/deps"
OUT = ROOT / "app/src/main/assets/licenses.txt"
VERSION = re.search(r'versionName = "([^"]+)"', (ROOT / "app/build.gradle.kts").read_text())[1]
SOURCE = f"https://github.com/cfinlay100/jellyfinvr/releases/tag/v{VERSION}"
APACHE = Path("/usr/share/common-licenses/Apache-2.0")

HEADER = f"""Finema open-source notices

Finema is an independent VR client for Jellyfin. It is not affiliated with the Jellyfin project or Meta.

Finema includes the libraries below. The video player libraries are licensed under the GNU Lesser General \
Public License version 2.1 or later and are shipped as separate shared libraries, so you may replace them \
with your own builds. For at least three years from the last distribution of this version, the complete \
corresponding source code, the exact build scripts and these licence texts are available at the link below, \
or on request through the project's issue tracker at https://github.com/cfinlay100/jellyfinvr/issues

{SOURCE}

You may modify the parts of Finema that use these libraries for your own use, and reverse engineer them to \
debug such modifications, as section 6 of the LGPL 2.1 permits.

Video player (LGPL 2.1 or later; full text below)
- FFmpeg 8.0.4, built without GPL, nonfree or version 3 components. Copyright the FFmpeg developers.
- mpv 0.41.0, built with -Dgpl=false. Copyright the mpv developers.
- FriBidi 1.0.16. Copyright the FriBidi authors.
- libplacebo 7.351.0. Copyright Niklas Haas and contributors.

Video player (permissive licences; texts below)
- mpv-android binding (MIT). dav1d 1.5.2 (BSD 2-clause). libass 0.17.4 (ISC).
- HarfBuzz 12.2.0 (Old MIT). libunibreak 6.1 (zlib). libxml2 2.13.9 (MIT).
- FreeType 2.14.1 (FreeType License). Portions of this software are copyright © 2025 The FreeType Project \
(www.freetype.org). All rights reserved.
- glad 2.0.8 and fast_float 8.0.2 (MIT), used by libplacebo.

Apache License 2.0 (text below)
- AndroidX and Media3 (The Android Open Source Project). Guava (Google). OkHttp and Okio (Square).
- Kotlin standard library, kotlinx.coroutines and kotlinx.serialization (JetBrains).
- OpenXR loader (The Khronos Group). Droid Sans Fallback font (Google).
- LLVM libc++ (Apache 2.0 with LLVM exceptions).

Other
- OkHttp bundles the Public Suffix List (Mozilla Public License 2.0), source at https://publicsuffix.org/list/ \
and licence at https://mozilla.org/MPL/2.0/
- Roboto font subset (Apache 2.0). JetBrains annotations (Apache 2.0). zlib 1.3.1 (zlib licence), Copyright Jean-loup Gailly and Mark Adler.
- Meta Spatial SDK 0.15.0, used under the Meta Platform Technologies SDK License Agreement.
"""

LICENCES = [
    ("GNU Lesser General Public License 2.1 (FFmpeg, mpv, FriBidi, libplacebo)", "ffmpeg/COPYING.LGPLv2.1"),
    ("FFmpeg licence summary", "ffmpeg/LICENSE.md"),
    ("mpv copyright", "mpv/Copyright"),
    ("mpv-android binding", None),
    ("dav1d", "dav1d/COPYING"),
    ("libass", "libass/COPYING"),
    ("HarfBuzz", "harfbuzz/COPYING"),
    ("libunibreak", "unibreak/LICENCE"),
    ("libxml2", "libxml2/Copyright"),
    ("FreeType License", "freetype2/docs/FTL.TXT"),
    ("glad", "libplacebo/3rdparty/glad/LICENSE"),
    ("fast_float", "libplacebo/3rdparty/fast_float/LICENSE-MIT"),
]


def main():
    parts = [HEADER]
    for title, name in LICENCES:
        path = DEPS.parent.parent / "LICENSE" if name is None else DEPS / name
        parts.append(f"\n\n#### {title} ####\n\n{path.read_text(encoding='utf-8').strip()}\n")
    parts.append(f"\n\n#### Apache License 2.0 ####\n\n{APACHE.read_text(encoding='utf-8').strip()}\n")
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text("".join(parts), encoding="utf-8")
    print(f"Wrote {OUT} ({OUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
