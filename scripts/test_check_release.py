import unittest
from io import BytesIO
from zipfile import ZipFile

from check_release import check_manifest, check_notices, inventory, signer, RELEASE_CERT


class ReleaseTest(unittest.TestCase):
    def test_rejects_wrong_launcher_and_debug_build(self):
        release = """package: name='dev.jellyfinvr'
launchable-activity: name='dev.jellyfinvr.QuestActivity'
application: label='Finema' icon='res/E4.xml'
native-code: 'arm64-v8a'
uses-gl-es: '0x30000'
uses-feature: name='android.hardware.vulkan.version' version='4198400'
uses-implied-feature: name='android.hardware.screen.landscape' reason='landscape'"""
        check_manifest(release)
        for bad in [release.replace("QuestActivity", "Main"), release + "\napplication-debuggable",
                    release.replace("vulkan", "vk")]:
            with self.assertRaises(ValueError):
                check_manifest(bad)

    def test_inventory_rejects_missing_player(self):
        data = BytesIO()
        with ZipFile(data, "w") as archive:
            archive.writestr("lib/arm64-v8a/libMetaSpatialSDK.so", b"test")
        with self.assertRaisesRegex(ValueError, "notices"):
            inventory(data)
        with ZipFile(data, "a") as archive:
            archive.writestr("assets/licenses.txt", b"notices")
        with self.assertRaisesRegex(ValueError, "libmpv"):
            inventory(data)

    def test_inventory_refuses_old_player_even_with_valid_library_names(self):
        for flag in (b"--enable-gpl", b"--enable-nonfree"):
            with self.subTest(flag=flag):
                data = BytesIO()
                with ZipFile(data, "w") as archive:
                    archive.writestr("assets/licenses.txt", b"notices")
                    for name in ("mpv", "avcodec", "MetaSpatialSDK", "openxr_loader"):
                        archive.writestr(f"lib/arm64-v8a/lib{name}.so", flag if name == "avcodec" else b"ok")
                with self.assertRaisesRegex(ValueError, "Restricted native build flag"):
                    inventory(data)

    def test_signer_requires_release_key_and_both_schemes(self):
        good = ("Verified using v1 scheme (JAR signing): true\n"
                "Verified using v2 scheme (APK Signature Scheme v2): true\n"
                "Signer #1 certificate DN: CN=Finema, O=Finema\n"
                f"Signer #1 certificate SHA-256 digest: {RELEASE_CERT}\n")
        self.assertEqual(signer(good), RELEASE_CERT)
        cases = {
            "debug": good.replace("CN=Finema, O=Finema", "C=US, O=Android, CN=Android Debug"),
            "v1": good.replace("JAR signing): true", "JAR signing): false"),
            "Not the release": good.replace(RELEASE_CERT, "ab12"),
        }
        for message, certs in cases.items():
            with self.subTest(message), self.assertRaisesRegex(ValueError, message):
                signer(certs)

    def test_notices_must_link_to_this_version(self):
        data = BytesIO()
        with ZipFile(data, "w") as archive:
            archive.writestr("assets/licenses.txt", "https://example/releases/tag/v1.0\n")
        check_notices(data, "package: versionName='1.0' x")
        with self.assertRaisesRegex(ValueError, "v1.1"):
            check_notices(data, "package: versionName='1.1' x")
