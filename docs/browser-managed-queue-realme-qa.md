# Managed queue acceptance on a disposable Realme QA build

This records the verified offline results and the pending live acceptance plan. Do not start it until the remaining implementation is ready for Android acceptance. The debug package is `com.callcraftstudio.anything.releasecontinuation.qa`, with instrumentation in `com.callcraftstudio.anything.releasecontinuation.qa.test`. Do not install this over `com.callcraftstudio.anything` or touch the production app, its storage, or browser session.

## 1. Offline record, restart and dispatcher probe

Use the current matching GithubDebug QA and AndroidTest APKs. The instrumentation manifest must register `dev.fastsearch.android.BrowserManagedQueueProbe` against the tested application ID. Start with the fresh isolated QA app; the probe rejects existing download records, an active preview, a wrong target, or the wrong guard. Do not open the browser or enable the preview between these phases.

Replace `REALME_SERIAL` with the authorized phone's serial. From PowerShell, after confirming both exact QA packages are installed, run:

```powershell
$serial = 'REALME_SERIAL'
$qa = 'com.callcraftstudio.anything.releasecontinuation.qa'
$component = "${qa}.test/dev.fastsearch.android.BrowserManagedQueueProbe"
adb -s $serial shell am instrument -w -e guard synthetic-managed-queue-recovery -e phase seed $component
# Continue only if seed reports PASS.
adb -s $serial shell am force-stop $qa
adb -s $serial shell am instrument -w -e guard synthetic-managed-queue-recovery -e phase verify $component
```

Keep both PASS lines, Android version, and exact QA APK hashes in the QA evidence. This proves guarded legacy migration, cold reopening in a different process, mixed direct/HLS durable FIFO order, committed-prefix isolation, saved network/power constraints, per-job metering and shared dispatcher slots. It **does not** prove actual HTTP transfer, UI queue actions, real aggregate throughput, notification behavior, MediaStore publication or Wi-Fi failover. It does not access the network or publish any download. The three fixtures stay paused in this disposable app; never enable the preview in this seeded copy for the live part below, since the synthetic URLs are only metadata fixtures.

### December 4 observed offline result

The Realme RMX3741 on Android 15 passed 31 setup checks and 42 checks after stopping and reopening the exact isolated debug process. No HTTP request, shared storage publication, Wi-Fi change, or production package change was part of this result. The seeded QA copy is not suitable for the live queue checks below.

- QA APK SHA-256: afd80ab33bf4e91a180a79b1dbd697d66fade460c8c6706e37ab8ebc7060ebc6
- AndroidTest APK SHA-256: fd2dae3ca4950a3c8e4f57ab4ed89be8714ed2c85a3462f4aea41da16a36a3fa

## 2. Foreground queue and aggregate limit on the Realme

Use a separate exact debug package with no phase 1 fixtures. Leave the original seeded QA installation and production data intact; do not reset either package. The in-memory rate probe uses com.callcraftstudio.anything.managedqueueqa.fresh. That target has not been enabled for live queue transfers. Use only controlled or explicitly authorized public HTTPS fixtures, with no credentials: two distinct direct files large enough to overlap (known length, stable strong ETag and byte-range support) plus one finite clear HLS fixture with a known output duration and expected audio/video tracks. Record the direct sizes and SHA-256 values before testing. Never use private streams, signed account URLs, or actual customer files. If tests affect connectivity, obtain permission to toggle Wi-Fi and record and restore its initial state. Do not turn on mobile data or use chargeable data just to run this test.

1. Open normal Anything Browser, then **Download settings → Managed queue preview**. Set the simultaneous limit to two. Add direct A, HLS B and direct C, in that order, through their confirmation screens. Verify A and B progress together, C stays queued, and the activity and notification targets refer to the exact job chosen. Lower the limit to one while A and B run; neither existing worker should be killed and C must not start until capacity really opens. Raise it back to two and verify C starts only when one slot settles.
2. Repeat with enough bytes still pending to compare a sustained shared speed cap with two active Anything jobs. Measure the combined accepted payload over a steady interval, not instant socket bursts; document the configured cap, interval and measured total. If available, compare against the same two transfers with shared mode off, separately. Android DownloadManager is outside the Anything cap.
3. In the managed queue controls choose **Pause managed jobs** while two jobs run and a third is queued. Verify neither running job advances after its current safe pause boundary and the third does not start. Choose **Resume managed jobs** and confirm only eligible held jobs restart in FIFO order within the cap. Keep any expired or quota-blocked job held for individual review. In parallel, put one harmless item on the Android Compatibility path to verify that bulk managed actions cannot pause, start, or cancel the platform row.
4. With an approved real-device Wi-Fi-only case staged partway (strong ETag), disconnect and reconnect Wi-Fi within the agreed test window. Confirm both Anything jobs stop advancing while network conditions are not satisfied and never switch this test to cellular. Verify resuming preserves the same job IDs and prefixes. Repeat across an exact-QA-package process stop; reopening may list restored jobs but must not start them until review.
5. Complete the authorized fixtures and check each direct file's byte length and SHA-256 against the supplied original. For HLS, verify complete duration and expected audio/video tracks and reopen the result in Anything; do not expect remuxed output bytes to match the raw HLS segments. Verify only intended QA files are present; check that a private-window attempt cannot add a managed job and that old notifications do not silently retarget another ID.

Keep concurrency, global speed, bulk actions and Wi-Fi rows unchecked until their actual phone criteria pass. This is not a production signing, lint, upgrade, or publication test.

### December 4 observed Android rate-limiter result

A new debug-only `com.callcraftstudio.anything.managedqueueqa.fresh` installation on the Realme RMX3741 passed `BrowserSharedRateProbe` with raw Android result code `-1`. Two simultaneous production limiter wrappers accepted exactly 4 MiB of generated data across two phases. With 512 KiB/s per job, the combined rate was 1,014.5 KiB/s; switching those same open streams to a single shared 512 KiB/s limit reduced it to **511.9 KiB/s**. The test also verified the 32 KiB paced read bound. It opened no socket, wrote no Downloads file, and did not alter the phone's network settings or regular Anything install (1.0.3, build 7).

- QA APK SHA-256: `481e17a63b3857dc19cde0789da3a92159feeaa5d298763f10a841f2aaba2532`
- AndroidTest APK SHA-256: `450b6fbef6c54601f13a91258a435659129a563cf408559b86a5048eafc42231`
- Rerun only for the exact QA package: `adb -s REALME_SERIAL shell am instrument -w -r -e guard offline-shared-download-rate com.callcraftstudio.anything.managedqueueqa.fresh.test/dev.fastsearch.android.BrowserSharedRateProbe`

This proves the limiter's Android pacing, not live mixed direct/HLS transfer, queue admission under real load, or notification actions. Those checks remain open. Use verified, pinned and size-bounded HTTPS fixtures before any live run; no existing supported HLS fixture has been established for that run.

### December 4 observed Android worker and notification-routing result

Fresh Android 15 QA package `com.callcraftstudio.anything.managedroutingqa.fresh` passed **32 checks**, raw Android result `-1`. Two real dispatcher workers overlapped with synthetic in-memory work. The third remained unreserved at limit two, both active workers remained alive after reducing the limit to one, and the next slot opened only after settlement and increasing the limit. Two distinct UUIDs with exactly the same Android request code received distinct system PendingIntent tokens for opening a download, reviewing a cancellation, refreshing a link, and pausing. A route with a mismatched job extra or foreign URI was rejected.

No PendingIntent was sent, no notification was posted, and no socket or foreground transfer ran. The browser and service now check that the route URI and job ID agree before selecting an individual job; existing app-generated notifications already include both. Existing phone apps, data, and radio settings stayed untouched.

- QA APK SHA-256: `719ba21b637e2d0a6b598f363c918e95eb4719321a3e63e7d294a38f9d6b5a6a`
- AndroidTest APK SHA-256: `f034ea0640d5d87493a6c5bf6c79a893a07e6ba5961f24b6326d39bc330e48d6`
- Rerun only if needed: `adb -s REALME_SERIAL shell am instrument -w -r -e guard offline-managed-routing com.callcraftstudio.anything.managedroutingqa.fresh.test/dev.fastsearch.android.BrowserManagedRoutingProbe`

### Live mixed-transfer fixture preflight (not an Android result)

- B candidate: [Mux clear 240p Big Buck Bunny media playlist](https://test-streams.mux.dev/x36xhzz/url_2/193039199_mp4_h264_aac_ld_7.m3u8), documented by the [HLS.js basic demo](https://github.com/video-dev/hls.js/blob/master/demo/basic-usage.html). Big Buck Bunny © 2008 Blender Foundation, [CC BY 3.0 attribution](https://peach.blender.org/about/). The original ending credits must remain intact. Playlist SHA-256 `65877c925f22abb0353e92d91a1026168a41871a75b2dac7c11594d821533417`, 634.634 seconds, 64 relative TS segments, no encryption, map, byterange or discontinuity tags. HEAD confirmed exact positive lengths and strong validators on 64/64 segments, 22,418,060 bytes combined (100,580–612,880 each), with no redirects. Exact pins saved in the local ignored QA evidence folder. No segment body was fetched. A future run must reject changed paths, ETags or lengths; header preflight alone is not a byte-integrity assertion.
- A candidate: [Samplelib 15-second MP4](https://samplelib.com/mp4/sample-15s.mp4), [test-use license](https://samplelib.com/license.html). HEAD showed 11,916,526 bytes, strong ETag `"c319f8f2ee26f1471fedcde0d2ff7575-2"` and range support. A 16-byte range also returned HTTP 206 with the expected validator and offset. Exact bytes were downloaded once on the desktop and SHA-256 matched b0e9bdf0f8b8f589114fc9fcfd574e5233a219e826c97d6f00684079e140bdfc. C: [Samplelib 5-second MP4](https://samplelib.com/mp4/sample-5s.mp4), 2,848,208 bytes, ETag "8cd0e9af15f4baaafe9dfe98ace8b886", matching HTTP 206 preflight; full desktop SHA-256 05bd857af7f70bf51b6aac1144046973bf3325c9101a554bc27dc9607dbbd8f5. A/B/C advertised bodies total 37,182,794 bytes before retries and protocol overhead.
- Keep combined planned fixture traffic within a fixed total budget (for example 42 MiB incl. overhead/retries), validate Wi-Fi-only transport throughout, and stop instead of retrying if the source changes. The offline routing target remains separate and is not enabled for live transfers. BrowserManagedLiveProbe targets the distinct managedliveqa.fresh debug app and installs a one-run fixture lease before opt-in. Unpinned URLs are refused before DNS; response status, lengths and validators are checked before transfer body handling. The lease cannot be reused or reopened in the same process. Use the staged device run below for actual transfer and notification consumption evidence. Do not enable or run the older package containing seeded records.

### December 4 first protected live Realme run

The exact fresh `com.callcraftstudio.anything.managedliveqa.fresh` pair assembled and passed lint; app SHA-256 `f4500e01e5e0ebafd9d1d8c830c56509d68e300c0ffaedcf3f562b670531d3f2` and test SHA-256 `8c16ae918bccd2f4e72633e50700df4cd07839e7d944c03ca805582862bd2b1d`. Package-only notification permission was enabled in Android's regular settings after the device refused shell permission grants.

On validated Wi-Fi with Airplane mode on, the probe fetched the exact pinned media playlist and admitted actual A/direct, B/HLS and C/direct jobs. Both A/B received payload concurrently, and C did not start while their two reservations were occupied. The measured independent aggregate baseline was **423.0 KiB/s**, below the 745 KiB/s minimum for a sound comparison against a 512 KiB/s shared cap. The probe cancelled its own jobs without a cleanup error, before shared-mode measurement, tapping notifications, cap transitions, or output completion. This is a concurrency observation, not a full queue acceptance or speed-limit pass. Airplane mode OFF, Wi-Fi enabled and regular app 1.0.3 build 7 were verified after the run.

### December 4 protected live retry: rate, notification routes and admission proven; output not complete

The fresh isolated com.callcraftstudio.anything.managedliveqa.retry pair installed on the Realme RMX3741. App SHA-256: 4cc140f8dca2e3ccd4ce6b20d3aeb58a496e759d91ba19a37e3c32b34503c526; runner: 994d875db9bb9e8d85391d7843a43225c276f87a8ebc393733d78164851e8cfe. Notification permission was enabled only for that package through Android's per-app settings.

- At the two-job setting actual direct and pinned HLS transfers progressed and C waited. Aggregate rates: **855.3 KiB/s** per-job paced, **500.6 KiB/s** with one shared 512 KiB/s setting. The live cap comparison passed.
- Both real, published notifications supplied different Open PendingIntents. Sending each actual Open action selected its exact still-running job. Lowering the limit to one preserved both active jobs; C stayed held when A settled and B still occupied the one slot. Raising back to two admitted and advanced C beside B.
- The final wait for completed, settled outputs timed out before length, hash and track verification (raw Android result 0). This does not prove final files, the full release matrix, or the debug-only feature in production. The fixture folder was empty after cleanup. Airplane mode OFF and Wi-Fi enabled were verified afterward.
- Local raw test evidence: app/build/qa-acceptance/2026-12-04/managed-live-retry/realme-raw.log. Do not rerun this one-use package or clear it to reuse it; diagnose the output-settlement stage before using another fixture target.
