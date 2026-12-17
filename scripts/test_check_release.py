import unittest
from io import BytesIO
from zipfile import ZipFile

from check_release import check_manifest, inventory


class ReleaseTest(unittest.TestCase):
    def test_rejects_wrong_launcher_and_debug_build(self):
        release = """package: name='dev.jellyfinvr'
launchable-activity: name='dev.jellyfinvr.QuestActivity'
application: label='JellyfinVR' icon='res/E4.xml'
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
