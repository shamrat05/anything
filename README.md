<img src="store/assets/icon-512.png" width="68" height="68" alt="Anything app icon">

# Anything for Android

Search your phone by filename, open the result, and work on it without jumping between apps. Browse two folders side by side, see what takes up storage, scan documents, and save edited copies without replacing the originals.

**Android 8.0+ · Version 1.0.3**

[![Download Anything](docs/readme/download-standard.svg)](https://github.com/shamrat05/anything/releases/latest/download/anything.apk)
[![Download Anything with SMS access](docs/readme/download-sms.svg)](https://github.com/shamrat05/anything/releases/latest/download/anything-with-sms.apk)

[Release notes](https://github.com/shamrat05/anything/releases/latest) · [SHA-256 checksums](https://github.com/shamrat05/anything/releases/latest/download/SHA256SUMS-release.txt) · [User guide](GUIDE.md)

Choose **Standard** unless you want to search SMS and read message threads. SMS access is optional and the viewer cannot send messages. To update, install the same edition over the previous version. There is no need to uninstall first.

## Screenshots

Screenshots from 1.0.3 build 5, captured with sample files. Select an image to view it at full size.

| Search | Files | Storage map |
| --- | --- | --- |
| <a href="docs/readme/search.png"><img src="docs/readme/search.png" width="220" alt="Indexed filename search with file type icons"></a> | <a href="docs/readme/files.png"><img src="docs/readme/files.png" width="220" alt="Local folders and files with format icons"></a> | <a href="docs/readme/storage-map.png"><img src="docs/readme/storage-map.png" width="220" alt="Size-colored storage map for a sample folder"></a> |

<details>
<summary>More screens: file actions, previews, Cleaner, and Anything Tools</summary>

| Folder tree | Two-pane Files | File actions |
| --- | --- | --- |
| <a href="docs/readme/folder-tree.png"><img src="docs/readme/folder-tree.png" width="220" alt="Folder tree and location picker"></a> | <a href="docs/readme/two-pane-files.png"><img src="docs/readme/two-pane-files.png" width="220" alt="Two independent file panes with sample folders"></a> | <a href="docs/readme/file-actions.png"><img src="docs/readme/file-actions.png" width="220" alt="Context actions for a selected sample file"></a> |

| Photo preview | Audio player | Cleaner |
| --- | --- | --- |
| <a href="docs/readme/photo-preview.png"><img src="docs/readme/photo-preview.png" width="220" alt="Photo preview with zoom controls"></a> | <a href="docs/readme/audio-player.png"><img src="docs/readme/audio-player.png" width="220" alt="Audio player with timeline and controls"></a> | <a href="docs/readme/cleaner.png"><img src="docs/readme/cleaner.png" width="220" alt="Cleaner review with example exact duplicates"></a> |

| Anything Tools | Document scanner | PDF to Word |
| --- | --- | --- |
| <a href="docs/readme/anything-tools.png"><img src="docs/readme/anything-tools.png" width="220" alt="Anything Tools launcher with native tool icons"></a> | <a href="docs/readme/document-scanner.png"><img src="docs/readme/document-scanner.png" width="220" alt="Scanner with take photo and import images actions"></a> | <a href="docs/readme/pdf-to-word.png"><img src="docs/readme/pdf-to-word.png" width="220" alt="PDF to Word local input screen"></a> |

| Study | Browser | Connected folders |
| --- | --- | --- |
| <a href="docs/readme/study.png"><img src="docs/readme/study.png" width="220" alt="Local Study decks and import and backup entry points"></a> | <a href="docs/readme/browser.png"><img src="docs/readme/browser.png" width="220" alt="Browser address bar and tab controls"></a> | <a href="docs/readme/connected-folders.png"><img src="docs/readme/connected-folders.png" width="220" alt="Android document provider connection screen"></a> |

[Guided tour screenshot](docs/readme/guided-tour.png)

</details>

## Find and organize files

- **Search:** Find files and folders by name, including close spellings. Combine file types or filter by size, date, and extension. Try `ext:pdf boarding` or `video size:>100mb`. Sort by when Anything first saw a path or by the file's own modified time. Apps and, with permission, contacts are searchable too.
- **Files:** Browse in list, compact list, or grid. Keep locations and searches in tabs. Open two folders side by side to copy or move without losing either location. Long-press for actions, select multiple items, or preview a rename before applying it. Existing destinations are not overwritten by two-pane transfers.
- **Storage:** Check used and available space in the sidebar. Open the Storage map to see file and folder sizes as blocks. Tap a folder to go deeper, tap a size color to highlight matching files, or switch to List to see every item. Root browsing is optional and requires a rooted device and an explicit grant.
- **Compare:** Compare two local files byte for byte or compare two folders without changing them. File comparison shows the first difference and SHA-256 fingerprints. Folder comparison reports what is missing or differs between the two sides.
- **Connected folders:** Browse a location exposed by Android's system picker, including cloud folders when their provider supports it. Access applies only to the location selected. Provider-backed listings stay outside the local index. Compatible providers can grant editing for that session; new folders and supported copies require explicit confirmation. No background sync or direct cloud sign-in.

## Preview and edit

| Open | What you can do |
| --- | --- |
| Images, video, audio, PDFs | Open in Anything, zoom supported views, and use playback speed, aspect ratio, and subtitle controls on formats your device can decode. Quick Preview lets you look through nearby files without closing the file list. |
| DOCX, XLSX, PPTX and CSV | Read Word text and tables, switch spreadsheet sheets and copy saved values, and see PowerPoint slide text and available previews. These are previews, not full Office editors. |
| Text, source code and HTML | Read with line numbers and syntax coloring. Edit supported plain-text files or save a copy. Preview eligible local HTML projects with their folder assets, or switch to source, mobile, or desktop view. Local HTML preview stays offline. |
| ZIP, JAR, CBZ, TAR, TGZ, GZIP and supported 7z | Browse or extract supported archives without overwriting existing files. Preview supported entries inside nested ZIPs. For supported text entries, save an edited ZIP copy without changing the original. Encrypted, split and other unsupported archives need a separate app. |
| APK or DEX | Check APK details, browse package contents, and read supported DEX classes in Smali. GitHub editions can hand an APK off to Android's installer. Inspection is read-only; Anything does not run, rebuild, or sign the APK. |
| EPUB | Read text from supported books. This is a text reader, not a full EPUB layout engine. |

**Media editing:** Trim and split supported local clips, extract compatible AAC audio, append matching H.264 clips, or join compatible AAC-LC files. The separate PCM WAV editor handles supported WAV edits. Outputs are saved as new files. Copy-only operations leave encoded samples unchanged; audio mixing re-encodes the audio. [Supported formats and limits](docs/MEDIA-EDITING.md)

## Scan, clean, and study

- **Document scanner:** Capture a page or import photos. Review suggested corners, adjust the crop and cleanup, reorder or retake pages, save a draft, and export one PDF. Use offline English or Bengali text recognition, edit the transcript beside the source, and copy it or save it as text. Searchable PDF export preserves the page image and adds a recognized text layer.
- **Cleaner and Duplicate Finder:** Sort, filter, and preview results in either tool. Save a review and resume later; Anything rechecks files before restoring your selection. The folder picker shows indexed sizes. Eligible shared files can be deleted after confirmation. On Android 11+, eligible exact duplicate media can be moved to Android Trash after review, with one copy kept. [What can go to Trash](docs/DUPLICATE-ANDROID-TRASH.md)
- **Study:** Make decks and plain-text cards, start a card from an excerpt or recognized text, review due cards, and resume where you stopped. Import supported card files and keep local backups. Progress stays on the device; no account or sync is required. [Import and backup details](docs/STUDY.md)
- **PDF to Word and Excel:** Extract selectable PDF text into a new Word copy on supported Android versions. On compatible Android 15+ devices, preview one simple selectable table before saving an Excel copy. Neither route promises to preserve the original layout or convert image-only pages. [Word](docs/PDF-TO-WORD.md) · [Excel](docs/PDF-TO-XLSX.md)

## Anything Tools

- **Browser and downloads:** Search Google or open an HTTPS address in Android System WebView. Use tabs, bookmarks, and the download queue. **Video downloads** finds supported direct links. On Android 10+, **Check HLS playlists** can save supported public, unencrypted, finite MPEG-TS streams as `.ts` after you confirm. HLS downloads do not pause or resume. DASH, protected streams, and private sessions are not supported.
- **Device info and Command Pad:** Check storage, hardware, and battery readings reported by Android. Review supported local built-ins, or open Termux without sending it a command.
- **Widgets and help:** Add Search, Files, or Tools to your launcher. Tools can open a chosen folder, Storage, Cleaner, or Study. Optional widget counters don't show filenames or card text. The in-app tour points at the controls. **Check for updates** checks GitHub for a newer build of your edition and links to the release page. It does not install updates in the background.

## Performance and privacy

In a synthetic run on one physical Android 15 phone, a saved index of **100,000 filenames** loaded in **1.67–2.06 s** (three runs). A query returning 10,000 names reached the screen in **220–485 ms** (three runs). In a separate fixture with 5,000 files, newly created files became searchable in **181–254 ms** (five events). These are observed ranges from small samples, not p95 figures, fresh full scans, or guarantees for every phone. [Benchmark code](app/src/androidTest/java/dev/fastsearch/android/PerformanceProbe.java)

The first index reads metadata for the locations you allow. Search uses a saved on-device index and an in-memory snapshot rather than walking storage on each keystroke. On reopening, existing results can be used while changed folders are checked. Supported file operations update affected paths instead of rebuilding the full index. Thumbnails are sized and cached for visible items. Initial scanning and refresh still depend on storage speed, file count, and Android access.

Search and Cleaner run locally. Offline OCR does not upload scan pages. Browser pages, downloads and provider-backed files use the network when you open them. Contacts, SMS, root access, and connected locations are optional.

**Release checks:** Both APKs passed signing and package checks. The Standard APK was installed over 1.0.2 and launched on a physical Android 15 device without clearing app data. [Build and verification](https://github.com/shamrat05/anything/actions/runs/46279869314)

## Help and source

[Navigation quick start](docs/NAVIGATION-QUICK-START.md)

[User guide](GUIDE.md) · [Search syntax](core/README.md) · [Support](SUPPORT.md) · [Privacy](https://callcraftstudio.com/anything/privacy/) · [MIT license](LICENSE) · [Third-party notices](THIRD_PARTY_NOTICES.md)

The [browser and downloads checklist](docs/BROWSER-RELEASE-CHECKLIST.md) tracks implementation, device verification, and the Windows test build setup.

Build on x86-64 Linux or WSL with JDK 17, Android SDK Platform 36, Build Tools 36.0.0, and NDK 28.2.13676358. Set `ANDROID_HOME` and run:

```sh
bash scripts/build.sh :app:assembleGithubDebug
```

Use `:app:assembleFullDebug` for the optional SMS edition. See the [build guide](GUIDE.md#build) for signing and device checks.
