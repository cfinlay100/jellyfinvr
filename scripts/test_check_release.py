import unittest
from io import BytesIO
from zipfile import ZipFile

from check_release import check_manifest, inventory


class ReleaseTest(unittest.TestCase):
    def test_rejects_wrong_launcher_and_debug_build(self):
        release = """package: name='dev.jellyfinvr'
launchable-activity: name='dev.jellyfinvr.QuestActivity'
application: label='Finema' icon='res/E4.xml'
native-code: 'arm64-v8a'"""
        check_manifest(release)
        for bad in [release.replace("QuestActivity", "Main"), release + "\napplication-debuggable"]:
            with self.assertRaises(ValueError):
                check_manifest(bad)

    def test_inventory_rejects_missing_player(self):
        data = BytesIO()
        with ZipFile(data, "w") as archive:
            archive.writestr("lib/arm64-v8a/libMetaSpatialSDK.so", b"test")
        with self.assertRaisesRegex(ValueError, "libmpv"):
            inventory(data)

    def test_inventory_refuses_old_player_even_with_valid_library_names(self):
        for flag in (b"--enable-gpl", b"--enable-nonfree"):
            with self.subTest(flag=flag):
                data = BytesIO()
                with ZipFile(data, "w") as archive:
                    for name in ("mpv", "avcodec", "MetaSpatialSDK", "openxr_loader"):
                        archive.writestr(f"lib/arm64-v8a/lib{name}.so", flag if name == "avcodec" else b"ok")
                with self.assertRaisesRegex(ValueError, "Restricted native build flag"):
                    inventory(data)

