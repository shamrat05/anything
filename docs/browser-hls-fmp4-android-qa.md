# Public fragmented HLS Android verification

The player and downloader are separate. Seeing a video play in one website does not establish that its playlist is public or that Android Anything can save it. This path handles finite, clear, same-origin VOD with immutable initialization segments, whole MP4 objects, and supported AVC/AAC track layouts. It does not use a site's sign-in credentials. Live, protected, signed, cross-origin, changing-init and byte-range playlists remain outside this path.

On the detected-media review, **Check public playlist** is an explicit retry for a captured fMP4 format rejection when the exact URL qualifies as public. It does not change the selected quality or initiate a download. A separate save confirmation remains required. A direct video-only export is labeled as such.

## Isolated Android fixture

Build the GitHub Debug app and test APK with `-PfastsearchApplicationId=com.callcraftstudio.anything.hlsspike.fresh`. This is not the user’s installed release. The `BrowserHlsFmp4Probe` guard is `synthetic-clear-fmp4-av`. It is restricted to the exact application and test IDs and checks the Android UID.

The test transport serves only bundled synthetic AVC/AAC assets; it opens no network connection. It verifies manifest selection, exact media requests, saving a published MP4, reading AAC in the second half, and decoding a late video frame using Android. It also checks that the completed notification's intent resolves the exact published URI without an active job and fails safely after the probe deletes only that identified fixture. This verifies routing, not a tap on Android's notification shade.

Do not run this over a production package or while the phone is in another app. A site protected by a browser challenge is not a fixture. Do not claim that unidentified site works just because a synthetic sample passes.

## Realme result, 4 December 2026

Android 15 passed 19 checks (instrumentation result -1), including the complete synthetic AVC/AAC export, second-half audio data, a decoded late frame, exact saved-file routing, and rejection after the owned fixture was removed. Evidence: app/build/qa-acceptance/2026-12-04/hls-fmp4-completion/realme-raw.log. The built-in MP4 test was offline; no claim about playback or download on the reported website or a notification-shade tap.

The two APKs were installed only into the existing isolated com.callcraftstudio.anything.hlsspike.fresh and its instrumentation package. The real com.callcraftstudio.anything installation was not updated.

## Same-site browser capture

The browser can now offer **Check this site’s stream** for an explicitly detected clear fragmented playlist when the current page, captured playback origin, selected canonical playlist, and all reviewed audio/video resources share one HTTPS origin. Quality selection is retained; saving requires a separate confirmation. The restricted check and transfer do not follow redirects, supply cookies or authorization, or accept signed URLs or protected sample entries. Existing public HLS and MPEG-TS workflows remain separate. Sites with a cross-site streaming host, unsupported media, encrypted streams, or credential requirements are not guaranteed to work.

The offline fixture rejects a public request with HTTP 404, constructs the existing origin-only browser request for the authorized synthetic origin, then stages an eligible captured AVC/AAC playlist. Protected, tokenized, foreign-origin, cookie/auth-dependent, and denied responses are rejected. Host verification: 80 fMP4 checks and 94 + 27 + 131 existing HLS checks. The isolated Android runner accepts guard synthetic-clear-fmp4-capture for the captured path, alongside synthetic-clear-fmp4-av for the public path. Test data is bundled and never touches the reported website. Android runtime proof for the captured variant is separate from the earlier public result.

The Realme captured-stream fixture passed 22 checks (instrumentation code -1), including saving and reading the synthetic AVC/AAC file. Raw: app/build/qa-acceptance/2026-12-04/captured-fmp4/realme-capture.log. The user-reported page showed four HLS entries in the updated test app (adaptive, 2160p, 1080p, and 720p); no movie transfer was started or verified.
