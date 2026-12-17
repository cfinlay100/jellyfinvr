"""Check the local unsigned Quest candidate and inventory its native binaries."""
import hashlib
import os
from pathlib import Path
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "app/build/outputs/apk/release/app-release-unsigned.apk"


def check_manifest(badging):
    required = (
        "package: name='dev.jellyfinvr'",
        "launchable-activity: name='dev.jellyfinvr.QuestActivity'",
        "application: label='Finema' icon='res/",
        "native-code: 'arm64-v8a'",
    )
    for marker in required:
        if marker not in badging:
            raise ValueError(f"Missing {marker}")
    if "application-debuggable" in badging or "instrumentation:" in badging:
        raise ValueError("Test or debuggable build")


def inventory(apk):
    with zipfile.ZipFile(apk) as archive:
        bad = archive.testzip()
        if bad:
            raise ValueError(f"Invalid archive member {bad}")
        files = sorted(name for name in archive.namelist() if name.endswith(".so"))
        for lib in ("libmpv.so", "libavcodec.so", "libMetaSpatialSDK.so", "libopenxr_loader.so"):
            if "lib/arm64-v8a/" + lib not in files:
                raise ValueError(f"Missing {lib}")
        rows = []
        for name in files:
            data = archive.read(name)
            if b"--enable-gpl" in data or b"--enable-nonfree" in data:
                raise ValueError(f"Restricted native build flag in {name}. Rebuild with -PsourcePlayer=true")
            rows.append(f"{hashlib.sha256(data).hexdigest()}  {name}")
        return rows



def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    build_tools = sdk / "build-tools/35.0.0"
    badging = subprocess.check_output([build_tools / "aapt", "dump", "badging", APK], text=True)
    check_manifest(badging)
    subprocess.run([build_tools / "zipalign", "-c", "4", APK], check=True)
    rows = inventory(APK)
    out = ROOT / "build/release"
    out.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(APK.read_bytes()).hexdigest()
    (out / "inventory.sha256").write_text("\n".join([f"{digest}  {APK.name}", *rows]) + "\n")
    print(badging.splitlines()[0])
    print(f"{len(rows)} native binaries. Inventory at {out}/inventory.sha256")
    print("Unsigned local build. Redistribution clearance and release signing still required.")


if __name__ == "__main__":
    main()
