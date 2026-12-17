"""Check the local Quest candidate, its signature and its native binaries."""
import hashlib
import os
from pathlib import Path
import subprocess
import zipfile

ROOT = Path(__file__).resolve().parents[1]
OUTPUT = ROOT / "app/build/outputs/apk/release"
# Every store update must carry this certificate.
RELEASE_CERT = "fd42d46c0351cfb085747bb40a1356c700c17390246fd8ea10b8916a88715873"


def check_manifest(badging):
    required = (
        "package: name='dev.jellyfinvr'",
        "launchable-activity: name='dev.jellyfinvr.QuestActivity'",
        "application: label='Finema' icon='res/",
        "native-code: 'arm64-v8a'",
        # Meta's upload validator rejects builds without these.
        "uses-gl-es: '0x30000'",
        "uses-feature: name='android.hardware.vulkan.version'",
        "uses-implied-feature: name='android.hardware.screen.landscape'",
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
        if "assets/licenses.txt" not in archive.namelist():
            raise ValueError("Missing open-source notices")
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


def check_notices(apk, badging):
    """The bundled notices must link to the source release for this exact version."""
    version = badging.split("versionName='", 1)[1].split("'", 1)[0]
    with zipfile.ZipFile(apk) as archive:
        text = archive.read("assets/licenses.txt").decode()
    if f"/releases/tag/v{version}\n" not in text:
        raise ValueError(f"Notices do not link to the v{version} source release. Run scripts/native/notices.py")


def signer(certs):
    """Check both signature schemes and the release certificate. Return its digest."""
    if "CN=Android Debug" in certs:
        raise ValueError("Signed with the debug key")
    for scheme in ("v1 scheme (JAR signing)", "v2 scheme (APK Signature Scheme v2)"):
        if f"Verified using {scheme}: true" not in certs:
            raise ValueError(f"Missing {scheme.split()[0]} signature")
    digests = {line.rsplit(":", 1)[1].strip() for line in certs.splitlines() if "certificate SHA-256 digest:" in line}
    if digests != {RELEASE_CERT}:
        raise ValueError(f"Not the release certificate: {sorted(digests) or 'none'}")
    return RELEASE_CERT


def main():
    sdk = Path(os.environ["ANDROID_HOME"])
    build_tools = sdk / "build-tools/35.0.0"
    signed = OUTPUT / "app-release.apk"
    # Check whichever variant Gradle wrote last, so a stale signed APK is never reported.
    built = [f for f in (signed, OUTPUT / "app-release-unsigned.apk") if f.is_file()]
    if not built:
        raise SystemExit("No release APK. Run :app:assembleRelease first")
    APK = max(built, key=lambda f: f.stat().st_mtime)
    badging = subprocess.check_output([build_tools / "aapt", "dump", "badging", APK], text=True)
    check_manifest(badging)
    subprocess.run([build_tools / "zipalign", "-c", "4", APK], check=True)
    rows = inventory(APK)
    check_notices(APK, badging)
    out = ROOT / "build/release"
    out.mkdir(parents=True, exist_ok=True)
    digest = hashlib.sha256(APK.read_bytes()).hexdigest()
    (out / "inventory.sha256").write_text("\n".join([f"{digest}  {APK.name}", *rows]) + "\n")
    print(badging.splitlines()[0])
    print(f"{len(rows)} native binaries. Inventory at {out}/inventory.sha256")
    if APK == signed:
        env = dict(os.environ)
        if "JAVA_HOME" in env:
            env["PATH"] = f"{Path(env['JAVA_HOME']) / 'bin'}:{env['PATH']}"
        # A minimum below 24 makes apksigner check the v1 signature too.
        certs = subprocess.check_output([build_tools / "apksigner", "verify", "--verbose", "--print-certs",
                                         "--min-sdk-version", "23", APK], text=True, env=env)
        print(f"Signed. Certificate SHA-256 {signer(certs)}")
    else:
        print("Unsigned local build. Release signing key not configured.")


if __name__ == "__main__":
    main()
