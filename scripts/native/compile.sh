#!/bin/bash
# Runs without network access inside the build container.
set -euo pipefail
cd /work
extract() {
    mkdir -p "$2"
    tar xf "/work/sources/$1" -C "$2" --strip-components=1
}
if [[ ! -d tree ]]; then
    extract upstream staging
    b=staging/buildscripts
    for name in dav1d libxml2 ffmpeg freetype2 fribidi harfbuzz unibreak libass libplacebo mpv; do
        extract "$name" "$b/deps/$name"
    done
    for name in glad fast_float; do
        extract "$name" "$b/deps/libplacebo/3rdparty/$name"
    done
    mkdir -p "$b/sdk"
    ln -s /work/android-ndk-r29 "$b/sdk/android-ndk-r29"
    sed -i 's/--enable-{gpl,version3}/--disable-gpl --disable-nonfree --disable-version3/' "$b/scripts/ffmpeg.sh"
    sed -i 's/-Dlua=enabled/-Dlua=disabled -Dgpl=false -Degl-android=enabled -Dandroid-media-ndk=enabled/' "$b/scripts/mpv.sh"
    mv staging tree
fi
cd tree/buildscripts
sed -i '/^$0 clean/d' scripts/libxml2.sh
sed -i 's/mediacodec,mbedtls,/mediacodec,/' scripts/ffmpeg.sh
export cores=${cores:-8}
for target in dav1d libxml2 ffmpeg freetype2 fribidi harfbuzz unibreak libass libplacebo mpv; do
    if [[ ! -f ".built-$target" ]]; then
        ./buildall.sh --arch arm64 -n "$target"
        touch ".built-$target"
    fi
done
export PREFIX64=$PWD/prefix/arm64
cd ../app/src/main
/work/android-ndk-r29/ndk-build -j"$cores"
mkdir -p /work/out/{assets,java,jniLibs}
cp java/is/xyz/mpv/{MPV,MPVNode}.kt /work/out/java/
cp assets/subfont.ttf /work/out/assets/
cp -r libs/arm64-v8a /work/out/jniLibs/
