# One-file Realme Wi-Fi recovery

This checks a real interruption in the Anything downloader in a separate debug package. It is not the multi-job queue test. Preparing or running it does not change the regular installed app.

Fixture: Samplelib’s single 30-second sample MP4, expected 21,657,943 bytes, SHA-256 500afe4eeb535c5ecd1c205e18be8c3db97dce216088e57fdad8e08a3a4028c3. The preflight found byte-range support and a strong ETag matching both HEAD and a one-byte range reply. Verify the current fixture before testing. No account or media from the phone is needed.

Use a clean realme-only debug target and matching APKs:

    bash scripts/build.sh --offline :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest :app:lintGithubDebug -PfastsearchApplicationId=com.callcraftstudio.anything.wifiqa.fresh

Verify both application IDs, the tested package in the instrumentation APK, and their hashes. Install only the new isolated packages; stop if the intended package would overwrite another app or an existing test copy.

Before launching, the user saves their current phone radio settings, turns Airplane mode on, and turns Wi-Fi back on. Do not use a phone hotspot for the PC running this test. Wait for Android to report validated direct Wi-Fi. The test itself will not modify either radio.

    adb -s REALME_SERIAL shell am instrument -w -r -e guard realme-wifi-only-sample-30s com.callcraftstudio.anything.wifiqa.fresh.test/dev.fastsearch.android.BrowserWifiRealmeProbe

- At WIFI_OFF_NOW the user turns off only Wi-Fi. Airplane mode stays on.
- At WIFI_ON_NOW the user turns Wi-Fi back on. Airplane mode stays on.
- At RESTORE_RADIOS, restore the phone’s original radio state.
- Require the real waiting state and preserved download prefix during the outage, a resumed download after Wi-Fi revalidates, and matching length and SHA-256 on the resulting file. Require a raw instrumentation result of -1 and a PASS line before marking the Wi-Fi row complete.

## December 4 observed Realme result

Initial manual reconnect missed the validation window and was not counted. In the second attempt, ordinary ADB Wi-Fi actions followed the exact probe prompts; Airplane mode stayed on and the probe reported no cellular route. Raw result -1 and PASS: initial 4,210,396 bytes, held 7,044,828 bytes, resumed 7,060,881 bytes, published 21,657,943 bytes. The expected SHA-256 matched and the test removed only its own synthetic media. This complements emulator coverage; it does not test concurrent live jobs or restart on the Realme.

- QA app SHA-256: 64a7eee8bc61f62db8d35757f7a0344f0f426c6cd0ed923bec9bf8290150ebe3
- AndroidTest APK SHA-256: c0cbb7dd4f3ecff390fbe11691f100c92c1bfdce72476d913defefab71393e3a
