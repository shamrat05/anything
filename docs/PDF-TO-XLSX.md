# Export a local PDF table to Excel

On Android 15+ with platform PDF text analysis, open a directly accessible PDF in Anything, navigate to the table page, and choose **More file actions → Export page table to Excel**. The screen shows a row and column grid before **Save XLSX copy** becomes available. The trusted local system picker creates a new file; existing populated files and the source PDF are never written. If a write cannot be verified, no completed copy is claimed; the system picker may have created an incomplete new file.

- This converts **one selected page with one simple table** into a workbook with real editable cells. If the source spans multiple pages, choose and review each page separately; the UI identifies the selected page, and never combines or searches other pages for a table. It intentionally does not offer OCR, arbitrary PDF-to-Excel parity, multiple tables, merged cells, multi-line cells, consolidated sheets or pixel-perfect layout. Text outside the table is not silently dropped.
- All values are stored as strings, including identifiers, leading zeros, locale separators, dates, and text starting with `=`, `+`, `-`, or `@`. The user can explicitly format cells in Excel afterward. No formulas, macros, hyperlinks, or external workbook links are output.
- The independent `PdfWordGeometry.Source` API exposes bounded selectable words and optional verified vector rules. Reconstruction separates complete explicit rules from conservative alignment. Android API 35’s PDF text API may return a flattened stream with no geometry. The Android adapter requires a platform `searchText` rectangle at the original starting index for each exact word, then infers only full rectangular layouts that have consistent left edges, shared column gaps, and regular row spacing. It does not claim vector ruling detection on Android. An engine returning ambiguous or unmatched bounds, unsupported line reading order, an image-only page, or a sparse text-only table cannot export. The UI labels alignment as inferred and asks for a review.
- Per-page bounds, output size, maximum cell count and extraction time budget are enforced. No cloud call, PDF library download, storage permission change, or OCR dependency is required.

## Evidence and next verification

[Synthetic host acceptance](../scripts/test-pdf-workbook.py) gets actual word positions from Poppler, actual vector rules from PDFPlumber, runs the exact Java reconstruction/writer, then reopens each output with OpenPyXL. The ruled sample preserves every expected cell with both input modes; missing-cell and raster samples produce no workbook. OpenPyXL is only an independent test reader. The script uses locally installed Java, Poppler, PDFPlumber and OpenPyXL; these are not app dependencies.

The pinned Android probe checks the actual platform extractor, exact cells and review UI using only app-private synthetic fixtures. It is built separately from production and never chooses a save destination.

```sh
./gradlew -PfastsearchApplicationId=com.callcraftstudio.anything.pdfxlsx.fresh :app:assembleGithubDebug :app:assembleGithubDebugAndroidTest
adb -s <disposable-emulator> shell am instrument -w -e emulatorShared true com.callcraftstudio.anything.pdfxlsx.fresh.test/dev.fastsearch.android.PdfWorkbookProbe
```

The separate stock Files Save Copy probe exercises the actual Android picker on the **pinned, disposable Android 15 AOSP guest**, not a real phone. Install the two debug artifacts above on that guest. Open it unlocked with US-English system UI, a stock Files picker and an otherwise fresh Downloads folder. Run:

```sh
python3 scripts/test-pdf-workbook-stock-files.py \
  --serial emulator-5554 --confirm confirmed-disposable-xlsx-files-guest \
  --evidence /tmp/anything-xlsx-save-copy-evidence
```

Set the emulator serial to the confirmed disposable instance and keep the host evidence path new. The Python host needs OpenPyXL. The harness hard-pins the guest fingerprint and test app package, provisions one uniquely named synthetic Downloads folder and one nonempty same-name sentinel, then passes only that folder name to the probe. The probe opens review for page 2, checks the analyzed table, opens stock Files, finds that folder, cancels, and reopens Files to save without accepting any overwrite prompt. It verifies the numbered copy status and checks the private source PDF is byte-identical. The host pulls the sentinel and separate copy, checks the sentinel stayed identical, opens the actual copied workbook with OpenPyXL and checks all 12 editable text cells, their types, and absence of hyperlinks. No content-provider stub, alternate picker, or real files participate. The synthetic Downloads folder and local evidence are left for QA; do not run against any populated or personal environment.

A host-only run can verify previously pulled files with `--verify-only <uniquely-named-evidence-subdirectory>`, but does not prove the picker itself ran. A different Files build, locale or screen layout may not expose the expected accessibility controls; stop and investigate any timeout rather than counting it as acceptance. If widening coverage, verify in Excel or LibreOffice and across distinct Files builds and supported Android versions.

Design references: [Tabula’s ruling and stream extraction distinctions](https://github.com/tabulapdf/tabula-java), [Android PageMatchBounds](https://developer.android.com/reference/android/graphics/pdf/models/PageMatchBounds), [AOSP flattened getTextContents implementation](https://android.googlesource.com/platform/packages/providers/MediaProvider/+/26bdd2a6d41f748a790f4bba04b524ad99c9b907/pdf/framework/java/android/graphics/pdf/PdfProcessor.java).

## Native isolation

All new XLSX-specific `PdfRenderer` calls execute in a non-exported isolated process. The main process grants only one read-only regular PDF descriptor (max 20 MB) and a page index. The isolated process independently checks the open mode, never receives a path or a writable descriptor, and runs with no inherited browser, storage or app permissions. The client accepts replies only from Android-isolated UIDs and decodes bounded strings and coordinate arrays. A 12-second client timeout unbinds; the isolated process enforces an 11-second per-extraction watchdog and terminates only its own UID if the native call stalls. Activity disposal unbinds and drops pending results. Host reconstruction and workbook writing require no native parser.
