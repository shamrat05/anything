# Offline scanner text recognition

Default Android builds package local English and Bengali recognition for arm64-v8a and x86_64 Android processes. Other app features retain their existing ABI support; 32-bit processes show a clear scanner status and can still save PDF copies. Recognition uses bundled assets without an account, upload, inference service, or runtime model download. The app may request network access for unrelated tools; this does not cause OCR to use it.

## Use and limits

From **Document scanner**, capture or import a local JPEG/PNG, straighten the current page with Rotate, then tap **Extract text** on that page. The same action is available from a verified local JPEG/PNG image preview. In either flow choose English or Bengali. Select the dominant language; mixed-script OCR is not offered. Review and edit the recognized text, then explicitly **Copy text** or **Save TXT**. Save opens the built-in local Android picker and verifies a new, empty, regular .txt file after writing UTF-8 without truncating anything existing. Copy lets Android put the user-requested text on the clipboard and marks it sensitive on API 33+.

No recognized text is written to logs, preferences, cache, result extras, or the saved Activity state. Leaving may discard unsaved text. A model is SHA-256-verified, installed in private no-backup storage and loaded only when its language is first used; the engine is not started while opening the scanner. Processing uses the existing private scan snapshot and applies EXIF/your manual rotation; it does not include visual stamps or change the PDF. The worker decodes one page at a time, with either side limited to 2,400 px and total area limited to 3.2 million pixels. The visible Cancel action suppresses the result even if the task was still queued. If native recognition is already reading, Anything waits for that page to stop before accepting new scan work. A canceled or discarded operation cannot open a review sheet or save text.

Small angles are checked on a thumbnail before recognition. Only a strong printed-row signal can trigger one extra read of a private, bounded rotated copy. A retry must track the original text in order and add meaningful characters with comparable OCR confidence. Straight and ambiguous inputs keep the normal read. Photos, tables, handwriting, heavy skew, and mixed orientations are not promised; use Rotate for quarter turns and recapture at a better angle for perspective distortion.

Printed text in a clear photo is the target. Handwriting, precise layout/table structure, and OCR inside exported PDFs are not included. Separate Bengali and English fixtures were verified on the host with sparse layout segmentation; real photo quality and native Android reading must be checked separately.

## Dependencies and provenance

- [Tesseract4Android 4.9.0 Standard](https://github.com/adaptech-cz/Tesseract4Android/releases/tag/4.9.0), tag commit `15c534717b1cb58261b58d4e4c1200c7f81f668c`. Maintainer-documented [JitPack AAR](https://jitpack.io/cz/adaptech/tesseract4android/tesseract4android/4.9.0/tesseract4android-4.9.0.aar), SHA-256 `bce5d6413a1a5ae3d7240033fbbc851ba3217d0a08d9769400e17a077f42cb2a`. Gradle resolves the one exact module and hashes the artifact before letting it be used. For an offline build, `-PfastsearchPinnedOcrAar=/absolute/path/to/tesseract4android-4.9.0.aar` can supply the same hash-pinned bytes without a repository request. Independently downloading twice returned identical bytes; this pin is not a maintainer-signed SHA or an independent native rebuild. No floating version, alternate repository, POM transitive downloads, or OpenMP package.
- Its JNI includes Tesseract 5.5.1, Leptonica 1.85.0, IJG libjpeg 9f, and libpng 1.6.48. See the copies of upstream notices in each OCR-enabled APK's `ocr/licenses/`. The upstream AAR provides four ABIs, but its two 32-bit packages use 4 KiB ELF LOAD alignment, so the app packages only the OCR JNI files for arm64-v8a and x86_64, whose library LOAD segments were verified at 16 KiB. Core libraries are still packaged for all original ABIs. Verify APK-level alignment before shipping.
- Both language assets are official Apache-2.0 [tessdata_fast 4.1.0 at commit 65727574dfcd264acbb0c3e07860e4e9e9b22185](https://github.com/tesseract-ocr/tessdata_fast/tree/65727574dfcd264acbb0c3e07860e4e9e9b22185). Verify `eng.traineddata` at SHA-256 `7d4322bd2a7749724879683fc3912cb542f19906c83bcc1a52132556427170b2` and `ben.traineddata` at `31163084c279aaebd376216f0c3d5c17ad4b5fee8db49dae79c20000b5de5964`. The engine checks both model bytes before initialization.
- Combined model storage is ~4.74 MiB uncompressed; the first per-language use needs only that model. The upstream four-ABI AAR is ~12.25 MiB compressed, not the final APK size. An explicit `-PfastsearchOfflineOcr=false` build excludes OCR code, assets and JNI.

## Reproducible checks

Use the repo's Android SDK 36/NDK 28.2.13676358 setup. Always use an independent `.fresh` application ID for Android runtime tests:

```sh
scripts/build.sh -PfastsearchOfflineOcr=true -PfastsearchApplicationId=com.callcraftstudio.anything.ocr.fresh \
  :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest
```

In a separately authorized emulator lab, install the two debug APKs produced by that command (not the signed production package) and run:

```sh
adb shell am instrument -w -r -e requireOcr true \
  com.callcraftstudio.anything.ocr.fresh.test/dev.fastsearch.android.OfflineOcrProbe
```

Require `INSTRUMENTATION_RESULT: passed=true` and `INSTRUMENTATION_CODE: -1`. Use synthetic English and Bengali pages in airplane mode. Verify the stock image-preview entry, edited TXT saved through local Files and read back, Cancel before/after model starts, copy only with explicit user action, and the explicit no-OCR build status. No production or personal file is needed.

Offline host test (Tesseract CLI and Python installed):

```sh
python3 scripts/check-ocr-fixtures.py /absolute/path/to/tesseract4android-4.9.0.aar
```

The AAR argument is optional. This verifies the exact language models and checks synthetic recognized lines without printing them. Think of host output and Java source compilation as preflight only, not proof of Android JNI, APK packaging, rotation correctness in the wild, or phone performance.

### Small-angle deskew regression

```sh
OMP_THREAD_LIMIT=1 python3 scripts/test-ocr-deskew.py
```

Use a Java compiler, Pillow and host Tesseract 5.5. The script tests the exact Java angle and selection gates, rendered with Pillow/Java2D, not Android Canvas. It generates signed-angle English, Bengali and mixed scans plus negative controls for blank pages, thin/thick grids/rules, dashed lines, a barcode, and photographic texture. For additional no-document photos, pass local files with `--photo`. The small English receipt fixture is synthetic DejaVu Sans at 25/10 px with vertically condensed small lines; it is not a user's receipt.

One 5.5.0 host run: Bengali +2° improved from 30 to 2 edits/76; mixed +3.25° improved from 29 to 7/164; small English −3.25° improved from 86 to 66/207 and remained difficult. The clean fixtures and the already-correct mixed ±2° reads did not regress. Simple English remained 0 edits at ±2°; the guard intentionally kept a one-edit English result at +3.25°. Tested pictures/grids/rules stayed at zero estimated rotation. This is not a guarantee for arbitrary photos or layouts.

No new OCR dependencies. The estimator uses at most a 640×640 thumbnail and a bounded 33-angle sweep. Peak scratch bitmap plus pixel buffer is about 3.2 MiB before the small bitmap is recycled; projection arrays reuse the same buffer per angle. If needed, one corrected ARGB copy adds at most 12.3 MiB (3.2 million pixels), in addition to the original or native engine allocations. The host run took about 2 ms median for the estimator, 174 ms per CLI OCR pass including process startup. These are not phone timing or native memory numbers. The Android probe adds a two-degree Bengali case and checks no input change. Run the Android probe against the exact packaged build before shipping. Host cancellation coverage: `scripts/test-ocr-cancellation.sh`.

## Initial Android evidence

An exact earlier combined lab ran on Android 15 with airplane mode enabled and Wi-Fi disabled. The native engine read the printed English and Bengali fixtures correctly when each used its own model. The bilingual fixture passed the host CLI but missed Bengali lines in the Android probe. Mixed-language recognition is intentionally not in the production menu. The earlier Android run does not verify this updated release packaging, the current deskew path, or the new scanner workflow.
