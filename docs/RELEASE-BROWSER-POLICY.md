# Build 5 browser permission review

Build 5 (1.0.3) uses Android's Internet permission for the built-in browser. This is the only reviewed permission delta from the published build 4 editions. Android grants it to the whole app, not only the Browser activity. The release check verifies declared permissions, that the Browser activity is private and has no deep links or alias, and that the application disallows cleartext with no alternate network-security configuration. It does not prove that every network call in the app is safe, private, or working.

Packaging rejects Internet access by default. GitHub CI enables the browser policy for explicitly reviewed builds and requires the published certificate for its main-branch artifact checks. A later version with Internet permission requires an explicit policy update.

## Build 8 download permissions

The 1.0.3 build 8 candidate adds `ACCESS_NETWORK_STATE` for validated Wi-Fi routing and `WAKE_LOCK` for the optional CPU and Wi-Fi locks during downloads. Wi-Fi locks use `WAKE_LOCK`. The app gets its connection type from `ConnectivityManager`, so the candidate omits `ACCESS_WIFI_STATE`.

The verifier requires exactly these two additional grants for build 8 when the reviewed browser flag is enabled. Signed upgrade checks compare each edition with its pinned, published build 7 APK and require the published certificate.

    python3 scripts/package.py --allow-reviewed-browser-network --require-published-signer
    python3 scripts/verify-signed-upgrade.py --allow-reviewed-browser-network standard published-build7-standard.apk dist/anything.apk
    python3 scripts/verify-signed-upgrade.py --allow-reviewed-browser-network sms published-build7-sms.apk dist/anything-with-sms.apk

Preflight verifies package, version, signing certificate, exact permissions and Android version limits. Before publishing, install each signed candidate over an isolated copy of its published edition and confirm that app data survives.
