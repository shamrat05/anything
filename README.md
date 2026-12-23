<p align="center"><img src="assets/icon.png" width="64" height="64" alt=""></p>

<h1 align="center">Anything by CallCraft Studio</h1>

<a href="https://callcraftstudio.com/anything/"><img src="assets/share.png" width="100%" alt="Anything by CallCraft Studio showing the file list and storage map"></a>

**Anything by CallCraft Studio is a free, open source Android file manager with offline filename search.** Type part of a name to find a download, check a PDF or open a ZIP on your phone.

[Get the Android app](#download) · [Product page](https://callcraftstudio.com/anything/) · [Help with file access](https://callcraftstudio.com/anything/support/)

<p align="center">
  <a href="#find">Find files</a> ·
  <a href="#open">Open &amp; preview</a> ·
  <a href="#archives">Inside a ZIP</a> ·
  <a href="#browser">Browser &amp; downloads</a> ·
  <a href="#download">Get Anything</a> ·
  <a href="#support">Support</a>
</p>

<p align="center">
  Android 8.0+ · On-device file search · No account needed for local tools
</p>

> **1.3.0 · build 19 is available.** Get a signed APK below, or open the [release notes, checks, and Play Store bundle](https://github.com/shamrat05/anything/releases/tag/v1.3.0-build.19).

**New in 1.3**

- Today has one search for the whole phone, with next steps such as call, WhatsApp, ChatGPT, Claude or a reminder.
- Notes, to-dos and shared invitations can become reminders and meetings, with notifications and a Join button.
- News shows each story once, and Back from a story returns to the same place.
- The delete dialog shows previews, and you can untick files right there.
- The list marks the file in the preview, and a swipe toward it comes to rest on it.

**New in 1.2**

- Every file list has the same views, sorting, preview and selection, including the root browser and the pickers inside tools.
- The layout fits phones, tablets and televisions, and works with a remote.
- Bookmarks, history, video positions and Study decks can sync through your own WebDAV server or a shared folder. They are encrypted on your device first.
- Study imports and exports Anki decks and schedules reviews with FSRS-6.
- Videos continue where you left them, and the part a stream keeps on the device is removed when you close it.
- Files opened from another app show straight away.
- Russian is included. Help with another language using the [spreadsheet or Android XML](translations/README.md). Partial translations are welcome.

Tap a file to preview it above the list. Use the expand button for the full viewer. Hold a file for its menu, or tap the **checkmark** in the toolbar to select several.

<p align="center">
  <a href="https://github.com/shamrat05/anything/releases/download/v1.3.0-build.19/anything.apk"><img src="assets/download-standard.svg" width="300" alt="Download Standard APK, version 1.3.0 build 19"></a>
  &nbsp;
  <a href="https://github.com/shamrat05/anything/releases/download/v1.3.0-build.19/anything-with-sms.apk"><img src="assets/download-sms.svg" width="300" alt="Download SMS-search APK, version 1.3.0 build 19"></a>
</p>
<p align="center">
  <a href="https://www.patreon.com/cw/Shamrat05/membership"><img src="assets/support-patreon.svg" width="235" alt="Support Anything on Patreon"></a>
  &nbsp;
  <a href="#support"><img src="assets/support-usdt.svg" width="235" alt="Support Anything with USDT on Tron: QR and address below"></a>
</p>

## What can I do with Anything?

| You want to… | Start here |
| :--- | :--- |
| Find a download when you only remember part of its name | [Search as you type, then narrow the results](#find) |
| Read a document, check some code, or play a clip | [Open it without leaving the app](#open) |
| Look inside an archive without unpacking everything | [Browse, preview, and edit eligible ZIP text](#archives) |
| Move files without losing the destination folder | [Keep two folders open](#organize) |
| Save a supported web video or a direct file | [Review the download before it starts](#browser) |
| Make flashcards or work through a few due cards | [Keep a local Study deck](#study) |

<a id="find"></a>
## How do I find a download if I forgot the folder?

If you remember saving a weekend plan but forgot where it went, type **plan**. The matching files appear with their folder paths. Check the date, then open the copy you need.

Anything searches an index on your phone. Once the first scan finishes, you can search local files offline.
New, renamed, and deleted files in watched locations update automatically while the app is running. You can refresh when needed.

Use the sidebar to move between Search, Files, your folders, Storage, and Tools.
Choose a list when names matter, or a grid when you want icons and thumbnails.

<table>
<tr><th>Search by name</th><th>Move around from the sidebar</th><th>Browse the folder</th></tr>
<tr>
<td width="33%"><a href="assets/screens/search.png"><img src="assets/screens/search.png" width="250" alt="Typing week shows six matching sample files."></a></td>
<td width="33%"><a href="assets/screens/sidebar.png"><img src="assets/screens/sidebar.png" width="250" alt="Side menu with free space, Search, Files, Map, Cleaner, Duplicates, folder shortcuts and root locations."></a></td>
<td width="33%"><a href="assets/screens/files.png"><img src="assets/screens/files.png" width="250" alt="Files showing sample documents, folders, a photo, a video and a ZIP."></a></td>
</tr>
</table>

<details>
<summary><strong>Search, sorting, filters, and app icons</strong></summary>

- **Search:** filename and folder-name search, optional folder paths, close spellings, case matching, whole words, wildcards, and supported regular expressions.
- **Narrow it down:** combine file types; filter by extension, size, modified date, or folder. Hidden-file visibility is your choice.
- **Sort:** name, path, size, or modified time, in either direction. Search also has **Recently added**, meaning when Anything first saw a path, not the file’s creation date.
- **Choose a view:** automatic, list, compact list, grid, or a storage map. Pinch supported result views to change their density.
- **Recognize the file:** type icons and supported thumbnails help you scan a list. App-icon badges appear where Android exposes a reliable app association.
- **About those app badges:** an app folder identifies the associated app; Android’s media records may identify a contributor. Neither proves who originally created every file. Properties explains which association is being shown.
- **Keep your place:** workspace tabs, recent folders, bookmarked folders, and folder history.
- **Other searches:** installed apps, and optional contacts. The separate SMS-search edition adds optional, read-only message search.

Try these in Search:

| If you want… | Type… |
| :--- | :--- |
| A PDF with “weekend” in its name | `ext:pdf weekend` |
| Large video files | `ext:mp4;mkv size:>100mb` |
| Files modified today | `file: dm:today` |
| Markdown or text notes | `ext:md;txt notes` |

Search works within the locations Android lets Anything access. It is not a full-text search of every document.
Initial indexing, very large folders, background restrictions, and storage speed can affect how quickly changes appear.

[Grid](assets/screens/grid.png) · [Sort menu](assets/screens/sort.png) · [Matching options](assets/screens/matching.png) · [File-type filters](assets/screens/file-types.png)

</details>

<a id="open"></a>
## Open it here. Keep your place.

A Markdown note should read like a note. A spreadsheet should show its cells.
A code file should be readable, not send you searching for another app.

Anything opens a wide range of supported files in its own viewer, including PDFs, Markdown, Office documents, source code, images, video, and audio.
The optional **Quick preview file menu** lets you hold a file to look inside it while keeping the file list underneath.

<table>
<tr><th>Read Markdown</th><th>Check the spreadsheet</th><th>Read the code</th></tr>
<tr>
<td width="33%"><a href="assets/screens/markdown.png"><img src="assets/screens/markdown.png" width="250" alt="A Markdown reading list shown as formatted text."></a></td>
<td width="33%"><a href="assets/screens/spreadsheet.png"><img src="assets/screens/spreadsheet.png" width="250" alt="An XLSX worksheet displayed as a read-only table in Anything."></a></td>
<td width="33%"><a href="assets/screens/code.png"><img src="assets/screens/code.png" width="250" alt="A Python sample with syntax coloring, line numbers, and text-size controls."></a></td>
</tr>
</table>

<details>
<summary><strong>What opens, and what you can do with it</strong></summary>

| File | In Anything |
| :--- | :--- |
| **Markdown** | Read rendered headings, lists, quotes, and supported tables; switch to source. |
| **Plain text and code** | Read supported encodings, use line numbers and syntax coloring, copy text, and edit supported writable local files or save a copy. |
| **PDF** | Read pages in the app. Selectable-text conversion tools are separate from the page viewer. |
| **DOCX** | Read document text and supported table rows. Embedded images and original page layout are not a full Word rendering. |
| **XLSX and CSV** | Inspect tables; switch XLSX sheets, read saved values, and copy data. No spreadsheet calculation or full Office editing. |
| **PPTX** | Read slide text and available previews. Not a full PowerPoint layout engine. |
| **Images** | View, zoom, and use the available image-editing tools on supported files. |
| **Video, including supported MP4** | Play, seek, change speed and aspect ratio, use available subtitle controls, and enter full screen. Device codecs still determine what decodes. |
| **Audio** | Play and seek supported tracks, with the available playback controls. |
| **Local HTML projects** | Preview eligible HTML with folder assets, switch to source, and choose mobile or desktop presentation. This local preview stays offline. |
| **EPUB** | Read supported book text. Complex book layouts may differ. |
| **APK and DEX** | Inspect package details and contents, and read supported DEX classes as Smali. This does not run, rebuild, or sign the package. GitHub editions can hand an APK to Android’s installer. |
| **Archives** | Browse supported ZIP, JAR, CBZ, TAR, TGZ, GZIP, and 7z files; extract when needed. Preview eligible members in supported ZIP workflows, including nested archives within limits. |

**Broad support, not every format.** A local file, a shared file, a provider-backed file, and an archive member can have different capabilities and size limits. Unsupported formats can be handed to another app.

**Small media jobs:** trim or split compatible clips, extract compatible AAC audio, append matching H.264 clips, or join compatible AAC-LC files. The PCM WAV editor handles supported WAV work. Outputs are new files; not every codec or track layout is editable. Copy-based edits preserve encoded samples, while operations such as audio mixing re-encode audio.

[Quick Preview](assets/screens/quick-preview.png) · [Photo viewer](assets/screens/photo.png) · [Word text preview](assets/screens/word.png) · [Video player](assets/screens/video.png) · [Audio player](assets/screens/audio.png)

</details>

<a id="archives"></a>
## Need one file from a ZIP? Open that file.

Browse the archive’s folders and open a supported entry without unpacking the archive into your Downloads folder.
That includes eligible documents, Markdown, code, audio, and video. The sample [MP4](assets/screens/video.png) and [WAV](assets/screens/audio.png) were opened from inside `Field bag.zip`.

For eligible UTF-8 text entries in an ordinary ZIP, you can also make the small edit there.
Direct saving keeps the previous ZIP as a sibling backup when the folder supports the required operations. If direct saving is unavailable, the editor can offer a separate copy.

<img src="assets/archive-workflow.svg" width="100%" alt="An illustrated archive workflow: browse the folder tree, open a supported member without loose extracted files, and revise eligible text with backup or separate-copy options.">

<table>
<tr><th>Read the entry</th><th>Edit the text</th><th>Open media inside the ZIP</th></tr>
<tr>
<td width="33%"><a href="assets/screens/zip-read.png"><img src="assets/screens/zip-read.png" width="250" alt="Field notes.txt preview with its path inside Weekend kit.zip visible."></a></td>
<td width="33%"><a href="assets/screens/zip-edit.png"><img src="assets/screens/zip-edit.png" width="250" alt="The ZIP text editor showing an editable sample entry and Preview and Save ZIP controls."></a></td>
<td width="33%"><a href="assets/screens/zip-media.png"><img src="assets/screens/zip-media.png" width="250" alt="MP4 and WAV entries in the Media folder inside Field bag.zip, before extraction."></a></td>
</tr>
</table>

<details>
<summary><strong>Archive editing, backups, and limits</strong></summary>

- Ordinary ZIP text editing is deliberately limited: one supported UTF-8 member, up to 128 KiB of text, in an eligible archive.
- The app verifies the revised archive. It does not recompress unrelated member data just to change one text entry.
- Existing backup or copy destinations are not silently overwritten.
- Direct replacement is not an atomic exchange. Follow any interruption or recovery message; keep the reported backup.
- **ZIP tools** provides private workspace copies, retained backups, restore, and supported export options. Importing a workspace copy does not give the app permission to replace the source you picked.
- Private workspace data goes away if you uninstall the app or clear its storage. Export the versions you need.
- Encrypted or split archives, unsupported ZIP layouts, signed packages, and nested writeback are outside text-editing scope.
- “Without extracting” means you do not have to unpack files into shared storage first. A preview may still decompress data into memory or a bounded private temporary backing.

[Full archive listing](assets/screens/zip.png)

</details>

<a id="organize"></a>
## Two folders. No back-and-forth.

Leave the source on one side and the destination on the other.
Select what you need, then copy or move it after checking where it is going.
Or stay in Files and use the file menu for everyday actions.

<table>
<tr><th>Keep both folders open</th><th>Act on the file</th><th>See what takes the space</th></tr>
<tr>
<td width="33%"><a href="assets/screens/two-pane.png"><img src="assets/screens/two-pane.png" width="250" alt="Two panes with a spreadsheet selected in the sample folder and its Notes folder below."></a></td>
<td width="33%"><a href="assets/screens/file-actions.png"><img src="assets/screens/file-actions.png" width="250" alt="A sample file menu with Open, Share, Copy, Move, Properties, Rename, and Delete."></a></td>
<td width="33%"><a href="assets/screens/storage.png"><img src="assets/screens/storage.png" width="250" alt="Storage map with sample files as coloured blocks and a list of the largest items."></a></td>
</tr>
</table>

<details>
<summary><strong>File management, storage, connected folders, and cleanup</strong></summary>

- **File actions:** copy, move, rename, share, copy a path, check properties, select multiple items, and delete after review. Preview supported bulk renames before applying them.
- **Two-pane Files:** keep separate locations and selections. Existing destinations are not overwritten by two-pane transfers. **Sync** matches the other pane’s location; it is not background file synchronization.
- **Compare:** compare two local files byte for byte, see SHA-256 fingerprints and the first difference, or compare folders without changing either side.
- **Storage:** see used and available space; explore the size map, open a folder, highlight a size range, or switch back to a list.
- **Cleaner:** review candidates, narrow them by folder, type, age, and size, and preview before making a decision. A cleanup suggestion is not a promise that a file is safe to remove.
- **Duplicate finder:** review matching files and keep the copies you need. Eligible exact duplicate media can use Android Trash on supported Android versions after confirmation.
- **Resume a review:** save supported Cleaner or duplicate reviews and return later. The app rechecks files rather than trusting an old selection.
- **Thumbnail cache:** clear Anything’s own generated thumbnails without deleting the original files.
- **Connected folders:** choose a location through Android Files, including provider-backed or cloud folders when supported by that provider. Browsing is separate from the local index. Compatible providers can allow explicit session editing or supported copies. No direct cloud sign-in or background sync.
- **Root:** optional browsing on rooted devices, with a separate explicit grant. Not required for everyday shared-storage use.

</details>

<a id="browser"></a>
## Found it on the web? Review it before saving.

Open an HTTPS page or search in the built-in browser. Use **Video downloads** to check for supported media, then review the offered format and size.
The screenshot shows a real public example reaching the MP4 save confirmation, not a simulated download.

Ad blocking, pop-up blocking, redirect review, and external-app controls are separate settings.
You can turn them on or off without treating every page the same.

<table>
<tr><th>Review the detected video</th><th>Choose the browser’s behavior</th></tr>
<tr>
<td width="50%" align="center"><a href="assets/screens/browser-video.png"><img src="assets/screens/browser-video.png" width="300" alt="A real public HTML video example detected as a 176p MP4, with size and Save MP4 confirmation."></a></td>
<td width="50%" align="center"><a href="assets/screens/browser-settings.png"><img src="assets/screens/browser-settings.png" width="300" alt="Browser settings for media capture, ad blocking, pop-ups, redirects, app launches, and JavaScript."></a></td>
</tr>
</table>

<details>
<summary><strong>Browser, reading tools, privacy controls, and downloads</strong></summary>

**Keep pages handy**

- Tabs, tab search, duplicate and reopen actions, bookmarks, pinned sites, and history.
- Find in page, mobile/desktop mode, reader mode, offline text, saved pages, page source, and observed page resources.
- Collect page links, open reviewed link lists, copy or share a page address, print through Android, or add a launcher shortcut where supported.
- Scan a supported QR link from a photo or image and review it before opening.
- App and page appearance options, JavaScript controls, supported userscripts, and browser settings search.
- Back up and restore supported bookmarks, pins, and download settings.

**Choose what the browser allows**

- Ad filtering with supported custom rules and per-site exceptions. This is not a guarantee that every ad or promotion disappears.
- Pop-up blocking, scripted-redirect review, and external-app launch controls.
- Separate private browsing where supported. It is not anonymity, and downloads are available in regular tabs.
- Clear browsing data without treating downloaded files as disposable browser cache.

**Save supported files**

- Direct public HTTPS links, reviewed link batches, and supported video/audio links detected from pages.
- Supported public, finite, unencrypted HLS workflows on compatible Android versions. Availability depends on the stream and tracks, not just a `.m3u8` filename.
- A download queue with progress, cancellation, retries, and supported pause/resume actions. A resume may restart where the transfer cannot safely continue.
- Supported refreshed-link recovery, download destination/subfolder choices, file-type organization, network/data controls, and notification settings.
- Open completed supported files in Anything, or browse the folder where they were saved.

**Not a universal video downloader.** Protected/DRM media, every streaming site, every sign-in session, and arbitrary manifests are not promised. Private-tab downloading is not offered. Save only material you have permission to keep.
The browser uses Android System WebView, so web compatibility also depends on the installed WebView.

</details>

<a id="study"></a>
## Keep the useful bit. Come back to it.

Make a local Study deck, add a question and answer, and review the cards that are due.
Read cards aloud with supported device speech, reveal the answer, then choose when to see it again.
You do not need an account. Decks stay on your device unless you turn on encrypted sync with your own server or shared folder.

<table>
<tr><th>A small local deck</th><th>Review one card</th><th>Other tools, close by</th></tr>
<tr>
<td width="33%"><a href="assets/screens/study.png"><img src="assets/screens/study.png" width="250" alt="An Everyday ideas deck with two sample cards and add, paste, quiz, find and import actions."></a></td>
<td width="33%"><a href="assets/screens/review.png"><img src="assets/screens/review.png" width="250" alt="A revealed Study answer with Again, Hard, Good, and Easy review choices."></a></td>
<td width="33%"><a href="assets/screens/tools.png"><img src="assets/screens/tools.png" width="250" alt="Anything tools page with PDF, Study, Notes, Browser, cloud folders, ZIP, sound, photo, duplicate and device tools."></a></td>
</tr>
</table>

<details>
<summary><strong>Study, conversion, widgets, and the smaller tools</strong></summary>

- **Today:** search the whole phone, see reminders, meetings, calendar, to-dos, steps, pinned pages and news in one place.
- **Reminders and meetings:** write a time in plain words, share an invitation to the app, and join from the notification.
- **Study:** create and find cards, import two-column CSV/TSV, review due cards, resume a session, and keep native Anything deck backups. Supported excerpt actions can start a card from text.
- **PDF to Word:** extract selectable PDF text into a new Word document on supported Android versions. It is not a promise to recreate the page layout.
- **PDF table to Excel:** on compatible Android 15+ devices, preview a supported simple selectable table before saving an Excel copy. Scanned or complex tables may not qualify.
- **Device info:** inspect Android-reported storage, hardware, charging, and battery readings.
- **Terminal & command pad:** use supported local built-ins or open Termux without silently sending it a command. Availability differs between production and local experimental builds.
- **Home-screen widgets:** jump into Search, Files, Tools, a chosen folder, Storage, Cleaner, or Study. Optional counters do not show filenames or card text.
- **Make it yours:** light/dark/system appearance, accent and wallpaper-tint options, search-bar placement, view density, feedback, supported app languages, and viewer control auto-hide.
- **Help:** a guided tour, contextual help, and issue reporting with optional diagnostics you can review.
- **Updates:** check GitHub for a newer compatible build of your installed edition. Opening a download or another app needs a tap; Anything does not silently install an update.

</details>

<a id="download"></a>
## Choose your edition

| | Standard | SMS-search | Play Store bundle |
| :--- | :--- | :--- | :--- |
| For | Everyday file workflows | Files plus optional message search | Store submission |
| File name | `anything.apk` | `anything-with-sms.apk` | `.aab`, not an installable APK |
| SMS access | Not included | Optional, read-only; cannot send messages | Not included |
| Availability | [Download APK](https://github.com/shamrat05/anything/releases/download/v1.3.0-build.19/anything.apk) | [Download APK](https://github.com/shamrat05/anything/releases/download/v1.3.0-build.19/anything-with-sms.apk) | [Download AAB](https://github.com/shamrat05/anything/releases/download/v1.3.0-build.19/anything-play-1.3.0.aab) |

**Choose Standard if you are unsure.** Both APK editions use the same application identity, so they do not install side by side.

Install from GitHub:

1. Get your edition from the [1.3.0 release](https://github.com/shamrat05/anything/releases/tag/v1.3.0-build.19).
2. Open the APK and allow installation from that browser or file app if Android asks.
3. Grant only the permissions and locations you want to use.

**Already installed?** Install the matching edition over the existing app. Do not uninstall or clear data first.
This release is **1.3.0 / build 19**, with the established production signing identity.

See the [release notes and checksums](https://github.com/shamrat05/anything/releases/tag/v1.3.0-build.19) for upgrade checks and known limitations.

<details>
<summary><strong>Local work, permissions, and privacy</strong></summary>

The file index and local tools run on your device. Browser pages, downloads, and provider-backed files can use the network when you choose them.
File access, contacts, SMS in its separate edition, root, connected folders, microphone-dependent tools, and notifications are feature-specific.
Declining optional access does not grant it later behind your back.

For updates, Anything reads public release metadata from `shamrat05/anything` and checks the version, build, and exact edition asset.
A repository with no published release is different from an up-to-date result. Connection failures are not proof that you have the newest build.

[Privacy policy](https://callcraftstudio.com/anything/privacy/)

</details>

<a id="support"></a>
## If Anything has earned a place on your phone

You can help fund the time spent maintaining it. Use whichever option suits you.

<p align="center">
  <a href="https://www.patreon.com/cw/Shamrat05/membership"><img src="assets/patreon-card.png" width="390" alt="Support Anything on Patreon: clickable card and QR linking to the existing membership page."></a>
  &nbsp;
  <a href="https://callcraftstudio.com/anything/support/#usdt-tron"><img src="assets/usdt-card.png" width="390" alt="Support Anything with USDT on Tron, TRC20 only: receiving-address QR and support-details button."></a>
</p>
<p align="center">
  <a href="https://www.patreon.com/cw/Shamrat05/membership"><strong>Patreon membership</strong></a> ·
  <a href="assets/patreon-qr.png">Patreon QR</a> ·
  <a href="assets/usdt-trc20-qr.png"><strong>Full-size USDT QR</strong></a> ·
  <a href="https://callcraftstudio.com/anything/support/#usdt-tron">USDT details</a>
</p>

**USDT · Tron network · TRC20 only**

```text
TCURP3QhbasypbXJkb1ggTzQBYruYsuibv
```

Check the network and the full address in your wallet before sending. Transfers on the wrong network may be unrecoverable.
The wallet QR contains this address, not an automatic payment amount.

---

<p align="center">
  <a href="https://github.com/shamrat05/anything/issues">Questions &amp; bug reports</a> ·
  <a href="https://callcraftstudio.com/anything/privacy/">Privacy</a> ·
  <a href="SCREENSHOTS.md">About these screenshots</a> ·
  <a href="LICENSE">License</a>
</p>

<p align="center"><sub>The app source in this repository is under the MIT license. Build files and signing keys are kept privately. Dependency licenses stay with the app.</sub></p>
