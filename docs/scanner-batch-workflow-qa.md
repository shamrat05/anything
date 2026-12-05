# Scanner batch edit QA

## Workflow reference

The scanner applies filters and rotation to all or selected pages. All processing is local.

## Device acceptance

Use only disposable images in an isolated test build (for example, numbered pages with distinct colors).

1. Open Document scanner, import three images, and finish the smart-crop review if shown. If possible, apply different crops to two pages and a visual mark to the third. Record page order and source hashes.
2. Tap the visible **Batch edit** control. It should start with all three selected but no pending changes. Clear the selection and confirm nothing can be applied.
3. Select pages 1 and 3. Choose **Black & white** and **Rotate right**. Confirm the live preview and before/after on pages 1 and 3, page 2 is marked unselected, and the fixed Apply button says **Apply to 2 pages**. Cancel once and confirm all three draft previews are unchanged.
4. Repeat and apply. Verify 1 and 3 changed, 2 did not, and page order, crops, and visual-mark state survived. Export a new PDF copy to the synthetic folder, reopen the exact output, and check those same rules including mark visibility. Check source hashes again.
5. Rotate page 3 individually. In Scanner options use **Undo last batch edit**. This should restore page 1 without overwriting the later edit to page 3. Verify 2 is still untouched and source hashes still match.
6. Try the workflow on a smaller screen or increased font size. Scroll from preview to page selection and back; the Cancel and Apply actions should stay reachable. With TalkBack, confirm the checkbox state, preview page, and apply count can be understood.

The filter applies its preset parameters to selected pages but preserves the source, page crop/perspective, mark, and order. Rotation is relative to each selected page's existing orientation. Existing visual marks are not drawn in this cleanup preview; they remain in the exported PDF.

## Host coverage

`bash scripts/test-scan-batch-edit.sh` covers immutable recipe handling, normalizing quarter turns, no-op detection, filter defaults, custom-setting replacement when explicitly selecting a preset, crop/perspective preservation, and actual cutoff pixels. It does not cover physical dialog navigation, tap behavior, PDF rendering, cancel races on Android, or comparative performance.
