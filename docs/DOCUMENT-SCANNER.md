# Document scanner candidate

Open **Sidebar → Document scanner**. **Take photo** hands a new private capture
slot to the system camera. **Import images** lets you choose local JPEG or PNG
files through Android’s Files picker. Review up to 12 pages, rotate or adjust
them, remove a page, or move it up/down. **Save PDF copy** creates a new
image-only, US Letter PDF. It does not make the text searchable.

Anything does not request camera, network, or new storage permissions for
this feature. It only grants the selected system camera access to a fresh
temporary image slot and revokes that grant on return. JPEG and PNG imports
are opened read-only through user-granted local document URIs. A normal close
cleans up the private draft. If a camera result returns while a recreated
scanner screen is still preparing, only its exact private capture can wait
and be read once the new workspace is ready. A confirmed capture still being
checked can be resumed from that slot. The rest of the draft is not a durable
project and may be lost if Android kills it. The app does not upload photos or require Google Play
Services. The device's separate camera app controls its own behavior.

Limits: 12 pages; 20 MiB per image; dimensions up to 16,000 per side and 80
megapixels raw. PDF export fits each page without distortion and downsamples
large inputs to at most 1.2 megapixels for bounded memory. Existing files are
never overwritten. The app stages the PDF privately, reopens it to verify the
page count, writes only a new empty local document, and checks the bytes it
saved. If an export fails after Files creates the destination, an empty or
partial copy may remain; the original images stay unchanged.

Supported camera captures and imported photos get a reversible automatic crop, perspective correction, and gentle color cleanup when four straight page edges are confidently detected. The image processing does not depend on the text language. Still WebP is available on Android 9 or later, and HEIF is available on Android 10 or later when the device supports its codec. Animated or invalid photos are not imported. Soft focus and uncertain boundaries keep the original framing. Uncertain pages keep the original framing. In Save PDF copy, open Choose pages to review thumbnails and include any pages in their original order. Automatic shutter capture and curved-page flattening are not included.

## Crop and cleanup
On any page tap **Crop & cleanup**. The full-photo guide shows the crop
outline before manual rotation; the output preview shows the resulting image
in its saved rotation. Move the four trim sliders to change the rectangular
crop. **Suggest crop** privately analyzes the small photo preview off the UI
thread. It only suggests an inset rectangle when all four high-contrast edges
and paper corners are visible; it never commits automatically. White-on-white,
heavy shadows, angled, edge-filling or cluttered pages may need manual trim.
The full image is retained if a suggestion is unavailable. That rectangular
suggestion does not straighten perspectives and can mistake another bright
object for a page, so inspect the preview. A late suggestion cannot overwrite
an intervening manual change. **Reset** restores the full photo and Original
cleanup without changing page rotation or visual marks. **Cancel** discards
pending changes. **Apply** changes only the private draft recipe.

Modes: **Original** keeps source colors, **Color cleanup** adjusts contrast in
color, **Grayscale** keeps shades of gray, and **Black & white** uses true
two-tone pixels. Use Contrast to improve faint print and Black & white cutoff
to control how much goes black; a higher cutoff makes more pixels black. The
source files are never changed. Both the OCR input and PDF export start from
the same saved adjustment recipe at their independently bounded resolutions
and use the saved page rotation. Marks stay anchored to the paper in export
and are not fed into OCR. Cleanup can improve legibility but cannot restore
invisible detail or guarantee better OCR.

Evidence: `bash scripts/test-scan-page-tuning.sh` runs synthetic pixel tests for
edge suggestions, conservative refusal, exact binary output across thresholds,
contrast, uncropped reset, and source integrity. `DocumentScanProbe` adds
rotated OCR-input checks and verifies rendered PDF black/white layout against
a private synthetic photo and its original checksum. The non-headless probe
also opens **Crop & cleanup** on a synthetic scanner page, checks both previews
and the previous crop/cutoff, presses **Reset** and **Apply**, and verifies the
Original state is visible and rotation stays unchanged. Java app and probe source
compile against official Android API 36; actual Android output, gestures,
picker, device/CPU behavior, and OCR accuracy remain release tests.

### Straighten a photographed page

Choose **Crop & cleanup → Straighten corners**. Drag the four handles onto
the physical corners of the page, or choose a named corner and adjust
**Horizontal position** and **Vertical position** with the accessible sliders.
The output preview shows the rectangle made from those points. A handle
cannot cross another or produce an extremely narrow or unstable shape;
the last valid position remains. **Use rectangular crop** switches back to
ordinary trim; **Reset** restores the entire photo and Original cleanup
without changing page rotation or visual marks. **Cancel** leaves the saved
adjustment alone. **Apply** saves the private edit, not the source photo.

This is a manual four-point projective transform, not automatic detection,
curved-page flattening or an aspect-ratio guarantee. The output ratio comes
from the average lengths of the opposite edges; choose a better photo if
the page is severely angled. The transform never increases decoded pixel
count or edge bounds. It runs after EXIF orientation and before cleanup
and user rotation, using the same normalized points in preview, OCR input
and PDF at their independently capped resolutions. Perspective sampling
uses a white backing for transparent borders. Perspective and rectangular
trim are mutually exclusive; no stacked crop. The original file is unchanged.

Run `bash scripts/test-scan-page-tuning.sh` for rectangular clean-up regressions
and the bounded geometry test (identity, box/trapezoid, poles/crossings,
projective diagonals, and 160 synthetic shapes at two resolutions). The
guarded `ScannerPerspectiveProbe -e emulatorShared true` on the pinned
Android 15 scanner lab uses an independently projected synthetic photo.
It checks preview/OCR/PDF marker placement, rotation, source byte integrity
and the real adjustment controls (accessible corner movement, invalid points
and Reset). It is source-compiled here, not a reported Android passing run.
Real camera examples, device gestures, memory/performance and release
validation are still separate.

## Camera orientation and result timing

JPEG EXIF orientation is used when decoding the source for the thumbnail, OCR
input and saved PDF. A manual page turn applies after EXIF orientation. The
camera hands back an exact private slot; the scanner disregards any unrelated
data URI in the camera result. Success revokes the camera's access and reads
the slot only through its existing capture provider; canceled/accepted slots
are cleaned up. A photo returned before the scanner's workspace is ready is
queued rather than discarded.

`ScanCameraReturnTest` checks early results, recreation ownership, cancellation
and replays using the pure Java state latch. `ScannerCameraOrientationProbe -e
emulatorShared true` is guarded to the exact disposable Android 15 emulator
and the `com.callcraftstudio.anything.scanner.fresh` package. It uses synthetic
JPEGs to verify all eight EXIF flip/rotation orders and original bytes across
thumbnail, OCR image and PDF pixels. It sends one synthetic result from
Activity post-creation before the private workspace finishes, tests replay and
cancel, and never opens a camera, personal image or network. Android execution
of this new probe and real OEM capture remain gates, not facts established by
Java source compilation. This does not add perspective correction.

## Acceptance before release

- Build debug and Android test APKs under an isolated package:
  `./gradlew :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest -PfastsearchApplicationId=com.callcraftstudio.anything.scanner.fresh`.
- Run on Android 8 and a current Android version:
  `adb shell am instrument -w com.callcraftstudio.anything.scanner.fresh.test/dev.fastsearch.android.DocumentScanProbe`.
  The synthetic fixture exercises JPEG/PNG input, two ordered PDF pages,
  grayscale, same-byte save verification, original safety, rejection of an
  existing destination, exact temporary camera-slot scoping, and basic UI.
- Separately exercise actual Camera and Files: full-resolution portrait capture
  and cancellation, local JPEG/PNG multiple select and cancellation, rotation
  and page order, save to Downloads/another local folder, confirm no overwrite,
  open the resulting PDF, and verify the original photo hashes did not change.
  Confirm behavior on OEM devices without a trusted known picker.
- Compile-only source verification is not a substitute for these runs.

## Official references

- [Android camera intents](https://developer.android.com/guide/components/intents-common#Camera),
  [Storage Access Framework](https://developer.android.com/training/data-storage/shared/documents-files),
  and [PdfDocument](https://developer.android.com/reference/android/graphics/pdf/PdfDocument).
  Play Services. It is intentionally not required for this offline candidate.
  [ML Kit OCR's language list](https://developers.google.com/ml-kit/vision/text-recognition/v2/languages)
  needs separate evaluation; do not infer language support from the scanner.

## Visual marks on scanned pages

Choose **Add visual mark** on the page that should bear the mark. The editor
accepts a signature you draw, a local JPEG/PNG image (for example a transparent
PNG logo), or a 1–64 character single-line text watermark. Position the mark
with the preview or horizontal/vertical controls; adjust size and opacity, then
tap **Apply**. The preview and exported PDF share Letter-paper coordinates.
The overlay is page-relative, so rotating the photo does not rotate the mark.

Each page supports one visual mark. A mark can be replaced, removed, or restored
with **Undo mark change** (one step on that page). **Choose pages** can apply the
same previewed placement to several selected pages; the current page is
preselected. **Remove** removes only the page currently being previewed.
Tap **Save PDF copy** from the scanner to flatten the
marks into a new PDF. Originals and the imported mark image are opened only
for reading; the mark draft and its undo state are in memory, and the temporary
imported image snapshot is removed after decoding. A visual mark is not a
cryptographic signature, certificate, or proof of identity. This does not
sign or annotate an existing PDF.

Verification: run `scripts/test-scan-mark-placement.sh` for placement and
inverse-drag bounds. `DocumentScanProbe` additionally renders an exported
marked page and an unmarked page, verifies mark order and removal/undo, and
checks the original images were untouched. Before release, run that probe on
API 26 and a current Android version; also manually draw, import and cancel
a mark, adjust its sliders/drag, undo/remove, and verify the output using
the actual Camera and Files providers. Source compile alone does not verify
those Android touch, picker, or PDF rendering flows.

### Lift a visual mark from a photo

In the page's **Add/Edit visual mark** screen, select **Lift from photo**. Use
Android's local Files picker to choose a JPEG or PNG of a signature, initials,
stamp, or logo you own or have permission to use. The crop is manual: the four
edge controls change the crop box in the source preview. Review the
checkerboard result, adjust **Paper removal** if useful, and tap **Use lifted
mark**. The scan's existing placement, opacity, undo, and **Choose pages**
controls then apply to that extracted result.

The paper filter is approximate. It works best with dark/colored ink on
light, plain paper. Shadows and nearby writing can survive filtering, and
light ink can fade as removal is increased. For dark or complex backgrounds,
turn off **Remove light paper** to use the crop unchanged or choose a cleaner
source. The app does not find signatures automatically or certify any document.
Only the manually chosen crop is used. The app leaves the selected file
unchanged, does not upload or automatically export the mark, and does not create a
permanent signature library. The temporary source snapshot is removed after
decoding; a small in-memory preview is used while the draft is open.
The mark goes into an output PDF only after the user applies it and saves a
copy through Android Files.

Run `scripts/test-scan-lift-pixels.sh` for synthetic crop, alpha, color, limits,
and source-integrity tests. The Android `DocumentScanProbe` uses a synthetic
lifted mark in the marked/unmarked PDF rendering test. Device validation must
still cover file-picker cancellation, crop/accessibility controls, review and
cancel before Apply, multi-page placement, and PDF export on API 26 and a
current Android API.

### Optional reusable PNG
After reviewing the crop, use **Save transparent PNG copy** if you want the mark
for another scan or image. This separate button requires visible ink and at
least some transparency, then opens Android Files to create a new local
`.png`. The app does not automatically share, keep a signature library, or
change the photo. Export saves the crop only; page position, scale, and opacity
from the PDF placement screen do not apply. To reuse the PNG on another scan,
use **Add visual mark → Import image** and choose that saved file.

Treat saved signatures as sensitive. Canceling does not write pixels. If the
scanner is recreated while Files is open, it does not restore the signature
from disk; Files may have created an empty copy. On a failed write the app
tries to empty the exact new file and tells you to check it in Files if rollback
fails. Existing nonempty files and unsupported destinations are refused.

The host Lift probe tests transparency eligibility with synthetic pixels.
`DocumentScanProbe` additionally tests synthetic PNG round trip and readback,
refusing overwrite and handling interruption using local test descriptors; it
does not automate the system Files picker.

### Isolated Android 15 crop-suggestion check

Use `scripts/run-scanner-android15-check.py` only from the task that owns the
offline disposable emulator. The app must use
`com.callcraftstudio.anything.scanner.fresh`, with its matching debug runner.
Supply the private ADB port, explicit emulator serial, both built APK hashes,
a new local evidence directory, and `--confirm confirmed-disposable-scanner-guest`.
The launcher refuses a different guest, a connected guest, mismatched APKs, or
a focused stale Files picker or launcher-not-responding dialog. It does not
install APKs or close windows. In the app, the runner uses only a synthetic
bright-page fixture, checks the user-facing corner draft and Apply behavior,
and validates the existing scanner preview and non-destructive export path.
It does not certify real camera capture, edge suggestions in other lighting,
or the behavior of OEM camera/picker apps.

### Save a searchable PDF copy

In **Save PDF copy**, keep **Image PDF** for an image-only document or choose
**Searchable PDF · English** or **Searchable PDF · Bengali (বাংলা)**. Choose one
recognition language for the chosen pages. The existing 64-bit offline OCR
engine reads the cropped, straightened, tuned and rotated page on the device; no
upload is required. Searchable export keeps paper size, image detail, orientation,
page order and visual marks. Marks are not redaction and do not remove underlying
text. Searchable selection is word-based, and a PDF reader must support text search.

The saved-copy receipt reports how many pages received recognized text. A blank or
unreadable page in a mixed export is kept as an image; if none of the selected pages
has text, the scanner asks to try a different photo/language or choose Image PDF
instead of saving an image-only file mislabeled as searchable. **Cancel text
recognition** stops the work after the current native OCR call returns without
changing the draft or writing to the chosen location. Image PDF stays available
when OCR is excluded or the process is 32-bit.

Verification: `scripts/test-scanner-searchable-pdf.sh` runs pinned OCR models
against synthetic English and Bengali pages, checks Unicode phrases and independent
PDF text geometry, compares output pixels for all quarter turns and marks, and
checks that the fixture and model hashes do not change. The Android
`OfflineOcrProbe` checks scanner output against the original image-only render
and exercises platform text search on API 35+ when run on an isolated test build.

### Keep an editable scanner draft

From **Scanner options**, choose **Keep a draft copy**. Or choose **Keep draft**
while closing an unsaved scan. Name the draft, wait for the verified receipt,
then find it in **Saved scan drafts** or **Open a saved draft** on an empty scanner.

The saved copy keeps the original page bytes, page order, rotation, crop,
straightening, cleanup settings and current visual marks. It stays in private
app storage on this device, outside backup. Opening a draft creates a working
copy; editing doesn't change the saved snapshot. Undo steps, private OCR previews
and changes since the last explicit save are not retained across sessions.

The library keeps up to six drafts and 384 MiB total. It never silently removes
an older draft to save a new one. The existing scan and exported PDFs are not
removed when you delete one saved draft. A failed or canceled save isn't listed
as a draft; if a previously saved draft fails verification, it isn't partially
opened.

Host checks: `scripts/test-scan-draft-packet.sh`. The Android
`DocumentScanProbe` also checks exact rendered pages before and after keeping
and reopening a synthetic marked scan when run in an isolated test build.

### Retake or replace one page

Open a page's actions and choose **Retake photo** or **Replace from images**.
Review the current page beside the new image. **Keep current** (or closing the
review) leaves the draft unchanged. **Use new image** replaces only that page
without changing the order of the scan or its other pages.

A new image starts with fresh framing and rotation. If the current page has
cleanup settings or a visual mark, you can choose to carry those over. Preview
shows the new image before these optional edits. Source files and any saved
draft snapshots are not changed; keep a new draft copy to save the replacement
for later. A replacement still requires free space for a temporary private
image, even in a scan already at its 32-page limit.

If Android closes and recreates the scanner before you confirm a retake or
replacement, that result is not applied to a page. Reopen the saved draft and
try again if needed.

Run `scripts/test-scan-page-replacement.sh` for identity, order, capacity and
cancel checks. The isolated Android `DocumentScanProbe` verifies rendered
output and that a prior saved draft still opens with the original page.
