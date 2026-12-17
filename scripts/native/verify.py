"""Check the source-built arm64 player and the exact binaries delivered in an APK."""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[2]
WORK = ROOT / "build/native"
LIBS = WORK / "out/jniLibs/arm64-v8a"
DEPS = WORK / "tree/buildscripts/deps"
FFMPEG = DEPS / "ffmpeg/_build-arm64"


def verify(apk):
    config = (FFMPEG / "config.h").read_text()
    components = (FFMPEG / "config_components.h").read_text()
    mpv = (DEPS / "mpv/_build-arm64/config.h").read_text()
    for line in ("CONFIG_GPL 0", "CONFIG_NONFREE 0", "CONFIG_VERSION3 0",
                 'FFMPEG_LICENSE "LGPL version 2.1 or later"'):
        if f"#define {line}\n" not in config:
            raise ValueError(line)
    for feature in ("H264", "HEVC", "VP9", "AV1", "LIBDAV1D", "H264_MEDIACODEC",
                    "HEVC_MEDIACODEC", "TRUEHD", "DCA", "AC3", "EAC3", "PGSSUB"):
        if f"#define CONFIG_{feature}_DECODER 1\n" not in components:
            raise ValueError(f"Missing {feature} decoder")
    for line in ("HAVE_GPL 0", "HAVE_ANDROID_MEDIA_NDK 1", "HAVE_EGL_ANDROID 1",
                 "HAVE_AUDIOTRACK 1", "HAVE_LIBASS 1"):
        if f"#define {line}\n" not in mpv:
            raise ValueError(line)
    expected = {"lib" + name + ".so" for name in
                "mpv player avutil avcodec avformat avdevice avfilter swscale swresample xml2 c++_shared".split()}
    if {file.name for file in LIBS.glob("*.so")} != expected:
        raise ValueError("Unexpected native player inventory")
    with zipfile.ZipFile(apk) as archive:
        prefix = "lib/arm64-v8a/"
        packaged = {n[len(prefix):] for n in archive.namelist() if n.startswith(prefix)}
        for name in sorted(expected):
            data = archive.read(prefix + name)
            if data != (LIBS / name).read_bytes():
                raise ValueError(f"{name} differs from source build")
            if b'--enable-gpl' in data or b'--enable-nonfree' in data:
                raise ValueError(f"Restricted build flag in {name}")
            dynamic = subprocess.check_output(["readelf", "-d", LIBS / name], text=True)
            for lib in re.findall(r"NEEDED.*?\[(.*?)\]", dynamic):
                if lib not in packaged and lib not in {
                    "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
                    "libEGL.so", "libGLESv2.so", "libGLESv3.so", "libOpenSLES.so",
                    "libmediandk.so", "libz.so", "libjnigraphics.so", "libaaudio.so",
                }:
                    raise ValueError(f"Unknown dependency of {name}: {lib}")
            print(hashlib.sha256(data).hexdigest(), name)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("apk", type=Path)
    verify(parser.parse_args().apk)
