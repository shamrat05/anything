# Offline Android DASH acceptance

The Android-only probe uses a generated two-second clear AVC/AAC presentation. It has two video fragments and one stereo audio fragment. The file names and advertised HTTPS origin are synthetic; a private in-memory transport serves only the listed test assets and cannot open a network connection. This is not a browser UI, public HTTPS, or production release test.

Regenerate the test assets into a new directory with FFmpeg/libx264, then compare them before intentionally replacing anything:

    python scripts/make-browser-dash-fixture.py /path/to/new/fixture-dir

Build the AndroidTest APK for the already verified isolated QA app. Confirm the test APK declares the exact target; never install over the regular Anything app.

    bash scripts/build.sh --offline :app:assembleGithubDebugAndroidTest :app:lintGithubDebug -PfastsearchApplicationId=com.callcraftstudio.anything.releasecontinuation.qa

After verifying the app and AndroidTest APK hashes and exact package names, run:

    adb -s REALME_SERIAL shell am instrument -w -r -e guard synthetic-dash-export com.callcraftstudio.anything.releasecontinuation.qa.test/dev.fastsearch.android.BrowserDashExportProbe

The probe checks that only the approved manifest and segments can be read, protected/redirect responses are rejected, staging and pre-commit cancellation leave no Downloads row, and only an explicitly saved MP4 is published. It compares the app-private MP4 with the published bytes, checks AVC and stereo AAC with the full duration, decodes a late frame, and starts muted Android playback. It cleans up only its exact generated file. Require a PASS line and instrumentation result -1. Keep separate browser-sheet and live HTTPS checks open; this does not test native Anything preview navigation.

## December 4 observed result

The Realme RMX3741 (Android 15) passed 25 checks, result -1. The generated Downloads output was removed by the probe. The verified installed app and exact test APK were:

- QA app SHA-256: afd80ab33bf4e91a180a79b1dbd697d66fade460c8c6706e37ab8ebc7060ebc6
- AndroidTest APK SHA-256: 31111cca086c71bbfda86336c884dfa88669a61f596773584f95411817bf8ebd

### Extended Realme result

A subsequent exact isolated run passed 31 checks. The real Downloads card opened the exported URI in Anything's native viewer; both media tracks prepared and the paused native video surface rendered without requesting audio focus. The test APK SHA-256 was 77e7b1235daef35cc34a409e20e993facca5dd0bdaa91fe3a9e298c545d9a425. Actual browser review and remote HTTPS transfer remain open.
