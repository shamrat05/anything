#!/usr/bin/env python3
"""Local verifier regressions: no device, signing keys, or network."""
from pathlib import Path
import tempfile
import unittest
import xml.etree.ElementTree as ET

from release_manifest import (A, ANDROID_URI, BROWSER, BROWSER_AUDIO_SERVICE, BROWSER_PRIVATE, CORE, INSTALLER, INTERNET,
                              PUBLIC_PACKAGE, SMS, parse_aapt_manifest, release_version, verify_manifest)

VERSION = (PUBLIC_PACKAGE, '5', '1.0.3')


def fixture(edition, network, identity=VERSION):
    package, code, name = identity
    root = ET.Element('manifest', {'package': package, A+'versionCode': code, A+'versionName': name})
    ET.SubElement(root, 'uses-sdk', {A+'minSdkVersion': '26', A+'targetSdkVersion': '36'})
    expected = dict(CORE)
    if edition != 'play':
        expected[INSTALLER] = {}
    if edition == 'sms':
        expected[SMS] = {}
    if network:
        expected[INTERNET] = {}
    for name, attributes in expected.items():
        ET.SubElement(root, 'uses-permission', {A+'name': name, **attributes})
    app = ET.SubElement(root, 'application', {A+'usesCleartextTraffic': 'false'})
    if network:
        ET.SubElement(app, 'activity', {A+'name': BROWSER, A+'exported': 'false'})
    return root


class ReleaseManifestTests(unittest.TestCase):
    def test_edition_matrix_and_opt_in(self):
        for edition in ('standard', 'sms', 'play'):
            for browser in (False, True):
                root = fixture(edition, browser)
                self.assertEqual(INTERNET in verify_manifest(root, VERSION, edition, browser), browser)
                with self.assertRaisesRegex(SystemExit, 'permission change'):
                    verify_manifest(root, VERSION, edition, not browser)
        with self.assertRaisesRegex(SystemExit, 'permission change'):
            verify_manifest(fixture('sms', True), VERSION, 'standard', True)
        with self.assertRaisesRegex(SystemExit, 'permission change'):
            verify_manifest(fixture('standard', True), VERSION, 'play', True)

    def test_review_is_version_specific(self):
        newer = (PUBLIC_PACKAGE, '6', '1.0.4')
        with self.assertRaisesRegex(SystemExit, 'limited to explicitly reviewed'):
            verify_manifest(fixture('standard', True, newer), newer, 'standard', True)

    def test_hotfix_retains_the_reviewed_release_permissions(self):
        hotfix = (PUBLIC_PACKAGE, '7', '1.0.3')
        for edition in ('standard', 'sms', 'play'):
            self.assertEqual(verify_manifest(fixture(edition, True), VERSION, edition, True),
                             verify_manifest(fixture(edition, True, hotfix), hotfix, edition, True))

    def test_browser_transfer_permissions_are_exact_and_build_specific(self):
        candidate = (PUBLIC_PACKAGE, '8', '1.0.3')
        additions = {'android.permission.ACCESS_NETWORK_STATE', 'android.permission.WAKE_LOCK',
                     'android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK'}
        for edition in ('standard', 'sms', 'play'):
            with self.subTest(edition=edition):
                baseline = (PUBLIC_PACKAGE, '7', '1.0.3')
                old = fixture(edition, True, baseline)
                published = verify_manifest(old, baseline, edition, True)
                root = fixture(edition, True, candidate)
                with self.assertRaisesRegex(SystemExit, 'missing='):
                    verify_manifest(root, candidate, edition, True)
                for permission in sorted(additions):
                    ET.SubElement(root, 'uses-permission', {A+'name': permission})
                    ET.SubElement(old, 'uses-permission', {A+'name': permission})
                with self.assertRaisesRegex(SystemExit, 'added='):
                    verify_manifest(old, baseline, edition, True)
                with self.assertRaisesRegex(SystemExit, 'BrowserPrivateActivity must be present'):
                    verify_manifest(root, candidate, edition, True)
                private = ET.SubElement(root.find('application'), 'activity',
                                        {A+'name': BROWSER_PRIVATE, A+'exported': 'false'})
                private.set(A+'exported', 'true')
                with self.assertRaisesRegex(SystemExit, 'BrowserPrivateActivity must be present, unexported'):
                    verify_manifest(root, candidate, edition, True)
                private.set(A+'exported', 'false')
                intent_filter = ET.SubElement(private, 'intent-filter')
                with self.assertRaisesRegex(SystemExit, 'BrowserPrivateActivity must be present'):
                    verify_manifest(root, candidate, edition, True)
                private.remove(intent_filter)
                alias = ET.SubElement(root.find('application'), 'activity-alias',
                                      {A+'name': '.Exposed', A+'targetActivity': '.BrowserPrivateActivity'})
                with self.assertRaisesRegex(SystemExit, 'BrowserPrivateActivity must not have an alternate entry'):
                    verify_manifest(root, candidate, edition, True)
                root.find('application').remove(alias)
                with self.assertRaisesRegex(SystemExit, 'requires one browser background audio service'):
                    verify_manifest(root, candidate, edition, True)
                service = ET.SubElement(root.find('application'), 'service', {
                    A+'name': BROWSER_AUDIO_SERVICE, A+'exported': 'false', A+'stopWithTask': 'false',
                    A+'foregroundServiceType': 'mediaPlayback' if edition == 'play' else '0x00000002',
                })
                self.assertEqual(verify_manifest(root, candidate, edition, True), published | additions)
                with self.assertRaisesRegex(SystemExit, 'permission change'):
                    verify_manifest(root, candidate, edition, False)
                service.set(A+'exported', 'true')
                with self.assertRaisesRegex(SystemExit, 'must be private'):
                    verify_manifest(root, candidate, edition, True)
                service.set(A+'exported', 'false')
                service.set(A+'foregroundServiceType', '0x00000003')
                with self.assertRaisesRegex(SystemExit, 'exact mediaPlayback type'):
                    verify_manifest(root, candidate, edition, True)
                service.set(A+'foregroundServiceType', 'mediaPlayback')
                ET.SubElement(root, 'uses-permission', {A+'name': 'android.permission.ACCESS_WIFI_STATE'})
                with self.assertRaisesRegex(SystemExit, 'ACCESS_WIFI_STATE'):
                    verify_manifest(root, candidate, edition, True)

    def test_no_unreviewed_permissions_or_metadata(self):
        for name in ('android.permission.QUERY_ALL_PACKAGES', 'android.permission.INSTALL_PACKAGES',
                     'android.permission.RECORD_AUDIO', 'android.permission.ACCESS_NETWORK_STATE'):
            root = fixture('standard', True)
            ET.SubElement(root, 'uses-permission', {A+'name': name})
            with self.assertRaisesRegex(SystemExit, 'permission change'):
                verify_manifest(root, VERSION, 'standard', True)
        root = fixture('standard', True)
        next(g for g in root.findall('uses-permission')
             if g.get(A+'name') == 'android.permission.READ_EXTERNAL_STORAGE').attrib.pop(A+'maxSdkVersion')
        with self.assertRaisesRegex(SystemExit, 'permission change'):
            verify_manifest(root, VERSION, 'standard', True)
        root = fixture('standard', True)
        internet = next(g for g in root.findall('uses-permission') if g.get(A+'name') == INTERNET)
        internet.set(A+'maxSdkVersion', '36')
        with self.assertRaisesRegex(SystemExit, 'permission change'):
            verify_manifest(root, VERSION, 'standard', True)
        internet.tag = 'uses-permission-sdk-23'
        with self.assertRaisesRegex(SystemExit, 'conditional'):
            verify_manifest(root, VERSION, 'standard', True)
        root = fixture('standard', True)
        ET.SubElement(root, 'uses-permission', {A+'name': INTERNET})
        with self.assertRaisesRegex(SystemExit, 'duplicate'):
            verify_manifest(root, VERSION, 'standard', True)

    def test_network_policy_and_entry_point(self):
        changes = [
            (lambda r: r.find('application').set(A+'usesCleartextTraffic', 'true'), 'no-cleartext'),
            (lambda r: r.find('application').attrib.pop(A+'usesCleartextTraffic'), 'no-cleartext'),
            (lambda r: r.find('application').set(A+'networkSecurityConfig', '@xml/config'), 'no-cleartext'),
            (lambda r: r.find('application/activity').set(A+'exported', 'true'), 'unexported'),
            (lambda r: ET.SubElement(r.find('application/activity'), 'intent-filter'), 'intent filters'),
            (lambda r: ET.SubElement(r.find('application'), 'activity-alias',
                                     {A+'name': '.Exposed', A+'targetActivity': BROWSER}), 'alias'),
        ]
        for mutate, phrase in changes:
            root = fixture('standard', True)
            mutate(root)
            with self.assertRaisesRegex(SystemExit, phrase):
                verify_manifest(root, VERSION, 'standard', True)

    def test_crosscheck_and_module_restrictions(self):
        with self.assertRaisesRegex(SystemExit, 'disagree'):
            verify_manifest(fixture('standard', True), VERSION, 'standard', True, {INTERNET})
        root = fixture('play', True)
        ET.SubElement(root.find('application'), 'provider', {A+'name': '.ApkInstallProvider'})
        with self.assertRaisesRegex(SystemExit, 'installer provider'):
            verify_manifest(root, VERSION, 'play', True)

    def test_binary_fields_and_literal_version_metadata(self):
        dump = f'''N: android={ANDROID_URI} (line=1)
  E: manifest (line=1)
    A: {ANDROID_URI}:versionCode(0x0101021b)=5
    A: {ANDROID_URI}:versionName(0x0101021c)="1.0.3" (Raw: "1.0.3")
    A: package="{PUBLIC_PACKAGE}" (Raw: "{PUBLIC_PACKAGE}")
      E: application (line=10)
        A: {ANDROID_URI}:usesCleartextTraffic(0x01010527)=false
          E: activity (line=14)
            A: {ANDROID_URI}:name(0x01010003)="{BROWSER}" (Raw: "{BROWSER}")
            A: {ANDROID_URI}:exported(0x01010010)=false
'''
        tree = parse_aapt_manifest(dump)
        self.assertEqual(tree.find('application/activity').get(A+'name'), BROWSER)
        self.assertEqual(tree.find('application').get(A+'usesCleartextTraffic'), 'false')
        with self.assertRaisesRegex(SystemExit, 'Duplicate'):
            parse_aapt_manifest(dump + dump.splitlines()[-1] + '\n')
        with tempfile.TemporaryDirectory() as directory:
            file = Path(directory) / 'app' / 'build.gradle'
            file.parent.mkdir()
            file.write_text("    versionCode 5\n    versionName '1.0.3'\n")
            self.assertEqual(release_version(directory), VERSION[1:])
            file.write_text("    versionCode 5\n    versionName '1.0.3'\n    versionName '1.0.2'\n")
            with self.assertRaisesRegex(SystemExit, 'one literal'):
                release_version(directory)


if __name__ == '__main__':
    unittest.main()
