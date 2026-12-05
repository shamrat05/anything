# Live DASH QA acceptance (not yet passed)

The [offline Android probe](browser-dash-offline-android-qa.md) exercises validation, muxing, saving and native preview with in-memory synthetic data. It cannot complete the separate public HTTPS browser-export requirement. This procedure is for the isolated `com.callcraftstudio.anything.releasecontinuation.qa` debug package only, never for the regular app or release channel.

## Public candidate check, December 4, 2026

The [DASH-IF simulator's VoD list](https://livesim.dashif.org/vod) publishes a [10-second Namibia test MPD](https://livesim.dashif.org/vod/ads/namibia_ad/manifest.mpd). The Windows host retrieved that exact MPD via credential-free, no-redirect HTTPS (HTTP 200, `text/xml; charset=utf-8`, 1,697 bytes; SHA-256 `5b70501d2603d02140bcaa2ce3c34262b2e226611c16194d9d29ced59c7e3a94`). It advertises same-origin AVC video (lowest variant V1, 640x360) and AAC-LC audio (A), both finite.

The original bytes first failed at the XML precheck because of a generated comment. The narrowly extended planner now accepts that exact unchanged hash and lists V4, V2, V1 and A. Only bounded inert XML prolog comments and the validated, discarded standard MPD metadata were added. DTDs/entities, in-document comments and unsupported playback tags remain rejected.

**Namibia still cannot pass the positive Android acceptance.** Both exact complete initialization responses begin with `ftyp`, `free` and `moov`. The fixture also uses `moov/udta`, track edit lists (`edts`), and audio sample grouping (`sgpd` in the initialization table and `sbgp` in an audio fragment). These do not match the strict fragment validator, which was not modified. Edit lists and sample grouping can affect the decoded result; they cannot be treated as inert just to accept this fixture. On the tested Windows route all five lowest-quality video fragment responses advertised valid HTTP 200 and fixed sizes, but their payloads stalled before the declared Content-Length. This is host evidence, not evidence that the phone would see the same network behavior.

Other screened public candidates were not exact substitutes: Shaka's clear Angel One uses `SegmentBase` and text representations; its Heliocentrism sample is multi-period with WebM. DASH-IF's 8-second low-delay fixture has multiple video and audio adaptation groups, and the short Gotland fixture's lowest video initialization repeats the unsupported `ftyp, free, moov` layout. The screened Axinom clear vector lasts over 12 minutes; the Qualcomm multi-rate fixture lasts nearly 10 minutes, uses open-ended timeline repeats, and advertises a non-AAC-LC track. Public asset listings are not a license to republish samples. These checks used only their published sources; no samples were republished or run on an Android device.

Do not rewrite a public MPD, split its file list, ignore restrictions, swap the transport, or count a failure as an end-to-end pass.

## Positive fixture preflight

Use a fixture the project has permission to download privately, preferably the exact project's own generated 2-second AVC/AAC test media, made available at an explicitly approved, project-controlled public HTTPS origin. **Do not upload or publish anything as part of the offline preflight.** Do not use a URL shortener, redirect, authenticated attachment, expiring query URL, local/private IP, custom root certificate, or cookies. A successful browser preview by a web player alone does not show that Anything supports the manifest or its boxes.

On a host, obtain only the MPD and the two selected tracks' initialization/segment files into fresh scratch. Use the original paths, relative to the HTTPS origin. Confirm the unmodified responses have status 200, accepted MPD/media MIME type, nonzero fixed Content-Length, and no content encoding, redirects, authentication, or response cookies. Host checks and device checks are separate.

The following **does not make network requests**. Provide the exact HTTPS URL and the absolute path to the scratch snapshot:

    bash scripts/check-browser-dash-live-fixture.sh <exact-https-mpd-url> <snapshot-root>
    bash scripts/check-browser-dash-live-fixture.sh <exact-https-mpd-url> <snapshot-root> <video-id> <audio-id>

The first command checks the production planner and lists selectors. The second validates both complete track files with the production fragment/stage validators; it caps fixture duration at 30 seconds, selected media at 30 objects and 8 MiB total. The generated two-second fixture passed the second command offline: two AVC fragments, one stereo AAC fragment, 5 objects and 77,896 selected bytes.

## Realme UI, public HTTPS and saved bytes

1. Verify the exact debug QA application and device. Set airplane mode on yourself, then use one stable, validated direct Wi-Fi connection without cellular, VPN or proxy. Never alter system sign-in, volume, notifications, or global settings for this check. Confirm the QA managed-downloads preview is ready, no transfer is running, and the QA app's existing data cap allows the small fixture. Abort if the device route changes.
2. Open the browser's **Export public DASH (QA)** menu item. Enter the exact approved MPD URL, tap **Review address**, and confirm the displayed canonical URL. Cancel once before **Inspect manifest** and check that no output or download card appears. Reopen and tap **Inspect manifest**; record the duration and displayed variants. At this stage media has not been approved and no saved output should exist. If an operator controls the server, its own request log can additionally confirm the manifest-only phase; UI alone cannot attest to server logs.
3. Select the preflighted video and audio. Pick a unique filename, review the exact filename and QA download location, then tap **Export MP4**. Keep the sheet open; verify progress and that exactly one new finished item with that filename is created.
4. Open that item in the real Downloads view. Confirm the native viewer opens the exact result, AVC and AAC are present, and the expected duration and a late frame are available. Prefer the already-verified paused native preview path; do not alter phone-wide volume or take user media focus. Save the screenshot/instrumentation evidence separately if useful; remove only the uniquely named QA artifact when the proof is recorded.
5. Record device/OS, exact QA APK hash, public URL, manifest SHA-256, selected IDs, bytes/duration/track result, and any regression. Keep the release row open if the approved hosted fixture, route, app menu, review, transfer, or preview cannot be verified.
