# Browser media diagnostics acceptance

## Realme reproduction

On 4 December 2026, public playlist inspection was checked on a Realme Android 15 using the isolated Anything test app. The user-supplied page played in WebView and the Anything picker showed four HLS entries. Selecting the 720p entry opened the existing public playlist review. After explicitly confirming a manifest-only check, the app showed HTTP 404. Independent anonymous checks of both the master and selected 720p playlist addresses returned HTTP 404. This establishes a failure before saving, but it does not establish why the upstream server gave that response. No file or media segment was saved by this reproduction.

## Use the report

In the Video downloads picker, select **Start one-attempt diagnostics**, then reproduce the problem for one item in the same picker. Reopen Video downloads if the error closes the picker; select **View media diagnostics**. Review the report before using Copy. The app does not upload reports.

The report separates Detection, HLS entry/master/selected variant/audio inspection, Review, Transfer, Verify, and Save. The direct-file transfer path reports HTTP response, transfer, verification and save. Reports use only fixed event codes, bounded HTTP status numbers and bounded counts. No domains, raw URLs, query parameters, filenames, cookies, headers, tokens, browsing history or raw exception text are recorded. The one-attempt trace expires after 30 minutes or is cleared manually or when its browser activity finishes. It cannot be started or viewed from a private tab. This does not expand downloader access.

## Evidence and limitations

- The standalone BrowserMediaTrace host test verifies stage/status reporting, bounded events and integer data, concurrent recording, and erasure.
- Direct transfer host regressions: 47 lifecycle/rate/route, 112 protocol and 20 folder checks.
- The Android BrowserHlsFmp4Probe exercises the same job with bundled AVC/AAC media, verifies that the emitted report separates transfer, verification and save, and checks that it contains no address or generated filename. Read the exact Android runner result before marking this verification passed.
- A diagnostic report is not a support promise for arbitrary sites, streaming sessions, protected media, or servers that decline to return the public playlist.

The integrated isolated Android build passed 21 Realme checks, including the real saved-file path and the new privacy/stage assertions (instrumentation code -1). Raw: app/build/qa-acceptance/2026-12-04/media-trace/realme-raw.log. A UI exercise of the new support sheet on the reported site remains pending; the HTTP 404 was reproduced on the phone before installing the report build.

Live UI verification: reopened the same page in the updated test browser on the Realme, enabled one-attempt diagnostics, selected 720p, and used the playlist-only check. The visible report showed CAPTURED_HLS count=4, captured master HTTP 200 and captured variant HTTP 200, then variant CAPTURED_FMP4. The explicit public retry reached INSPECT_MASTER NOT_AVAILABLE http=404. There were no transfer or save events and no URLs, headers or user data in the report. This separates the current captured fMP4 support boundary from the upstream public response and does not establish why HTTP 404 was returned.
