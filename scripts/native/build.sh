#!/bin/bash
# Build the arm64 player from source, outside the Android build.
set -euo pipefail
cd "$(dirname "$0")/../.."
src=$PWD/scripts/native
work=$PWD/build/native
mkdir -p "$work/sources"
fetch() {
    if [[ ! -f "$2" ]]; then
        curl --fail --location --proto '=https' --retry 3 "$3" -o "$2.part"
        echo "$1  $2.part" | sha256sum -c -
        mv "$2.part" "$2"
    fi
    echo "$1  $2" | sha256sum -c -
}
fetch 4abbbcdc842f3d4879206e9695d52709603e52dd68d3c1fff04b3b5e7a308ecf "$work/ndk.zip" https://dl.google.com/android/repository/android-ndk-r29-linux.zip
if [[ ! -d "$work/android-ndk-r29" ]]; then
    unzip -q "$work/ndk.zip" -d "$work/ndk.tmp"
    mv "$work/ndk.tmp/android-ndk-r29" "$work/"
fi
while read -r hash name url; do
    fetch "$hash" "$work/sources/$name" "$url"
done < "$src/sources.lock"
cd "$work"
key=$(cat "$src"/{Dockerfile,sources.lock,compile.sh} | sha256sum | cut -d' ' -f1)
if [[ -d tree && $(cat build-key 2>/dev/null || true) != "$key" ]]; then
    echo 'Build inputs changed. Move build/native/tree aside before rebuilding.' >&2
    exit 1
fi
echo "$key" >build-key
docker build -t finema-builder - < "$src/Dockerfile"
docker run --rm --user "$(id -u):$(id -g)" --network none -e HOME=/work -e cores="${cores:-8}" \
    -v "$work:/work" -v "$src:/recipe:ro" finema-builder bash /recipe/compile.sh
