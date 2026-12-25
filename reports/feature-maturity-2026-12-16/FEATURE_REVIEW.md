# PDFchemy Android — feature maturity and underdeveloped areas

**Review date:** 2026-12-16  
**Source baseline:** `4366b105698cb8b95486e1de6511f1a2b88cd70c`  
**Scope:** the Android application source in this repository, including the retained uncommitted native-OCR remediation. Desktop features and marketing claims in the root README are outside scope.

## Executive summary

PDFchemy Android is not an empty shell. It has 62 destinations in the release smoke checklist, real PDF processing engines, an isolated-worker architecture, extensive safety limits, reader navigation, editing, forms, signing, conversion, offline OCR, and foreground audio export.

Its underdevelopment is concentrated in **conversion fidelity, configuration depth, and end-to-end product validation**, rather than in a lack of feature screens. The most important findings are:

1. **The document comparator can under-report or conceal differences.** A visual-diff exception becomes `0%` with no image, and pages with unchanged extracted text can then be counted as identical. Unequal bitmap dimensions are compared only over their intersection. This is a correctness issue, not merely a missing enhancement.
2. **OCR is English-only and rebuilds every page as JPEG plus an invisible text layer.** There is no language, page-range, or quality selection, and existing vector content is not preserved by this workflow.
3. **EPUB conversion is text-only in both directions.** Images and rich document structure are discarded, and non-Latin text can be lost during EPUB-to-PDF conversion.
4. **Office export produces useful but basic OpenXML packages.** Word is plain paragraphs, Excel uses text delimiters rather than spatial table structure, and PowerPoint slides contain page images rather than editable content.
5. **PDF/A and Fast Web View are deliberately incomplete.** Neither currently provides the transformation implied by a full compliance or optimization product.
6. **The 62-route smoke matrix is not evidence of 62 passing device workflows.** Its verification field says manual testing was not run, and the release gate checks that checklist fields are populated rather than executing those workflows.

## Method and confidence

This review traced feature routes through Compose screens, the shared `MainViewModel`, host logic, isolated workers, and selected tests. `FEATURES_REGISTRY.md` was used as a feature inventory, not as proof of runtime correctness. Current source was inspected directly for each material finding.

Classifications used below:

- **Functional defect:** current code can produce an incorrect result under a described condition.
- **Shallow / limited implementation:** the feature exists, but its supported scope or output fidelity is narrow.
- **Confirmed incomplete:** the source explicitly rejects or omits the advertised capability.
- **Validation / reliability gap:** evidence is incomplete; this does not itself prove a defect.
- **Optional enhancement:** roadmap value, not a broken existing promise.

No application tests, emulator tests, physical-device tests, or builds were executed for this read-only review. Historical reports are identified as such and are not treated as fresh execution evidence.

## Implemented feature inventory

| Family | Current functional scope | Maturity observation |
|---|---|---|
| Reader and accessibility | Continuous rendering, zoom, search, outlines, position restoration, reflow themes, offline read-aloud, audio export | Reader/session engineering is substantial; OCR and conversion depth constrain scanned and non-English reading workflows. |
| Page organization | Merge, split, blank/bookmark splitting, reorder/delete/duplicate/rotate, crop, deskew, layout, N-up, booklet | Broad real functionality; device-scale visual and performance acceptance remains separate. |
| Editing and forms | Annotation editor, quick fill/sign, AcroForm fill/flatten, form creation, bookmarks, stamps, numbering, image replacement | Strong breadth; form authoring remains fixed-geometry and lacks radio-group creation. |
| Conversion | Images/PDF, text, Markdown, EPUB, CBZ, tables, DOCX/XLSX/PPTX | Output generation exists; rich fidelity and structure preservation are the main gaps. |
| OCR | Offline Tesseract OCR and searchable PDF generation | Operational backend with important language and rasterization restrictions. |
| Security and compliance | Encryption, redaction, active-content sanitizing, metadata removal, attachments, font inspection, repair, preliminary PDF/A checks | Isolation and fail-closed infrastructure are substantial; standards certification is not implemented. |
| Signing | Visual signatures and RSA/PKCS#12 cryptographic signatures | Basic signing is implemented; long-term validation and broader algorithm support are not. |
| Scanning | GMS document capture, gallery fallback, filters, reorder/delete, continuity into Reader/OCR/compression | Useful on supported devices; fallback capture and editing are limited. |
| Product shell | Searchable tool catalog, opt-in history, localization, theme/settings, billing/ads, open/share flows | Broad integration, but real billing/consent and signed-device acceptance are not certified by the current release record. |

Primary inventory and routing evidence: `FEATURES_REGISTRY.md:10-113`, `app-host/src/main/java/com/pdfchemy/app/MainActivity.kt:888-1065`, and `app-host/src/main/java/com/pdfchemy/app/ui/ToolSearch.kt:32-113`.

## Ranked findings

### F01 — P1 / functional defect: comparison failures and unequal geometry can look identical

**Evidence**

- `generateVisualDiff` catches any `Exception` and returns `0f to null`: `app-host/src/main/java/com/pdfchemy/app/logic/PdfDiffEngine.kt:230-270`.
- A paired page is counted as identical when visual difference is below `0.05%`, both extracted-text lists are empty, and both page indices exist: `app-host/src/main/java/com/pdfchemy/app/logic/PdfDiffEngine.kt:101-109`. There is no “visual comparison failed” state.
- The compared bitmap width and height are each the **minimum** of the two inputs, so non-overlapping areas are never examined: `app-host/src/main/java/com/pdfchemy/app/logic/PdfDiffEngine.kt:230-266`.
- Page alignment is based on extracted text. Two textless pages at the same index receive `0.8` similarity regardless of their rendered content: `app-host/src/main/java/com/pdfchemy/app/logic/PdfDiffEngine.kt:192-216`.
- Text diffing truncates each side to its first 600 nonblank lines without surfacing truncation: `app-host/src/main/java/com/pdfchemy/app/logic/PdfDiffEngine.kt:273-280`.
- Unit tests cover text alignment and quota rejection, not visual exceptions, unequal dimensions, or textless scanned-page changes: `app-host/src/test/java/com/pdfchemy/app/logic/PdfDiffEngineTest.kt:12-116`. The instrumentation test uses two ordinary text fixtures and asserts modified text, not failure handling: `app-host/src/androidTest/java/com/pdfchemy/app/logic/UltimateSuiteFeaturesTest.kt:195-211`.

**User impact**

A render/allocation exception during visual diffing can turn an otherwise text-equivalent pair into an “identical” result. Cropped/resized or image-only revisions can also have differences outside the common bitmap rectangle omitted from the visual percentage. The UI does expose “no visual diff available,” but the summary has already treated the pair as potentially identical: `app-host/src/main/java/com/pdfchemy/app/ui/PdfCompareScreen.kt:232-300`.

**Remediation direction**

Make visual comparison tri-state (`IDENTICAL`, `DIFFERENT`, `UNKNOWN`) and propagate failure instead of converting it to zero. Normalize both pages to a declared comparison canvas, include all added/removed area, and never count `UNKNOWN` as identical. Consider visual/page-geometry hints for aligning textless documents and explicitly mark truncated text results.

**Regression coverage required before closure**

- Injected visual-diff failure must not increment `identicalPages`.
- Same text with changes only outside the smaller bitmap’s bounds must be modified.
- Different image-only pages at the same index must not be called identical.
- Text beyond line 600 must produce either a difference or an explicit truncated/unknown result.

This finding is source-proven control flow; no new runtime reproduction was executed during this review.

### F02 — P1 / shallow implementation: OCR is English-only and rasterizes the whole document

**Evidence**

- The OCR screen offers source selection and export but no language, page-range, rendering-quality, or preserve-existing-content controls: `app-host/src/main/java/com/pdfchemy/app/ui/OcrScreens.kt:47-76` and `:213-258`.
- The backend defaults to `eng` and rejects every other language: `pdf-jail/src/main/java/com/pdfchemy/app/jail/ocr/TesseractOcrBackend.kt:15-34`.
- The factory always constructs that default backend: `pdf-jail/src/main/java/com/pdfchemy/app/jail/ocr/OcrBackendFactory.kt:8-11`.
- Every page is rendered to a bounded bitmap and inserted into a new PDF as JPEG; original page content is not copied into the output: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfOcrEngineWorker.kt:52-109`.
- The invisible text layer uses Helvetica/WinAnsi. On encoding failure it decomposes diacritics and retains only basic Latin/Latin-1 characters; other scripts can become empty: `PdfOcrEngineWorker.kt:131-170`.
- The UI describes “high-precision” indexing without disclosing the English-only restriction: `app-host/src/main/res/values/strings.xml:1331`.

**User impact**

OCR is useful for English scans, but multilingual users cannot select another model. Text/vector PDFs are needlessly rasterized along with scans, affecting sharpness, accessibility, file size, and preservation of original content. Non-Latin searchable output is inherently limited even if recognition were extended without changing the font strategy.

**Remediation direction**

Add explicit language/model management with reviewed offline model packages, page-range and quality controls, and clear model-size requirements. Preserve original page content and add OCR only where needed, or make full rasterization an explicit mode. Use a Unicode-capable embedded font and glyph fallback rather than lossy transliteration. Add multilingual, mixed text/scan, rotated/cropped, vector-preservation, and searchable-text regression fixtures.

### F03 — P1 / shallow implementation: EPUB conversion discards rich content

**Evidence — PDF to EPUB**

- Conversion extracts page text and creates one output chapter per page, using outline titles only as labels: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfToEpubEngine.kt:45-79`.
- Each extracted line becomes a paragraph; no PDF image, link, table, font, or semantic style is converted: `PdfToEpubEngine.kt:133-159`.
- The OPF manifest contains navigation, NCX, CSS, and chapter XHTML entries, but no media resources: `PdfToEpubEngine.kt:212-239`.

**Evidence — EPUB to PDF**

- XHTML is reduced to plain text before fixed-format A4 rendering: `PdfToEpubEngine.kt:346-404` and `:436-454`.
- `sanitizeText` drops characters it cannot map into its limited output set, which includes non-Latin writing systems: `PdfToEpubEngine.kt:456-489`.
- EPUB OPF/HTML parsing uses regular expressions rather than an XML/DOM parser: `PdfToEpubEngine.kt:284-339`.

**Validation limitation**

The existing tests generate two text-only PDF pages and verify EPUB container entries or a text round trip. They do not test images, links, tables, CSS, heading semantics, non-Latin text, or real third-party EPUB structure: `app-host/src/androidTest/java/com/pdfchemy/app/logic/PdfToEpubEngineTest.kt:29-105`.

**User impact**

Illustrated books, textbooks, multilingual titles, and layout-rich publications lose meaningful content even when conversion returns success. One-chapter-per-page also produces an artificial book structure rather than semantic chapters.

**Remediation direction**

Define a documented text-only tier if that is the intended scope, and report omitted non-text content. For full conversion, use namespace-aware XML and HTML parsers, preserve media with bounded resource resolution, retain hyperlinks and heading hierarchy, derive chapters from actual structure, and embed Unicode fonts. Add third-party EPUB and rich-PDF fixtures plus EPUBCheck/OpenXML-style output validation as appropriate.

### F04 — P1 / shallow implementation: Office export is basic extraction/repackaging, not layout-faithful conversion

**Evidence**

- Word export extracts all page text and writes each nonempty line as a paragraph: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/OfficeExportEngineWorker.kt:29-59` and `:272-287`. It does not export source images, positioned text, tables, or font styling.
- Word uses one fixed US Letter page size and margins, regardless of source page geometry: `OfficeExportEngineWorker.kt:289-293`.
- Excel splits lines on tabs, repeated spaces, or commas and writes all pages into one worksheet: `OfficeExportEngineWorker.kt:306-325` and `:385-435`. This path does not use the separate spatial table extractor.
- PowerPoint renders each page to JPEG and inserts one picture per slide: `OfficeExportEngineWorker.kt:96-127` and `:499-512`. This preserves appearance better, but does not create editable text or objects.
- The PowerPoint information string promises title headers and bullet points, although the shown generator emits page pictures: `app-host/src/main/res/values/strings.xml:611`.
- Existing Word/Excel tests check successful export and required ZIP/XML parts, not visual or structural fidelity: `app-host/src/androidTest/java/com/pdfchemy/app/logic/OfficeExportEngineTest.kt:82-136`. The PowerPoint test explicitly verifies page pictures: `OfficeExportEngineTest.kt:138-174`.

**User impact**

The output files are valid deliverables for simple extraction or presentation snapshots, but users expecting editable equivalents of complex PDFs will encounter major restructuring and omitted visual content in Word/Excel.

**Remediation direction**

Label modes accurately: “editable text extraction” for DOCX/XLSX and “page-image slides” for PPTX. Reuse positioned-text/table analysis for Excel, preserve source page sizes in Word, add images and basic styles incrementally, and test with mixed-layout documents. Remove or implement the unsupported PowerPoint title/bullet claim.

### F05 — P2 / confirmed incomplete: PDF/A is a five-check preview, not validation or conversion

**Evidence**

- The worker itself describes the checks as presence-only and says none establishes ISO 19005 conformance: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfArchiveValidatorEngineWorker.kt:22-24`.
- Checks cover encryption, output-profile presence, metadata presence, referenced page-font embedding, and selected catalog actions. Profile contents, XMP declarations, nested resources, and font programs are not validated: `PdfArchiveValidatorEngineWorker.kt:30-65`.
- The result always reports `isCompliant=false` and `NOT_CERTIFIED`: `PdfArchiveValidatorEngineWorker.kt:66-74`; the host also hardcodes `isCompliant=false` at `app-host/src/main/java/com/pdfchemy/app/logic/PdfArchiveValidatorEngine.kt:44-50`.
- Conversion explicitly throws `UnsupportedOperationException`: `PdfArchiveValidatorEngineWorker.kt:77-80` and `PdfArchiveValidatorEngine.kt:61-65`.

**Assessment**

The fail-closed labeling is good and should remain. The gap is the absence of actual conformance validation and conversion; the five-check pass count must not be presented as a compliance score.

**Remediation direction**

Keep the feature named “Preliminary PDF/A checks” throughout the UI. For real support, select a specific PDF/A part/conformance level, use an independent validation engine and standards corpus, and separate conversion from verification. Do not turn these checks into a certification claim.

### F06 — P2 / confirmed incomplete: Fast Web View neither detects linearization nor generates it

**Evidence**

- The worker always returns `isLinearized=false` and `NOT_VERIFIED`; no structural linearization validator exists: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfLinearizeEngineWorker.kt:18-25`.
- The host ignores the worker’s compatibility `isLinearized` value and constructs `LinearizeStatus(false, ...)`: `app-host/src/main/java/com/pdfchemy/app/logic/PdfLinearizeEngine.kt:20-25`.
- Optimization explicitly fails without touching output: `PdfLinearizeEngine.kt:34-38` and `PdfLinearizeEngineWorker.kt:28-31`.
- The screen displays “Fast Web View” as disabled and shows a permanently disabled optimization button: `app-host/src/main/java/com/pdfchemy/app/ui/LinearizePdfScreen.kt:165-188` and `:227-235`.

**User impact**

The current route provides file/page information, not a useful linearization diagnostic. A file that really is linearized still cannot be identified as such.

**Remediation direction**

Either implement parsing of the linearization dictionary and validation of hint-table/page ordering, plus a genuine writer, or rename the route to PDF information and remove the disabled action/status implication. Keep generation unavailable until output linearization can be independently verified.

### F07 — P2 / shallow implementation: form authoring lacks geometry editing and radio groups

**Evidence**

- The canvas supports tap gestures to create or select a field, not drag-to-move or handles for resizing: `app-host/src/main/java/com/pdfchemy/app/ui/FormBuilderScreen.kt:458-512`.
- New field dimensions are fixed ratios by type: `FormBuilderScreen.kt:671-704`.
- Editing changes only name, default value, and dropdown options; delete is available, but geometry is not editable: `FormBuilderScreen.kt:720-789`.
- The toolbar exposes text, checkbox, dropdown, and signature only: `FormBuilderScreen.kt:413-445`.
- Radio remains in the enum/model but creation throws `UnsupportedOperationException`: `FormBuilderScreen.kt:60-66` and `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/AcroFormEngineWorker.kt:364`.

**User impact**

Simple forms can be authored, but precise alignment requires deleting/recreating fields, and common mutually exclusive choices cannot be built. This is below the expected depth of a visual form builder.

**Remediation direction**

Add selection, drag/resize, snapping, duplicate, keyboard/accessibility alternatives, and validation for unique field names. Implement radio groups with group semantics and widget appearance streams. Add rotated/cropped-page and multi-page authoring tests plus editing persistence/recovery tests.

### F08 — P3 / limited implementation: non-GMS scanning fallback is gallery import, not camera scanning

**Evidence**

- Camera scanning is launched through Google Mobile Services document scanning: `app-host/src/main/java/com/pdfchemy/app/ui/ScanPdfScreen.kt:327-343`.
- If GMS startup fails, the fallback opens the image picker: `ScanPdfScreen.kt:344-347`; the fallback implementation reads selected gallery images: `ScanPdfScreen.kt:164-188`.
- Post-capture filters are fixed color matrices, and the available page operations are reorder/delete/filter rather than local crop, perspective, or rotation editing: `ScanPdfScreen.kt:435-600` and `:607-650`.

**User impact**

The main GMS path offers real document capture. Devices without a working GMS scanner lose camera capture rather than receiving a local equivalent, and gallery-only imports lack document edge/perspective correction inside the app.

**Remediation direction**

Treat gallery import as an explicitly limited fallback and add a local camera path with bounded capture, manual crop/rotation, and perspective adjustment if broad device support is a goal. Test GMS unavailable, denied permission, interrupted capture, and low-memory multi-page scenarios.

### F09 — P3 / limited implementation: Repair Studio is a generic load-and-rewrite recovery path

**Evidence**

- Diagnosis checks for header/EOF substrings and attempts PDFBox loading, with a generic syntax/XRef message on failure: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfRepairEngineWorker.kt:20-31`.
- Repair optionally adds a header and EOF, loads through PDFBox, and saves the resulting document: `PdfRepairEngineWorker.kt:33-50`.
- The UI provides a coarse diagnostic summary and one repair action, without per-object recovery details or before/after page review: `app-host/src/main/java/com/pdfchemy/app/ui/RepairPdfScreen.kt:245-309`.

**Assessment**

This can legitimately recover files that PDFBox’s parser can reconstruct; it is not evidence of guaranteed recovery for all broken streams or damaged page content. The limitation is feature depth and recovery transparency, not proof that every repair fails.

**Remediation direction**

Report which recovery stages succeeded, require nonzero readable pages, provide before/after page counts and previews, and build a corpus covering broken XRefs, truncated streams, damaged fonts/images, encrypted files, and unrecoverable content. Preserve failure without publishing partial output.

### F10 — P3 / optional advanced capability: cryptographic signing lacks long-term-validation features

**Evidence**

- Imported signing keys must be RSA: `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/AndroidPdfCryptoSigner.kt:107-123`; CMS uses `SHA256WithRSA`: `AndroidPdfCryptoSigner.kt:39-50`.
- Signature time is the device’s local calendar time: `AndroidPdfCryptoSigner.kt:168-183`.
- The self-signed generator explicitly establishes no trusted identity: `AndroidPdfCryptoSigner.kt:126-155`.
- No trusted timestamp, revocation material, LTV/DSS update, or certificate-chain trust validation is present in this signer.

**User impact**

Basic cryptographic signatures are implemented, but users should not equate them with long-term, independently trusted signature validation. RSA-only import also excludes ECDSA identities.

**Remediation direction**

Document the current trust boundary. If required by the product, add algorithm agility, certificate/path validation with explicit trust policy, RFC 3161 timestamps, revocation/DSS support, incremental-update validation, and interoperability tests in independent PDF readers. Network-backed timestamp/revocation features would need an explicit privacy/consent design.

## Validation and reliability gaps

### V01 — The current release record is HOLD, not feature-complete certification

`CURRENT_RELEASE_STATUS.md:1-5` records Android 2.1.0 as **HOLD** as of 2026-10-24. Its final gates still require exact-final-source artifacts and tests; signed physical workflows, final export forensics, real Play Billing/UMP checks, accessibility, performance, printer/foldable/protected-device checks, and release decisions remain open: `CURRENT_RELEASE_STATUS.md:31-43`.

The same document’s Editor page-size defect is historical, not a current-source finding here. Current source now contains `EditorPageGeometrySecurityTest` cases for 300×200 points, A4/Letter, fractional geometry, offsets, and rotations at `app-host/src/androidTest/java/com/pdfchemy/app/security/EditorPageGeometrySecurityTest.kt:32-43`. Those tests were inspected, not executed in this review.

### V02 — The 62-route checklist does not execute 62 workflows

The checklist states that manual device testing was not executed: `reports/release-candidate-2026-10-06/tool-smoke-matrix.md:3-5`. Its JSON contains 62 verification entries, and sampled/all-read structure is a manual checklist rather than a result log: `reports/release-candidate-2026-10-06/tool-smoke-matrix.json:1-560`.

The release gate checks route-set equality and nonempty `input`, `operation`, `output`, `open_share`, `cancel`, and `verification` fields: `scripts/check_release_gate.py:68-75`. It does not parse a passing runtime status or run those operations. Passing this gate therefore cannot support a claim that every feature passed device smoke testing.

### V03 — Several tests establish containers, not user-facing fidelity

The EPUB and Office tests described in F03/F04 are useful structural regressions but do not certify rich-content preservation or professional Office layout. Comparator tests likewise omit the highest-risk visual failure modes. Future acceptance should assert semantic and visual output properties, not only successful return values and ZIP entries.

### V04 — Native OCR physical coverage remains incomplete

The retained native remediation receipt says no physical-device validation of the corrected artifact ran, and physical ARM32 remains outstanding: `reports/security-fixes-2026-11-09/SCAN04_NATIVE_OCR.md:82-86`. This is a hardware-validation gap for the corrected native dependency; it is not evidence of a feature failure on ARM32.

## Explicit roadmap / optional enhancements

These are confirmed absent or deliberately rejected, but should not inflate the defect count:

- Directory-wide multi-document search: `FEATURES_REGISTRY.md:173-175`.
- A unified multi-file batch studio beyond the existing batch-compression workflow: `FEATURES_REGISTRY.md:175`.
- MP3 audio export; current choices are AAC/M4A and WAV: `FEATURES_REGISTRY.md:176` and `app-host/src/main/java/com/pdfchemy/app/logic/audio/AudioExportDependencies.kt:12-18`.
- CBR/RAR and CB7/7-Zip conversion. The registry heading mentions CBR, but its notes and implementation reject those formats with conversion guidance: `FEATURES_REGISTRY.md:47` and `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/ComicBookEngineWorker.kt:207-217`. Correct the heading if CBR is not planned.

## What is already substantial

- **Reader-first navigation and state handling.** The app preserves reader-to-tool continuity, has normalized document identity, persistent reader positions, cancellable rendering, bounded bitmap caching, search, outlines, and accessibility semantics. Evidence: `app-host/src/main/java/com/pdfchemy/app/ui/MainViewModel.kt:328-409` and `FEATURES_REGISTRY.md:104-113`.
- **Worker isolation and hostile-input boundaries.** Staging, quotas, response validation, operation ownership, and host-owned publication are designed as system-wide invariants rather than per-screen afterthoughts. Evidence: `FEATURES_REGISTRY.md:91-100`.
- **Broad real editing and document tooling.** Redaction, find/replace, form fill/flatten, image replacement, bookmarks, attachments, metadata, sanitizing, signing, and layout have dedicated implementations and regression suites. This review does not re-certify them, but they are materially more than placeholder screens.
- **Offline OCR packaging and safety.** OCR uses an in-memory model, isolated execution, bounded recognition results, and reviewed native provenance. The concerns in F02 concern product scope and output fidelity, not a recommendation to weaken those safeguards.
- **Foreground audio export.** WAV and AAC/M4A export have persistent job state, cancellation/publication handling, offline voice policy, codec checks, and bounded output logic: `app-host/src/main/java/com/pdfchemy/app/logic/audio/AudioExportService.kt:113-160` and `AudioExportDependencies.kt:12-20`.
- **Honest fail-closed behavior in compliance tools.** PDF/A and Fast Web View do not currently claim successful conversion. That restraint should be preserved while their product scope is improved.

## Recommended order of work

1. **Fix comparison correctness first:** fail closed on unknown visual results, cover all pixels/geometries, and add the four F01 regressions.
2. **Correct user-facing claims and capability labels:** especially OCR precision/language, PowerPoint content, PDF/A scope, and Fast Web View inspection.
3. **Deepen OCR:** language/model selection, Unicode output, page ranges, quality controls, and original-content preservation.
4. **Define conversion tiers:** make text-only/image-slide modes explicit, then add rich EPUB and editable Office fidelity with semantic output tests.
5. **Complete form geometry editing and radio groups:** these are contained, high-use authoring improvements.
6. **Improve scan fallback and repair transparency:** prioritize according to telemetry-free support reports and target-device requirements.
7. **Close validation with exact-source evidence:** execute the 62-route checklist deliberately on a signed/minified candidate, add rich conversion fixtures, run accessibility/performance checks, and retain physical ARM32 plus other required hardware results.

## Unknowns requiring runtime or manual verification

- Actual frequency of comparison rendering failures and visual appearance on real scanned corpora.
- OCR recognition quality across devices, scan resolutions, and languages once more models are introduced.
- Opening/editing fidelity in Microsoft Office, LibreOffice, and common EPUB readers for complex real-world files.
- GMS scanner availability and fallback experience across target devices.
- Accessibility, memory, latency, cancellation, SAF-provider behavior, and long-document reliability on physical phones/tablets/foldables.
- Real Play Billing, consent/privacy options, ad behavior, and signed release-package acceptance.

These unknowns should remain open until observed. None is marked passed by this report.
