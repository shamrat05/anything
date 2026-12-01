#!/usr/bin/env python3
"""Inspect signatures, actual permissions, bundle structure and 16 KiB ELF alignment."""
import argparse
from pathlib import Path
import json
import os
import re
import shutil
import struct
import subprocess
import xml.etree.ElementTree as ET
import zipfile

from release_manifest import BROWSER_FLAG, INSTALLER, PUBLIC_PACKAGE, parse_aapt_manifest, release_version, verify_manifest
from signing_identity import PUBLISHED_CERT

parser = argparse.ArgumentParser(description=__doc__)
parser.add_argument(BROWSER_FLAG, action='store_true', help='require the exact browser grants for the reviewed build')
parser.add_argument('--require-published-signer', action='store_true', help='reject local/PR fallback signatures')
args = parser.parse_args()
browser_network = args.allow_reviewed_browser_network

root = Path(__file__).resolve().parent.parent
os.chdir(root)
out = root / 'dist'
sdk = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT', ''))
bundletool = Path(os.environ.get('BUNDLETOOL_JAR', Path.home() / '.cache/anything-android/bundletool-all-1.18.3.jar'))

version_code, version_name = release_version(root)
expected_identity = (PUBLIC_PACKAGE, version_code, version_name)
debug_name = f'anything-android-{version_name}-debug.apk'
def run(args):
    return subprocess.run([str(arg) for arg in args], check=True, stdout=subprocess.PIPE,
                          stderr=subprocess.STDOUT, text=True, env={**os.environ, 'LC_ALL': 'C'}).stdout

def sdk_tool(name):
    candidate = sdk / 'build-tools/36.0.0' / name
    found = shutil.which(name)
    if candidate.is_file() and not Path('/system/bin/app_process').exists():
        return str(candidate)
    if found:
        return found
    if candidate.is_file():
        return str(candidate)
    raise SystemExit('Missing Android build tool: ' + name)

def native_layout(archive, prefix):
    expected = {'arm64-v8a': 183, 'armeabi-v7a': 40, 'x86_64': 62, 'x86': 3}
    details = {}
    with zipfile.ZipFile(archive) as package:
        for library in ['libfileops.so', 'libdiscovery.so', 'librootindex.so']:
            for abi, machine in expected.items():
                name = prefix + '/' + abi + '/' + library
                data = package.read(name)
                if data[:4] != b'\x7fELF' or data[5] != 1 or struct.unpack_from('<H', data, 18)[0] != machine:
                    raise SystemExit('Invalid native ABI: ' + name)
                is64 = data[4] == 2
                executable = struct.unpack_from('<Q' if is64 else '<I', data, 24)[0] != 0
                phoff = struct.unpack_from('<Q' if is64 else '<I', data, 32 if is64 else 28)[0]
                phsize, count = struct.unpack_from('<HH', data, 54 if is64 else 42)
                alignments = []
                interpreter = False
                for index in range(count):
                    offset = phoff + index * phsize
                    kind = struct.unpack_from('<I', data, offset)[0]
                    if kind == 3:
                        interpreter = True
                    if kind == 1:
                        alignment = struct.unpack_from('<Q' if is64 else '<I', data, offset + (48 if is64 else 28))[0]
                        if alignment < 16384:
                            raise SystemExit('Native LOAD segment is not 16 KiB aligned: ' + name)
                        alignments.append(alignment)
                    if kind == 0x6474e551:
                        flags = struct.unpack_from('<I', data, offset + (4 if is64 else 24))[0]
                        if flags & 1:
                            raise SystemExit('Executable native stack: ' + name)
                if not alignments:
                    raise SystemExit('No native LOAD segments: ' + name)
                if library == 'librootindex.so' and (not executable or not interpreter):
                    raise SystemExit('Initial scanner must be a standalone executable: ' + name)
                details[abi + '/' + library] = {'load_alignment': min(alignments), 'bytes': len(data)}
    return details

signatures = {}
for name in ['anything-with-sms.apk', 'anything.apk',
             debug_name, 'anything-android-tests.apk']:
    report = run([sdk_tool('apksigner'), 'verify', '--verbose', '--print-certs', out / name])
    (out / (name + '.signature.txt')).write_text(report)
    matches = re.findall(r'^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$', report, re.MULTILINE)
    if len(matches) != 1:
        raise SystemExit('Expected one verified signer certificate digest: ' + name)
    digest = matches[0].lower()
    signatures[name] = digest
certificate = signatures['anything.apk']
if args.require_published_signer and certificate != PUBLISHED_CERT:
    raise SystemExit('Release artifacts do not use the exact published signer.')
debug_certificate = signatures[debug_name]
if signatures['anything-with-sms.apk'] != certificate:
    raise SystemExit('Release APK signing certificates differ.')
if signatures['anything-android-tests.apk'] != debug_certificate or debug_certificate == certificate:
    raise SystemExit('Debug and test signing must match each other and be separate from release signing.')
debug_badging = run([sdk_tool('aapt2'), 'dump', 'badging', out / debug_name])
debug_identity = re.search(r"^package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", debug_badging, re.MULTILINE)
if not debug_identity or debug_identity.groups() != (PUBLIC_PACKAGE + '.debug', version_code, version_name):
    raise SystemExit('Published debug artifact is not isolated and version-matched.')
test_badging = run([sdk_tool('aapt2'), 'dump', 'badging', out / 'anything-android-tests.apk'])
if not re.search(r"^package: name='com[.]callcraftstudio[.]anything[.]debug[.]test'", test_badging, re.MULTILINE):
    raise SystemExit('Published test harness is not isolated from the production package.')

permissions = {}
versions = {}
funding_assets = {'support-on-patreon.svg', 'anything-usdt-tron-qr.svg'}
for name, edition in [('anything-with-sms.apk', 'sms'), ('anything.apk', 'standard')]:
    badging = run([sdk_tool('aapt2'), 'dump', 'badging', out / name])
    identity = re.search(r"package: name='([^']+)' versionCode='([^']+)' versionName='([^']+)'", badging)
    if not identity or identity.groups() != expected_identity:
        observed = identity.groups() if identity else 'unreadable'
        raise SystemExit(f'Wrong release package/version: {name}: expected {expected_identity}, got {observed}')
    versions[name] = {'package': identity[1], 'version_code': int(identity[2]), 'version_name': identity[3]}
    text = run([sdk_tool('aapt2'), 'dump', 'permissions', out / name])
    (out / (name + '.permissions.txt')).write_text(text)
    values = set(re.findall(r"^uses-permission: name='([^']+)'", text, re.MULTILINE))
    xmltree = run([sdk_tool('aapt2'), 'dump', 'xmltree', out / name, '--file', 'AndroidManifest.xml'])
    permissions[name] = sorted(verify_manifest(parse_aapt_manifest(xmltree), expected_identity,
                                               edition, browser_network, values))
    with zipfile.ZipFile(out / name) as apk:
        if 'assets/licenses/Inter-OFL.txt' not in apk.namelist():
            raise SystemExit('Inter license missing: ' + name)
        if not {'assets/' + item for item in funding_assets} <= set(apk.namelist()):
            raise SystemExit('Missing GitHub funding assets: ' + name)

aab = out / f'anything-play-{version_name}.aab'
with zipfile.ZipFile(aab) as bundle:
    entries = bundle.namelist()
    if [item for item in entries if re.fullmatch(r'[^/]+/manifest/AndroidManifest[.]xml', item)] != ['base/manifest/AndroidManifest.xml']:
        raise SystemExit('Expected only the approved base Android manifest in the Play bundle.')
    if {'base/assets/' + item for item in funding_assets} & set(entries):
        raise SystemExit('Funding assets must be absent from the Play bundle.')
validation = run(['java', '-jar', bundletool, 'validate', '--bundle=' + str(aab)])
(out / 'AAB-VALIDATION.txt').write_text(validation)
manifest = run(['java', '-jar', bundletool, 'dump', 'manifest', '--bundle=' + str(aab), '--module=base'])
(out / 'PLAY-MANIFEST.xml').write_text(manifest)
parsed = ET.fromstring(manifest)
aab_permissions = verify_manifest(parsed, expected_identity, 'play', browser_network)
if aab_permissions != (set(permissions['anything.apk']) - {INSTALLER}):
    raise SystemExit('Play bundle and standard GitHub APK differ beyond the excluded installer permission.')
report = run(['jarsigner', '-verify', str(aab)])
if 'jar verified.' not in report:
    raise SystemExit('Bundle JAR signature did not verify.')
(out / 'AAB-SIGNATURE.txt').write_text(report)
cert = run(['keytool', '-printcert', '-jarfile', str(aab)])
match = re.search(r'SHA256:\s*([0-9A-Fa-f:]+)', cert)
if not match or match.group(1).replace(':', '').lower() != certificate:
    raise SystemExit('Play bundle signing certificate differs from the APKs.')

native = {}
for name in ['anything-with-sms.apk', 'anything.apk']:
    native[name] = native_layout(out / name, 'lib')
native[aab.name] = native_layout(aab, 'base/lib')
(out / 'DISTRIBUTION-CHECKS.json').write_text(json.dumps({
    'target_sdk': 36, 'versions': versions, 'signatures': signatures, 'aab_certificate_sha256': certificate,
    'published_signer_matches': certificate == PUBLISHED_CERT, 'reviewed_browser_network': browser_network,
    'permissions': permissions, 'play_aab_permissions': sorted(aab_permissions), 'native': native,
}, indent=2) + '\n')
print('Verified APK/AAB signatures, full/Play permissions, API 36 and four 16 KiB-aligned native ABIs.')
print('Browser permission:' + (' reviewed HTTPS-only private browser manifest policy.' if browser_network else ' offline policy.'))
