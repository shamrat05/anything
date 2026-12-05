# Remaining browser acceptance

This is a test plan, not test evidence. Start only after implementation is ready. Use the fresh isolated `com.callcraftstudio.anything.releasecontinuation.qa` target and record the source revision plus APK SHA-256. Do not install over Anything production or reuse real account data.

## Page tools

- **Translation**: Use an ordinary synthetic page with a short sentence and a separate form field containing a unique marker. Choose an installed on-device source/target pair and verify the result differs, the marker does not appear, **Show original** restores the displayed text exactly, and **Show translation** restores the translated view. Cancel or navigate away during a request and verify the old result cannot appear on the next page. On a device with no installed pair, verify the unavailable message and no cloud fallback. Don't mark support verified on a device with no pair.
- **Fresh source**: Use a controlled public HTTPS fixture with distinct server HTML and text inserted into the DOM at runtime. Confirm current page source and fresh response show the correct separate values. In the fixture's request log verify the fresh request is anonymous and verify that cancel and redirects never display another origin's response. Private browsing must not offer the fresh-source action.
- **Password manager**: From a synthetic origin with a non-sensitive path, query and fragment, explicitly open the browser chooser. Confirm the chosen browser receives only that HTTPS origin. Cancel and check nothing opens. Confirm no action on private tabs and no credential enters Anything. Use a synthetic provider entry, never a real saved credential.

## Settings and downloads

- **Private DNS and proxy**: Compare the status with the device's existing settings and confirm the shortcut opens Android settings without mutating them. If a network-setting change is needed for controlled testing, use an emulator or obtain approval before changing the Realme. Do not treat the Android settings link as an in-app DNS resolver or as managed proxy support. Test that managed transfers fail clearly rather than bypassing or silently inheriting an unsupported proxy.
- **Queue, bulk actions, Wi-Fi and speed**: Follow the [separate queue acceptance plan](browser-managed-queue-realme-qa.md). Check that stopped, failed, paused, waiting and complete rows cannot be mistaken for one another. The UI's per-job detail and notification must target the same job ID.
- **Large HLS**: Use the guarded near-5 GB fixture and record input digest, duration, output file size, active audio/video tracks, and playback or sample timestamps near the end. An early video preview or an MP4 file that exists but has a truncated tail does not pass.
- **DASH**: Save a controlled, static clear AVC/AAC fixture from the exact manifest reviewed in the sheet. Check final duration, video and audio, output integrity and reopening in Anything. Cancel during staging; no partial public file may remain. Unreviewed manifests, redirects and protected tracks must stay rejected.

## Torrent review

Use only generated metadata for this offline pass. In QA, use a nested tree with a folder spanning two pages; select an individual file, select and clear a folder, return to its parent and check the selected bytes each time. For the in-flight picker case, have isolated instrumentation switch the QA preference off before delivering the result; verify no review is opened. Reopen the browser and verify the off state persists with no review action. The magnet preview must not contact trackers or peers. Folder review and off-switch evidence are not torrent transfer or seeding evidence; those need the separate [engine plan](browser-torrent-engine-plan.md).

Keep verified rows tied to exact evidence. Do not produce or publish a release while required functionality or its acceptance is still open.
