#!/usr/bin/env python3
"""Reject unofficial or incompatible upgrade candidates. This is offline; it does not install either APK."""
import argparse
import os
from pathlib import Path
import re
import subprocess

from signing_identity import PUBLISHED_CERT
from release_manifest import (BROWSER_ADDED_PERMISSIONS, BROWSER_FLAG, BROWSER_PERMISSION_RELEASE, PUBLIC_PACKAGE,
                              parse_aapt_manifest, verify_manifest)
BASE_CODE = 7
BASE_NAME = '1.0.3'
BASE = {
    'standard': '5b934e5defb034d0d021fef8b8dad3fb01517417312b517491949240e61ec853',
    'sms': '543688880efb30cba88aaf13a411259079da2c9f0f7b3cba65be46ae0d3def06',
}

def run(tool, *args):
    sdk = Path(os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT', ''))
    path = sdk / 'build-tools/36.0.0' / tool
    try:
        return subprocess.check_output(
            [str(path), *map(str, args)], text=True, stderr=subprocess.STDOUT,
            env={**os.environ, 'LC_ALL': 'C'}
        )
    except (OSError, subprocess.CalledProcessError) as exc:
        raise SystemExit(f'{tool} could not verify the APK: {exc}')

def match(text, pattern, description):
    fields = re.findall(pattern, text, re.MULTILINE)
    if len(fields) != 1:
        raise SystemExit('Expected one ' + description)
    return fields[0]

def identity(file):
    return match(run('aapt2', 'dump', 'badging', file),
                 r"^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']+)'",
                 'APK identity for ' + file.name)

def certificate(file):
    return match(run('apksigner', 'verify', '--print-certs', file),
                 r'^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})\s*$',
                 'verified APK signer for ' + file.name).lower()

def permissions(file):
    return set(re.findall(r"^uses-permission: name='([^']+)'",
                          run('aapt2', 'dump', 'permissions', file), re.MULTILINE))

def main():
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument(BROWSER_FLAG, action='store_true', help='require the reviewed network policy in this 1.0.3 upgrade')
    p.add_argument('edition', choices=BASE)
    p.add_argument('old', type=Path)
    p.add_argument('candidate', type=Path)
    args = p.parse_args()
    import hashlib
    if hashlib.sha256(args.old.read_bytes()).hexdigest() != BASE[args.edition]:
        raise SystemExit(f'Old APK is not the exact published build {BASE_CODE} for this edition.')
    old_id, old_code, old_name = identity(args.old)
    new_id, new_code, new_name = identity(args.candidate)
    if old_id != PUBLIC_PACKAGE or new_id != PUBLIC_PACKAGE:
        raise SystemExit('Candidate package differs from the public app. A side-by-side test build is not an upgrade.')
    if int(old_code) != BASE_CODE or old_name != BASE_NAME or int(new_code) <= BASE_CODE:
        raise SystemExit(f'Version is not a forward upgrade from public build {BASE_CODE}.')
    old_cert, new_cert = certificate(args.old), certificate(args.candidate)
    if old_cert != PUBLISHED_CERT or new_cert != PUBLISHED_CERT:
        raise SystemExit('Published signer differs. Do not send this APK as an in-place upgrade.')
    old_permissions = permissions(args.old)
    new_permissions = permissions(args.candidate)
    old_manifest = parse_aapt_manifest(run('aapt2', 'dump', 'xmltree', args.old, '--file', 'AndroidManifest.xml'))
    new_manifest = parse_aapt_manifest(run('aapt2', 'dump', 'xmltree', args.candidate, '--file', 'AndroidManifest.xml'))
    verify_manifest(old_manifest, (old_id, old_code, old_name), args.edition, True, old_permissions)
    verify_manifest(new_manifest, (new_id, new_code, new_name), args.edition,
                    args.allow_reviewed_browser_network, new_permissions)
    reviewed_additions = BROWSER_ADDED_PERMISSIONS if (new_code, new_name) == BROWSER_PERMISSION_RELEASE else set()
    if new_permissions != old_permissions | reviewed_additions:
        raise SystemExit('The upgrade must retain all published permissions and add only the reviewed grants.')
    print(f'Signature, package, version and edition match: {args.edition} {old_name} ({old_code}) → {new_name} ({new_code}).')
    if reviewed_additions:
        print('Reviewed permission additions: ' + ', '.join(sorted(reviewed_additions)))
    print(f'Still required: install over build {BASE_CODE} on a test device and verify that state survives.')

if __name__ == '__main__':
    main()
