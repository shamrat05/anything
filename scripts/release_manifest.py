"""Shared fail-closed release metadata and manifest policy for APK and Play AAB verification."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ANDROID_URI = 'http://schemas.android.com/apk/res/android'
A = '{' + ANDROID_URI + '}'
PUBLIC_PACKAGE = 'com.callcraftstudio.anything'
INTERNET = 'android.permission.INTERNET'
INSTALLER = 'android.permission.REQUEST_INSTALL_PACKAGES'
SMS = 'android.permission.READ_SMS'
BROWSER = 'dev.fastsearch.android.BrowserActivity'
BROWSER_PRIVATE = 'dev.fastsearch.android.BrowserPrivateActivity'
BROWSER_AUDIO_SERVICE = 'dev.fastsearch.android.BrowserBackgroundPlaybackService'
BROWSER_AUDIO_PERMISSION = 'android.permission.FOREGROUND_SERVICE_MEDIA_PLAYBACK'
BROWSER_FLAG = '--allow-reviewed-browser-network'
# Keep the published builds pinned to their original grants.
BROWSER_PERMISSION_RELEASE = ('8', '1.0.3')
REVIEWED_BROWSER_RELEASES = {('5', '1.0.3'), ('6', '1.0.3'), ('7', '1.0.3'), BROWSER_PERMISSION_RELEASE}
BROWSER_ADDED_PERMISSIONS = frozenset({
    'android.permission.ACCESS_NETWORK_STATE', 'android.permission.WAKE_LOCK', BROWSER_AUDIO_PERMISSION,
})
CORE = {
    'android.permission.MANAGE_EXTERNAL_STORAGE': {},
    'android.permission.READ_EXTERNAL_STORAGE': {A + 'maxSdkVersion': '29'},
    'android.permission.WRITE_EXTERNAL_STORAGE': {A + 'maxSdkVersion': '29'},
    'android.permission.MODIFY_AUDIO_SETTINGS': {},
    'android.permission.FOREGROUND_SERVICE': {},
    'android.permission.FOREGROUND_SERVICE_DATA_SYNC': {},
    'android.permission.POST_NOTIFICATIONS': {},
    'android.permission.READ_CONTACTS': {},
}


def release_version(root):
    """Read one literal, audited version tuple from app/build.gradle, never from the output APK."""
    gradle = (Path(root) / 'app/build.gradle').read_text(encoding='utf-8')
    codes = re.findall(r'(?m)^[ \t]*versionCode[ \t]+([1-9][0-9]*)[ \t]*$', gradle)
    names = re.findall(r'''(?m)^[ \t]*versionName[ \t]+['"]([0-9]+[.][0-9]+[.][0-9]+)['"][ \t]*$''', gradle)
    if len(codes) != 1 or len(names) != 1:
        raise SystemExit('Expected one literal release versionCode and three-part versionName in app/build.gradle.')
    return codes[0], names[0]


def parse_aapt_manifest(dump):
    """Parse actual aapt2 XML tree output, retaining hierarchy and Android attribute namespace."""
    stack = []
    root = None
    for line in dump.splitlines():
        element = re.fullmatch(r'( +)E: ([^ ]+) \(line=[0-9]+\)', line)
        if element:
            depth, tag = len(element[1]), element[2]
            while stack and stack[-1][0] >= depth:
                stack.pop()
            item = ET.Element(tag)
            if stack:
                stack[-1][1].append(item)
            elif root is None and tag == 'manifest':
                root = item
            else:
                raise SystemExit('Unexpected root in binary APK manifest output.')
            stack.append((depth, item))
            continue
        if line.lstrip().startswith('E:'):
            raise SystemExit('Could not parse binary APK manifest element.')
        if not line.lstrip().startswith('A:'):
            continue
        attribute = re.fullmatch(r'( +)A: (?:' + re.escape(ANDROID_URI)
                                 + r':)?([^ ()=]+)(?:\(0x[0-9a-fA-F]+\))?=(.*)', line)
        if not attribute or not stack or len(attribute[1]) <= stack[-1][0]:
            raise SystemExit('Could not parse binary APK manifest attribute.')
        key = (A if line.lstrip().startswith('A: ' + ANDROID_URI + ':') else '') + attribute[2]
        value = attribute[3]
        if value.startswith('"'):
            text = re.fullmatch(r'"(.*?)"(?: \(Raw: ".*"\))?', value)
            if not text:
                raise SystemExit('Could not parse binary APK manifest string.')
            value = text[1]
        if key in stack[-1][1].attrib:
            raise SystemExit('Duplicate binary APK manifest attribute.')
        stack[-1][1].set(key, value)
    if root is None:
        raise SystemExit('No binary APK manifest found.')
    return root


def permissions_from_manifest(root):
    if root.tag != 'manifest':
        raise SystemExit('Expected one Android manifest root.')
    grants = {}
    for item in root:
        if not item.tag.startswith('uses-permission'):
            continue
        attrs = dict(item.attrib)
        name = attrs.pop(A + 'name', None)
        if item.tag != 'uses-permission' or not name or name in grants or list(item):
            raise SystemExit('Unexpected conditional, duplicate, or malformed permission declaration.')
        grants[name] = attrs
    return grants


def verify_manifest(root, identity, edition, browser_network, reported_permissions=None):
    """Verify exact grants for the edition and the explicitly reviewed browser build."""
    if edition not in {'standard', 'sms', 'play'}:
        raise SystemExit('Unknown release edition.')
    expected_id, code, version = identity
    actual_id = (root.get('package'), root.get(A + 'versionCode'), root.get(A + 'versionName'))
    if expected_id != PUBLIC_PACKAGE or actual_id != identity:
        raise SystemExit(f'Binary manifest package/version differs: expected {identity}, got {actual_id}.')
    sdk = root.findall('uses-sdk')
    if len(sdk) != 1 or sdk[0].get(A + 'minSdkVersion') != '26' or sdk[0].get(A + 'targetSdkVersion') != '36':
        raise SystemExit('Release manifest must retain minimum API 26 and target API 36.')
    if browser_network and (code, version) not in REVIEWED_BROWSER_RELEASES:
        raise SystemExit('Browser network approval is limited to explicitly reviewed 1.0.3 builds.')
    expected = dict(CORE)
    if edition != 'play':
        expected[INSTALLER] = {}
    if edition == 'sms':
        expected[SMS] = {}
    if browser_network:
        expected[INTERNET] = {}
        if (code, version) == BROWSER_PERMISSION_RELEASE:
            expected.update({name: {} for name in BROWSER_ADDED_PERMISSIONS})
    actual = permissions_from_manifest(root)
    if reported_permissions is not None and set(actual) != reported_permissions:
        raise SystemExit('APK permission tool output and the actual binary manifest disagree.')
    if actual != expected:
        unexpected = sorted(actual.keys() - expected.keys())
        missing = sorted(expected.keys() - actual.keys())
        changed = sorted(name for name in expected.keys() & actual.keys() if expected[name] != actual[name])
        raise SystemExit(f'Unreviewed {edition} permission change: added={unexpected}, missing={missing}, changed={changed}.')
    apps = root.findall('application')
    if len(apps) != 1:
        raise SystemExit('Expected one release application declaration.')
    app = apps[0]
    if edition == 'play' and any((item.get(A + 'name') or '').endswith('.ApkInstallProvider')
                                 for item in app.findall('provider')):
        raise SystemExit('Play bundle must not expose the GitHub installer provider.')
    if browser_network:
        if app.get(A + 'usesCleartextTraffic') != 'false' or A + 'networkSecurityConfig' in app.attrib:
            raise SystemExit('Reviewed browser policy requires explicit no-cleartext and no network-security-config override.')
        browsers = [item for item in app.findall('activity') if item.get(A + 'name') == BROWSER]
        if len(browsers) != 1 or browsers[0].get(A + 'exported') != 'false' or browsers[0].find('intent-filter') is not None:
            raise SystemExit('Reviewed BrowserActivity must be present, unexported, and have no intent filters.')
        # The component name in a binary APK is normally fully qualified. Also reject
        # relative/short aliases, which can expose the private component indirectly.
        alias_names = {BROWSER, '.BrowserActivity', 'BrowserActivity'}
        if any(item.get(A + 'targetActivity') in alias_names for item in app.findall('activity-alias')):
            raise SystemExit('BrowserActivity must not have an alternate entry via an alias.')
    private_names = {BROWSER_PRIVATE, '.BrowserPrivateActivity', 'BrowserPrivateActivity'}
    private_entries = [item for item in app.findall('activity') if item.get(A + 'name') in private_names]
    if browser_network and (code, version) == BROWSER_PERMISSION_RELEASE:
        if (len(private_entries) != 1 or private_entries[0].get(A + 'name') != BROWSER_PRIVATE
                or private_entries[0].get(A + 'exported') != 'false'
                or private_entries[0].find('intent-filter') is not None):
            raise SystemExit('Reviewed BrowserPrivateActivity must be present, unexported, and have no intent filters.')
    elif private_entries:
        raise SystemExit('BrowserPrivateActivity is limited to the reviewed release.')
    if any(item.get(A + 'targetActivity') in private_names for item in app.findall('activity-alias')):
        raise SystemExit('BrowserPrivateActivity must not have an alternate entry via an alias.')
    audio_names = {BROWSER_AUDIO_SERVICE, '.BrowserBackgroundPlaybackService', 'BrowserBackgroundPlaybackService'}
    audio_services = [item for item in app.findall('service') if item.get(A + 'name') in audio_names]
    if browser_network and (code, version) == BROWSER_PERMISSION_RELEASE:
        if len(audio_services) != 1:
            raise SystemExit('Build 8 requires one browser background audio service.')
        audio = audio_services[0]
        service_type = audio.get(A + 'foregroundServiceType', '')
        if service_type.startswith('0x'):
            service_type = str(int(service_type, 16)) if re.fullmatch(r'0x[0-9a-fA-F]+', service_type) else ''
        if (audio.get(A + 'exported') != 'false' or audio.find('intent-filter') is not None
                or audio.get(A + 'stopWithTask') != 'false' or service_type not in {'mediaPlayback', '2'}):
            raise SystemExit('Browser background audio service must be private and use the exact mediaPlayback type.')
    elif audio_services:
        raise SystemExit('Browser background audio service is limited to the reviewed release.')
    return set(actual)
