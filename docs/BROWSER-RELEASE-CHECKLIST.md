# Anything release checklist

**Progress on December 4:** 152 of 172 items complete. 20 remain. The Android 15 emulator passed 673 browser assertions and 32 HLS publication checks. It verified the Bangla download flow, background audio after removing the app from Recents, theme imports, Firefox handoff, and per-download and daily transfer limits. Android 16 passed 32 private browsing checks and recovered an interrupted private profile on startup. The Realme verified 720p playback with stereo audio, native decoder fallback, parallel download connections, and restart behavior for files without a strong validator. The Windows client passed its interface and transfer tests on Windows 11.

Checked items record an observed pass on the device identified in each row. **In build** means the test APK contains the implementation. **Partial** means the implementation or validation covers part of the requirement. **Open** means implementation remains. A visible control alone does not count as a pass.

The December 1 APK and Android test sources compiled. Host checks passed for direct transfer integrity, pause and resume, HLS planning and transfer, shared speed limits, scoped routing, backup round trips and malformed input, media capture, tab recovery, and browser controls. The pinned stock Android Downloads and backup probe subsequently passed 26 assertions, including publishing both files when Android assigns a filename suffix.

On December 2, build 8 downloaded two public MP4 fixtures on the Android 15 Realme into the configured `Downloads/Anything-QA-Dec02/Videos/` folder. Both SHA-256 hashes matched the source files. The native preview played the AAC sample while Android reported active stereo output on the speaker. The guarded Android HLS probes passed 16 publication and rollback checks and 13 discovery and cancellation checks with synthetic fixtures.

## Continue development

Check out the `anything-browser-downloads` branch to continue from this snapshot. The branch contains the implementation and the complete checklist. Keep the device verification statuses open until the corresponding acceptance checks pass.

The Android build uses JDK 17 or newer, Android SDK Platform 36, Build Tools 36.0.0, and NDK 28.2.13676358. Use x86-64 Linux or WSL on Windows for the native build. Set `ANDROID_HOME` to the Linux SDK folder and run from the repository root.

```bash
bash scripts/build.sh :app:assembleGithubDebug -PfastsearchApplicationId=com.callcraftstudio.anything.captureqa.fresh
```

The APK is written to `app/build/outputs/apk/github/debug/app-github-debug.apk`. The test package uses its own application ID so it can be installed alongside the release app. Use the same signing key for updates to an existing test install.
## Release gates

| Requirement | Result |
| --- | --- |
| [x] Build and install the isolated test APK | Debug variant compiled and installed as a separate app. |
| [x] Find the request that supplies HLS on the comparison page | A debug WebView on Android 15 loaded the supplied episode on `gogoanimes.dk` and its nested player frames. The network trace identified three HTTP 200 playlist responses with `application/vnd.apple.mpegurl` from `fetch.nexabloom.top`. Anything listed six choices and its native player opened the 360p variant with AVC and AAC decoders. |
| [x] Match the capture count on the exact page | Realme showed 42 unique media choices and played the episode. |
| [x] Complete a transfer and reopen the saved video on the Realme | The full episode saved and rendered in Anything’s native preview. |
| [x] Diagnose silent playback of the completed exact-page MP4 | The saved AAC samples contained several ADTS-framed access units apiece. Anything’s preview did not sustain mixer output on the original 720p file. After repacking the existing 720p file, the Realme mixer reported an active, unmuted stereo track. |
| [x] Use native hardware playback for the 720p browser stream | Realme opened the selected 720p HLS variant in Play in Anything and used the MediaTek AVC decoder with active stereo AAC playback. |
| [x] Verify the completed 720p MP4 | The verified Realme build saved all 712 segments as a 197,957,741-byte MP4 at 1280 × 720. Its entire decoded stereo waveform matched the original audio. The Realme preview consumed stereo frames on the built-in speaker without a repair pass. |
| [ ] Merge into main for release | The December 3 build 8 candidate from the Android source at `22c63f4` passed Standard and Play release lint, package and permission checks, signature verification with the published certificate, and 16 KiB alignment for four native ABIs. Each signed APK installed over its published build 7 edition in a fresh emulator and reopened its pre-upgrade bookmark. The Realme comparison retest opened 720p with active stereo AAC audio. Merge and GitHub release remain pending for the completed checklist. |

## Browser and Page actions

| Function | Status | Acceptance check |
| --- | --- | --- |
| [x] Three-dot Page actions | Realme pass | Opened from the toolbar in Anything’s compact bottom sheet. |
| [x] Submenu Back button | Realme pass | Returned from Page tools to Page actions using its header button. |
| [x] Android Back in nested menus | Realme pass | Returned from Browser settings to Page actions using Android Back. |
| [x] Address bar | Realme pass | Typed an HTTPS address and verified the requested page loaded in the browser. |
| [x] Google search | Realme fixture pass | Submitting a phrase from the address bar passed the expected Google search URL to the WebView. |
| [x] Back | Realme pass | Returned from the second public test page to the first in the same tab. |
| [x] Forward | Realme pass | Returned to the second public test page through the same tab’s history. |
| [x] Reload and stop | Realme and Android 15 emulator pass | Reload passed on Realme. The emulator stopped a delayed public HTTPS response before its headers arrived, kept the previous document, and rendered a subsequent page normally. |
| [x] Pull to refresh | Android 15 emulator pass | A downward swipe from the top reloaded the same URL. An upward scroll moved the page without reloading, and a horizontal swipe at the top preserved the current page. |
| [x] New tab | Realme pass | Added a blank tab and the count changed to two. |
| [x] Tab list and selection | Realme fixture pass | The picker listed both fixture pages. Selecting the other tab restored its original page and WebView. |
| [x] Tab search | Realme fixture pass | Separate queries matched a domain and a page title. An unrelated query showed the empty state. |
| [x] Close any tab | Realme pass | Closed the background test page with its own button. The blank tab stayed active. |
| [x] Close current tab | Realme fixture pass | Closing the selected tab removed its view and restored the adjacent page. |
| [x] Duplicate current tab | Android 15 emulator pass | Duplicated an eligible public page into a second tab, pressed Go to confirm, and saw the same HTTPS page render there. |
| [x] Reopen closed tab | Android 15 emulator pass | Closed the active test tab, reviewed its exact HTTPS address, and reopened it as a fresh page in the same browser session. |
| [x] Persist open tabs | Realme pass | Restarted the process and recovered two tabs, including the test page and the selected blank tab. |
| [x] Remember tabs and exit | Realme pass | Exited through the tab sheet, force-stopped the app, and verified the saved tabs were restored on reopen. |
| [x] Exit browser | Realme fixture pass | The exit action closed the browser activity and returned focus to Anything home. |
| [x] Persistent browsing history | Realme pass | The visited test page remained in History after process restart. |
| [x] Search browsing history | Realme pass | A visited domain matched, and an unrelated query showed the empty state. |
| [x] Clear browsing history | Android 15 emulator pass | Cleared an observed history entry through the confirmation sheet and verified the list was still empty after restarting the signed app. |
| [x] Pages in this tab | Android 15 emulator pass | In the same tab, Earlier returned to the previous HTTPS page and Later returned to the following page. The browser kept both tabs open. |
| [x] Clear browsing data | Realme and Android 15 emulator pass | The Realme confirmation closed tabs and cleared history, the fixture cookie, and site storage. An Android 15 emulator check found a unique HTTPS response in WebView's HTTP disk cache before the confirmation and verified its eviction afterward. |
| [x] Private browsing | Android 16 emulator pass | Private tabs shared their own WebView profile while normal cookies, site storage, tabs and visit history stayed separate. Private downloads are unavailable, so the normal queue gained no jobs or entries. Closing the last private tab cleared its cookies and reopening started empty. A separate cold-start check deleted an interrupted profile. WebView 124 on Android 15 kept the user in the regular browser when full isolation was unavailable. |
| [x] Browser shortcut to Downloads | Realme fixture pass | The browser toolbar opened Downloads, and Back to browser returned to the same page and tab. |
| [x] Add bookmark | Realme pass | Saved the public test page from the bookmark sheet and reopened it. |
| [x] Bookmarks list | Realme pass | Selected the intended bookmark and confirmed the destination loaded. |
| [x] Bookmark all tabs | Realme fixture pass | Repeating the bulk action stored exactly two eligible open pages without duplicates. |
| [x] Add home shortcut | Realme and Android 15 emulator pass | The Realme launcher pinned the shortcut with the intended HTTPS address. Tapping a pinned website tile on the emulator opened Anything from a cold process and rendered the exact saved HTTPS page. |
| [x] Add browser shortcut | Realme fixture pass | Pinned a site from Page actions, found it in the address field and removed it from Pinned sites. |
| [x] Address-bar suggestions | Realme fixture pass | The focused address field showed a pinned site and a recent visit. Partial text narrowed the list. |
| [x] Capture audio and video | Android 15 emulator pass | Turning capture off hid the controls on a public HLS page. Turning it on reloaded the page and restored six media choices. The selected 480p rendition saved with an AAC stereo track. |
| [x] Captured media popup | Realme pass | The exact page showed 42 in the toolbar. The button opened the picker with HLS and subtitle choices. |
| [x] Picker file sizes | Android 15 emulator pass | The MDN media picker displayed 835 kB for the 834,563-byte MP4 and 331 kB for the 330,618-byte WebM, matching HTTPS response lengths after rounding. The comparison player showed estimates for the 1080p, 720p, and 360p HLS variants and Size unavailable for the adaptive choice. |
| [x] HLS variants and subtitles | Realme and Android 15 emulator pass | The supplied episode exposed Adaptive, 1080p, 720p and 360p with two VTT entries on both devices. Native 360p played on the emulator and native 720p delivered AAC audio on Realme. The emulator saved the English captions as a 11,122-byte WebVTT file containing 173 cue timing lines. |
| [x] Page resources | Android 15 emulator pass | The hls.js demo listed its observed Mux resources. The device probe distinguished two resources with the same filename, reviewed the selected URL, kept the other tab's resources out of the list, and displayed signed resources without their query strings. |
| [x] Link grabber | Android 15 emulator pass | The page tools collected an archive and a subtitle into the download review. Cancel returned to the original page with no new transfers. |
| [x] Block ads | Realme and Android 15 emulator pass | Realme hid the fake notification-permission overlay and retained the verification fixture. The emulator blocked a matching ad-host request and hid an ad slot while leaving an ordinary stylesheet request and page content alone. |
| [ ] Manage ad filters | Partial | The Android 15 emulator imported and reviewed a text list, then verified source-domain URL patterns, an exact exception and scoped cosmetic hiding after Save. Hosts rules and site exceptions remain supported. Scriptlets, raw regex, other extension-only options, and third-party rule-set parity remain open. |
| [x] Pop-up blocking | Android 15 emulator pass | A scripted pop-up attempt left the original page and tab count unchanged. Touching a supported link that requested a new window opened its destination in a new Anything tab. |
| [x] External app blocker | Android 15 emulator pass | With the default setting enabled, touching a page's mail link did not open an app or show a review. After disabling the blocker, the same touch opened a review, and explicit confirmation delivered the exact link to Android's chooser. |
| [x] Scripted redirect review | Android 15 emulator pass | A gestureless cross-site script left the committed page visible and exposed a review that identified the destination. Stay here preserved the page. A user-tapped cross-site link and an actual HTTP 302 both opened their destinations without a review prompt. |
| [x] Per-site ad exception | Realme and Android 15 emulator pass | Realme added and removed a site exception. The emulator fixture verified that an enabled exception allowed the ad-host request and showed its ad slot after reload. Removing the exception restored both filters. |
| [x] Site settings list | Realme pass | Added a test-site exception, found it after process restart, removed it, and saw the default action return. |
| [x] Find in page | Realme fixture pass | Found both matching passages and navigated to the next and previous match. |
| [x] Desktop site | Android 15 emulator pass | Confirmed Desktop site and Android reloaded the current HTTPS page. Page tools then offered Mobile site, and confirming it returned to the mobile mode on the same page. |
| [x] JavaScript setting | Android 15 emulator pass | Reloaded identical fixture content after turning JavaScript off and on in Browser settings. The script changed the page title only when enabled. |
| [x] Browser dark mode | Android 15 emulator pass | Page appearance offers Follow app theme, Light and Dark. The browser probe verified the page's color preference and CSS updated in place while Anything's chrome, current tab, and document state stayed unchanged. |
| [x] Fullscreen assistance | Android 15 emulator pass | After arming assistance, the MDN HTML video requested fullscreen and Anything showed the HTTPS origin for review. Approving opened the real player with the native Exit fullscreen control and origin visible. Exit returned to the original page. |
| [x] Picture-in-picture | Realme pass | Android put the native HLS player in a pinned window, continued delivering stereo frames, and expanded back to full playback from the system control. |
| [x] Background playback | Android 15 emulator pass | In the native HLS player, Listen in background started an Android media session and notification. Audio continued after the browser task was removed from Recents. The media controls paused the audio, resumed at the same position, and stopped the session and notification. |
| [ ] Translate page | Open | Translate a page and switch back to its original language. |
| [x] Reader mode | Android 15 emulator pass | The native reader displayed both fixture passages and Done returned to the same browser page. |
| [ ] View page source | Partial | The emulator confirmed the view shows the current DOM markup. Original response bytes are open. |
| [x] View source in another app | Android 15 emulator pass | Android’s share chooser received the exact markup displayed in the current page source view. |
| [x] Print page | Android 15 emulator pass | The selected browser page opened Android Print with a one-page preview. Returned without submitting a print job. |
| [x] Save page | Realme and Android 15 emulator pass | The Realme reopened a readable text snapshot after restart. The Android 15 emulator saved and reopened the page layout, including a styled panel and its image, with scripts, network and file access disabled. Removing the saved page also removed its private archive. |
| [x] Saved pages | Realme pass | Saved a test snapshot, reopened its original text from the native list after process restart, and verified removal. |
| [x] Open in another app | Android 15 emulator pass | Page tools reviews the exact HTTPS address before requesting Android's chooser for any registered app that can handle it. The device probe confirmed the chooser received the address without a preset app or extra data. Cancel preserved the current tab. |
| [x] Copy link | Android 15 emulator pass | The confirmation showed the current fixture address, and the clipboard received the exact URL. |
| [x] Copy all tab links | Android 15 emulator pass | The clipboard held both fixture addresses exactly once in their tab order. |
| [x] Open clipboard links in tabs | Android 15 emulator pass | Cancel left the existing tabs alone. Confirm added both unique reviewed HTTPS destinations, with no duplicate tab or tab for the unsupported address. |
| [x] Share link | Android 15 emulator pass | The review showed the selected tab’s HTTPS address and Android’s share chooser received that exact address as plain text. |
| [x] Share link to browser | Android 15 emulator pass | The Share link review offers Open in browser. The Android chooser received the reviewed HTTPS address with no extra data or grants. The current tab remained open. |
| [x] QR scan | Realme fixture pass | Decoded a synthetic HTTPS QR from an image, displayed the destination for confirmation, preserved the open page on Cancel and submitted the address on Open link. |
| [ ] Custom DNS | Open | Validate the resolver setting and its behavior across both browser and downloads. |
| [ ] Password manager | Open | Integrate an appropriate credential provider and verify origin separation. |
| [ ] Import cookies | Open | Verify intentional, site-scoped import and removal. |
| [x] External sign-in | Android 15 emulator pass | Page tools let the user choose a browser for sign-in. Firefox opened the reviewed HTTPS address without the original query or fragment in a Custom Tab. Android Back restored the original Anything tab with both intact. Any resulting sign-in session belongs to the selected browser. |
| [x] Userscripts | Android 15 emulator pass | Installed a local script disabled, reviewed its content and enabled it explicitly. It ran on the selected HTTPS origin and did not run on another host or port. Disabling and removing it prevented further execution. |
| [x] Browser settings | Android 15 emulator pass | Toggled media capture, Keep toolbar visible, and Block ads off and back on. The saved values matched the controls. The toolbar remained visible after scrolling with its setting enabled. |
| [x] Browser About | Realme fixture pass | Browser settings opened About with the app version, build number and installed WebView version. |

## Download manager and native files

| Function | Status | Acceptance check |
| --- | --- | --- |
| [x] Download status tabs and counts | Android 15 emulator pass | During a live transfer, Active reported one job. After three files finished and another link was refused, All showed four, Active zero, Finished three and Errors one. Finished and Errors showed their matching entries. |
| [x] Dedicated Downloads header | Realme pass | Opened Downloads with its own header, without losing the browser tab. |
| [x] Per-download three-dot menu | Android 15 emulator pass | The item menu paused, resumed and refreshed a live public HLS transfer. Completed-file actions were also checked after restart. |
| [x] Copy download link | Android 15 emulator pass | Finished download source actions survived restart. Copied the live HLS job’s link and pasted it back into download review, which showed the exact selected rendition address. Older files can lack source metadata. |
| [x] Open download link | Android 15 emulator pass | The completed sample’s menu opened the browser to its exact original HTTPS address. |
| [x] Share file | Android 15 emulator pass | The action opened Android’s chooser. The guarded Downloads test verified the chooser’s read grant targeted the selected completed file and its original bytes after a same-name collision. |
| [x] Original filenames | Android 15 emulator pass | A GitHub archive with a server-provided name saved as `Hello-World-master.zip` and matched the source SHA-256. The public HLS transfer used the page title in `hls.js demo - 480p.mp4`. The publication probe also verified duplicate names keep both files. |
| [x] Download search | Android 15 emulator pass | A partial filename matched only the intended download, and Reset restored the other entries. |
| [x] Download sorting | Android 15 emulator pass | Verified newest-first, filename and largest-first order with three completed downloads, including two copies with the same source name. |
| [x] Download type filters | Android 15 emulator pass | Videos showed the three MP4s, including the Android-renamed copy, and excluded the failed binary download. Torrents showed no matching downloads and zero active jobs. Host checks passed for classification of all nine types. |
| [x] Download details | Android 15 emulator pass | The details sheet identified the collision copy by name and displayed Complete and its 21.66 MB size. |
| [x] Add link | Realme pass | Entered and approved a public archive URL. The finished file matched the server’s SHA-256. |
| [x] Paste links | Android 15 emulator pass | Pasted two HTTPS destinations plus a duplicate. The review listed each destination once. Cancel left the queue counts intact. |
| [x] Import links from a text file | Android 15 emulator pass | Selected an actual text file in Android’s Downloads picker. Review showed its two unique HTTPS addresses, excluded the unsupported URL and kept the queue intact on Cancel. |
| [x] Download progress notification | Android 15 emulator pass | Swiped Anything out of Recents and confirmed its task was gone. The same active notification advanced from 38% to 77%, then reported the saved 21,657,943-byte file. Its SHA-256 matched the source. |
| [x] Pause from notification | Android 15 emulator pass | Paused an active MP4 at 38% (8.4 MB) from Android’s notification shade. The percentage stayed fixed and Resume remained available. |
| [x] Resume from notification | Android 15 emulator pass | Resumed the same paused file from the notification, saw progress reach 77%, and verified the completed file matched the source SHA-256. |
| [x] Refresh link | Android 15 emulator pass | Paused at 44 of 64 segments, reopened the source via Refresh link, and approved the same 480p rendition from the fresh page. Anything verified the saved prefix, continued from segment 44, and published the complete MP4. |
| [x] Cancel transfer | Android 15 emulator pass | Cancel from the Anything download row and notification opened one Yes or No question. No kept the transfer running. The notification kept the staged file and checkpoint until Yes, which removed them and preserved the finished files. An active Android Compatibility row used the same confirmation. No kept the queued job, and Yes removed it. |
| [x] Open finished file | Realme pass | Reopened the complete HLS file in Anything’s native preview and saw rendered frames. |
| [x] Preview audio tracks | Realme and Android 15 emulator pass | Realme displayed the selected AAC track in the 1080p preview. The emulator opened an MP4 containing English and Spanish AAC tracks, switched the active track to Spanish, and successfully switched back to English. |
| [x] Native file browsing | Realme pass | The Downloads shortcut opened Anything Files at device Downloads. |
| [x] Rename finished file | Android 15 emulator pass | Renamed an Anything-owned published fixture with the app's download action backend. The file retained its source URL and opened with identical bytes. |
| [x] Visible Pause, Resume and Preview | Android 15 emulator and host fixture pass | One tap on the row paused a live transfer at 38% and one tap on Resume restarted from the retained progress. Host tests also verified a manual pause without a strong validator discards the unverified partial and explains that Resume starts again. Native preview previously opened a verified MP4 with Android's filename suffix. |
| [x] Download location | Realme and Android 15 emulator pass | Realme direct MP4s matched their source hashes in the configured Videos subfolder. The emulator kept a paused job in its original folder after a settings change, then saved a separate live 480p HLS transfer in `Downloads/HLS-QA/Videos/`. Browse saved files opened `HLS-QA`, and Anything Files showed the completed MP4 in Videos after enabling file access. |
| [x] Folder permissions | Android 15 emulator and host pass | Android granted persistent read/write access to a selected subfolder inside primary Downloads. The selection and grant survived a cold restart. A completed Anything transfer was saved inside the selected folder with a matching SHA-256. Clearing the selection retained the saved file. |
| [ ] Concurrent download count | Open | Limit simultaneous jobs and queue the rest. |
| [x] Parallel direct download parts | Realme Android 15 pass | The direct engine kept four HTTPS range sockets connected at once and completed without falling back to a single connection. The 21,657,943 published bytes matched the source SHA-256. |
| [x] Parallel HLS segments and ordered assembly | Realme and fixture pass | Three segment requests overlapped in the fixture and the bytes matched in playlist order. The app completed the real episode transfer. |
| [x] Fast mode | Android 15 emulator pass | Both switch positions survived a cold app restart. The same 480p HLS variant showed 848 × 480, 64 segments and 634 seconds with the setting on and off. |
| [ ] Automatic MP4 where supported | Partial | A split HLS file remuxed to MP4 with AAC stereo. A public HLS file with audio carried in the same rendition also produced a 65,971,583-byte MP4 at 848 × 480 with a 10:34 AAC stereo track on the Android 15 emulator. The 5 GB boundary still needs a full device test. |
| [x] Wait and retry HTTP 429 | Realme and fixture pass | The Realme download stayed visible at 107/712 segments and 56 MB, then retried automatically and reached 712/712. The fixture also validated a 120-second Retry-After value. |
| [x] Windows download manager | Windows 11 pass | The standalone client in `windows-downloads/` saved direct HTTP(S) files through its desktop interface. A controlled 6 MiB transfer resumed through a byte-range request after a restart, matched SHA-256, and kept an existing filename collision. Cancellation and history removal also passed. |
| [x] Speed limit | Android 15 emulator pass | The same 6,257,392-byte direct fixture took 13.81 seconds with the 512 KiB/s limit and 4.79 seconds uncapped, with source SHA-256 matches. The same 480p HLS plan reached 20% in 30.78 seconds capped and 21% in 12.81 seconds uncapped. Both saved HLS files had identical audio and video packet hashes. |
| [ ] Apply speed limit to all | Partial | Parallel range and segment sockets share the configured budget. The host test verifies the budget is shared between requests. Concurrent Anything jobs and device throughput measurement remain open. |
| [x] Smart download | Android 15 emulator pass | Download settings can defer a newly approved Anything transfer until power is connected. Direct and HLS jobs showed Waiting for charger at zero progress and started when plugged in. The direct job respected manual Pause and matched the source SHA-256. The HLS job continued after unplugging and published a 65,971,583-byte MP4 with the same audio and video packet hashes as the earlier verified transfer. The charger option survived backup and restore. |
| [ ] Wi-Fi only | Partial | The Android 15 emulator held a new transfer at zero on validated cellular, started it on Wi-Fi, and held 70% when Wi-Fi dropped. After a process restart it also retained the same 8,388,608-byte prefix and Wi-Fi restriction. Both recovered downloads matched SHA-256. The Realme Wi-Fi loss and reconnection checks remain open. Android DownloadManager transfers use the system path. |
| [x] Battery threshold | Android 15 emulator pass | With a 30% minimum, a transfer waited at 25%, supported Pause and Resume, and started at 60%. Dropping back to 25% held the saved 70% progress. Charging to 60% reconnected and published a file whose SHA-256 matched the source. A separate waiting download cancelled without publishing a partial. |
| [x] Advanced download method | Android 15 emulator pass | Android compatibility survived a cold restart and became the primary choice for public direct files. An Android-managed archive and a per-file Anything override both matched their source SHA-256. Returning to the default restored Anything as the preferred method. Captured media and HLS continue through Anything. |
| [x] Retry setting | Android 15 emulator and host pass | Interrupted a live resumable socket. With retry off the staged prefix stayed paused until manual Resume. With retry on the same saved prefix recovered automatically. Both finished files matched SHA-256. A live HTTP 429 with a 28-second Retry-After delayed the next request as requested. |
| [x] Auto-restart nonresumable links | Realme Android 15 and host pass | Forced a live disconnect on a fixed-length file with a weak ETag. With restart off the failed transfer cleaned its partial. With restart on it started again at zero and matched the expected SHA-256. Manual Pause clearly showed the restart and Resume also saved the exact file. |
| [x] Create empty file | Android 15 emulator pass | The opt-in Reserve space setting reserves private staging blocks before reading a known-size direct download. A 5,312,128-byte file had 5,316,608 bytes allocated while only 98,304 bytes were staged. The completed file matched the source SHA-256. The device probe also verified allocation failure and preservation of existing bytes. |
| [x] Wake lock control | Android 15 emulator pass | Android reported Anything’s CPU wake lock during transfer and finalization. It released on Pause, on a mid-transfer battery wait, after publication and after cancelling a running transfer. Resume acquired the lock again. |
| [x] Wi-Fi lock control | Android 15 emulator pass | Android reported an Anything low-latency lock during a foreground HLS download over Wi-Fi. Pause released it. Android 14+ limits the effective low-latency lock to an eligible foreground app with the screen on. [Android Wi-Fi lock modes](https://developer.android.com/reference/android/net/wifi/WifiManager#WIFI_MODE_FULL_LOW_LATENCY) |
| [x] Wi-Fi shortcut after successful downloads | Android 15 emulator pass | Selected the success-only mode, finished an Anything-managed direct download, and opened Android’s Wi-Fi settings from the result notification. A rejected redirect and a cancelled transfer showed no shortcut in this mode. |
| [x] Wi-Fi shortcut after a download succeeds or fails | Android 15 emulator pass | Selected the success-or-failure mode, tested a download rejected by the direct engine, and opened Android’s Wi-Fi settings from the failure notification. The user controls Wi-Fi from the system screen. |
| [x] Remove completed entries | Android 15 emulator pass | Manually removed the completed HLS row and enabled automatic removal before a new MP4 download. Both rows stayed hidden after restarting. Anything Files still opened both originals, and their checksums matched the files verified before removal. |
| [x] Catalog files by type | Android 15 emulator pass | Archive, video, and subtitle fixtures saved under `HLS-QA/Archives`, `HLS-QA/Videos`, and `HLS-QA/Subtitles` with source SHA-256 matches. With organization off, the same subtitle saved directly under `HLS-QA` and matched again. |
| [ ] Proxy | Open | Validate supported connection types and credential storage. |
| [x] Data usage limit | Android 15 emulator and host pass | Managed Direct stopped at exactly 1 MiB, kept the paused job and count across a cold restart, and saved the expected SHA-256 after the limit was raised. HLS stopped at the shared 16 MiB daily cap. Cancel → No kept the job, and Yes removed it. Android Compatibility saved a file with the expected SHA-256 without changing the managed counter. Thirty-two host checks covered failed reads, retries, parallel requests, journal recovery, and daily rollover. An abrupt stop can retain up to one 512 KiB reservation per counter. |
| [x] Notification switch | Realme and Android 15 emulator pass | Both settings persisted on Realme. With results off on the emulator, the running and paused notifications stayed available, and the successful download posted no final notification. |
| [x] Completion sound | Android 15 emulator pass | Picked Adara in Android's Download results channel. An Anything-managed MP4 finished and the Android `notification_alert` event recorded a sound alert for its saved-result notification. |
| [x] Completion vibration | Android 15 emulator pass | Enabled vibration in the same channel. Android resolved the vibration pattern and recorded a vibration alert for the completed transfer. |
| [x] Notification window | Android 15 emulator pass | A completed download showed the browser result pop-up and Open Downloads opened the queue. Fresh transfers still published with the option off and with Anything in the background, without a result pop-up. |
| [ ] Torrent and magnet intake | Open | Start a user-authorized torrent or magnet job. |
| [ ] Disable torrent support | Open | Hide and disable torrent intake when switched off. |
| [ ] Seed finished torrents | Open | Seed only when explicitly enabled. |
| [ ] Sequential torrent mode | Open | Change piece scheduling and verify playback-style ordering. |
| [ ] Torrent folder view | Open | Review file tree and select files within the torrent. |
| [ ] Bulk download actions | Partial | The finished-entry picker removes only the selected queue rows and preserves files. Bulk pause and resume remain open. |
| [x] Battery optimization shortcut | Android 15 emulator pass | The shortcut in Download settings opened Android Settings on the App battery usage screen. |
| [x] Settings search | Realme and Android 15 emulator pass | Browser settings search opened a working Clear browsing data confirmation. Download settings search found Download location, and the new folder persisted. |
| [x] Follow system theme | Android 15 emulator pass | In Follow system, Downloads and Anything Files both used the light and dark backgrounds when Android’s appearance changed. Changing Android back to light also updated the open Downloads screen. |
| [x] App theme | Android 15 emulator pass | Explicit Light and Dark selections each survived an app restart and were present in both Browser Downloads and Anything Files. |
| [x] Download theme | Android 15 emulator pass | The Android file picker selected a JSON theme from Downloads. Anything rejected an unreadable palette and left colors unchanged when the review was cancelled. Apply changed the Downloads accent, the choice survived a cold restart, and Remove restored the built-in color. |
| [x] Language | Android 15 emulator pass | Verified English, Bangla, and Follow system. In Bangla, the browser and Downloads showed translated navigation, review, queue actions and the Android completion notification. A direct MP4 saved with the expected SHA-256. The resource audit checked English and Bangla entries and their format placeholders. |
| [x] App icon | Android 15 emulator pass | Both Original and Graphite resolved as the enabled launcher entry and cold-launched Anything. A website shortcut pinned with Graphite remained on the launcher after switching to Original and reopened its saved HTTPS page. |
| [x] Share Anything | Realme fixture pass | The Android share sheet received the official Anything releases URL. |
| [x] Backup and restore | Realme and Android 15 emulator pass | The Realme document picker exported and restored the selected download settings and rejected an invalid folder. In a populated emulator workspace, Cancel kept existing entries. Confirming the one-bookmark and one-pin merge preserved the existing entries, added each new entry once, and left the download folder untouched when its restore option was off. |
| [ ] Save tokens | Open | Define the eligible applications and platform credential storage. |
| [x] Help | Realme fixture pass | Opened Help from Page actions and Download settings. Back returned to each parent sheet. |
| [x] Tips | Realme fixture pass | Opened Tips and followed the address-bar tip to find a pinned site and a recent visit. |
| [x] Tutorial | Android 15 emulator pass | Opened the Browser and downloads guide and followed its direct file steps through review, download, and native preview of the finished MP4. The saved video matched the source SHA-256. |
| [x] Feedback and issue reporting | Realme fixture pass | A synthetic draft reached the Android share sheet with exactly the text entered and the displayed app, Android and WebView versions. |
| [x] Community link | Android 15 emulator pass | Help opened the public Anything GitHub repository in a new tab. Closing that tab restored the page already open. The repository is the official destination. |
| [x] About | Realme fixture pass | Download settings opened About with the app version, build number and installed WebView version. |

### Theme package format

Open **Download settings → App theme → Import downloaded theme** and select a UTF-8 JSON file up to 4 KiB. Preview both accents before applying. The colors follow the current Light, Dark, or Follow system setting. Use **Remove imported theme** to restore the built-in accents.

```json
{
  "format": "anything-theme-v1",
  "name": "Meadow",
  "lightAccent": "#0B6235",
  "darkAccent": "#71E3AB"
}
```

## Capture and transfer coverage

| Function | Status | Acceptance check |
| --- | --- | --- |
| [x] Review observed HLS before playback starts | Android 15 emulator pass | The public hls.js demo reported a loaded manifest with no current playing level. Anything opened the five-quality selector and validated its 480p, 64-segment rendition before any playback. |
| [x] TLS address fallback | Host fixture pass | The production connector tried the second checked address after an injected connection refusal and completed a real TLS handshake. It rejected a hostname mismatch, an untrusted certificate, and a mixed public/private DNS answer before dialing. |
| [x] HLS full file integrity | Realme and fixture pass | Completed and reopened the selected 720p episode. The interrupted run matched the uninterrupted reference SHA-256 for each encoded track. Local fixtures also exercise rollback. |
| [x] Signed and extensionless media | Android 15 emulator pass | WebView capture recognized MIME-identified HLS and WebVTT without filename extensions and preserved signed queries. The Android HLS publisher saved signed and extensionless playlists with exact SHA-256 readback and kept the supplied segment queries. |
| [ ] DASH | Open | Enumerate variants and save a supported complete presentation. |
| [x] Adaptive audio/video remuxing | Realme pass | The fresh 720p MP4 combined separate H.264 and AAC streams and saved AAC as individual MP4 access units. Android’s mixer remained active in the native preview. |
| [x] Play older MP4 files with packed AAC | Realme pass | The preview repaired the 720p file in private storage and obtained a sustained speaker track. The original file was preserved. |
| [x] One-pass MP4 publication | Realme pass | The muxer wrote directly into a pending Downloads file and verified it before publication. The merge took about 20 seconds for the complete 23:40 episode. |
| [x] Browser native decoder fallback under failure | Realme Android 15 pass | The offscreen HLS fixture forced an unavailable first codec. With fallback disabled it reported that codec's initialization failure. The Browser player factory's usual fallback selected `c2.mtk.avc.decoder` and rendered a frame. |
| [x] Transfer resume after process restart | Realme pass | Direct recovery retained 8.4 MB and matched the upstream file SHA-256. The HLS download reopened paused at 397 of 712 segments after force-stop and resumed to a byte-for-byte match for both encoded tracks. |
| [x] Streaming-site coverage | Realme and Android 15 emulator pass | Verified direct MP4/WebM, nested-iframe HLS, and adaptive HLS with separate audio and subtitles. A service worker served a synthetic playlist to the page, and Anything excluded it from the download picker because WebView had no independently observed GET. Worker-only responses, protected streams and DASH remain unsupported for download. |

## Anything home

| Function | Status | Acceptance check |
| --- | --- | --- |
| [x] Compact website action for an explicit URL | Android 15 emulator pass | Typed `https://example.org/` and tapped the compact action. The in-app browser showed the exact address. |
| [x] Compact website action for a bare or embedded domain | Android 15 emulator pass | Tapped the action for `example.net` and for `example.com` inside a phrase. Each opened at the expected HTTPS destination. |
| [x] Compact Google action for a search phrase | Android 15 emulator pass | Typing the fixture phrase kept Anything home open and showed Search Google. Tapping it sent the exact phrase to Google, which responded with a verification page. |
| [x] Local file search | Android 15 emulator pass | With Search Google visible for the same phrase, local results still displayed the fixture file. Tapping it opened its correct text in Anything’s native viewer. |
