# PDFchemy Android — feature maturity implementation and validation

**Implementation date:** 2026-12-16  
**Source baseline:** `4366b105698cb8b95486e1de6511f1a2b88cd70c`  
**Source review:** `FEATURE_REVIEW.md`  
**Repository state:** local working-tree changes only; no commit, push, or pull request was created.

## Implemented scope

| Finding | Implementation | Regression coverage |
|---|---|---|
| F01 — comparator correctness | Visual comparison is fail-closed, unequal page geometry is included in the comparison canvas, textless pages cannot inherit a false identical result, and text truncation is surfaced. | Injected visual failures, out-of-intersection changes, image-only differences, and text beyond the former 600-line bound. |
| F02 — OCR depth | Added reviewed English, German, French, Romanian, Russian, and Spanish offline models; language, page selection, and recognition-quality controls; original-page preservation; and embedded Unicode searchable text that rejects unsupported glyphs rather than discarding them. | Model policy/options unit tests, native artifact compatibility, multilingual OCR, preservation, and searchable-text instrumentation. |
| F03 — EPUB fidelity | Added namespace-aware OPF/XHTML parsing, bounded canonical resource resolution, images/tables/headings/links, outline-derived chapter structure, EPUB 3/NCX navigation, and Unicode EPUB-to-PDF output with explicit unsupported-glyph failure. Complex layout remains an approximation. | Rich EPUB and PDF fixtures, malformed/bounded resource handling, Unicode text, and navigation structure. |
| F04 — Office export | DOCX now preserves source page geometry and extracts headings, bold text, paragraphs, and images. XLSX uses positioned cells on one worksheet per source page with numeric typing and formula-injection protection. PPTX is explicitly identified as page-image slides, not editable page objects. | Structural OpenXML checks plus positioned text, images, geometry, numeric cells, and formula-safety cases. |
| F05 — preliminary PDF/A checks | Preserved fail-closed behavior. No ISO 19005 certification or PDF/A conversion claim was added. | Existing fail-closed validation remains applicable. |
| F06 — Fast Web View information | Kept generation unavailable and retained `NOT_VERIFIED`; the registry describes the route as inspection only. No linearization writer or certification claim was added. | Existing disabled-path behavior remains applicable. |
| F07 — form authoring | Added drag/move, bottom-right resize, snapping, duplication, percentage geometry, unique-name/default-option validation, grouped radio options, and saved-state restoration. Every radio option receives an explicit child widget and appearance. | Geometry, snapping, duplication, validation, restoration, rotated/cropped pages, radio group semantics, and widget appearance tests. A PDFBox parent-widget defect found during implementation was fixed and covered. |
| F08 — scanning fallback | Added private local-camera capture when GMS is unavailable, explicit gallery/manual-crop labeling, bounded bitmap decoding, multi-page capture, crop margins, and quarter-turn rotation. Automatic perspective correction is claimed only for the GMS path. | Local crop/rotation geometry and invalid-input instrumentation passed. GMS loss, camera denial, interrupted capture, low-memory multi-page capture, and physical-camera quality still require target-device/manual acceptance. |
| F09 — repair transparency | Added header, EOF, original page-tree, and recovery-stage diagnostics; scratch normalization/rebuild; nonzero readable-page enforcement; output reopen verification; source/recovered page counts; and first-page previews. Unrecoverable input does not publish partial output. | Truncated-EOF diagnosis and successful rebuild, unrecoverable input/no-partial-output, response-contract, and preview-result coverage. Damaged fonts/images, broken-XRef variants, and encrypted-input recovery remain corpus-validation work. |
| F10 — signing trust boundary | Documented RSA/SHA-256, device-local signing time, and embedded certificate chains without trust-path validation. No trusted timestamp, revocation/DSS, LTV, or ECDSA support is claimed. Importing a PKCS#12 identity is not presented as establishing enterprise compliance. | Existing signing behavior retained; no network-backed trust feature was introduced. |
| Localized claims | Removed 14 stale capability entries from each of 20 localized resource files so they use reviewed English fallback text instead of retaining false translations. | Android resource compilation and unit validation passed. |
| Feature registry | Updated scanning, EPUB, Office, OCR, form builder, repair, and signing rows to match current behavior and limitations. | Documentation reviewed against the implementing source. |

The custom Tesseract4Android remediation is preserved. The AAR SHA-256 remains `43aa9d076ab01519fea8550d7e5352b0e8bc9aee35a7bd35b99cc238ef7a1a1c`; the native CVE gate was not suppressed, allowlisted, or bypassed.

## Validation environment

- Host JDK: `21.0.13.1+2` from the task-local JDK.
- Android SDK: `E:\Android_SDK`.
- Emulator: API 34 / Android 14, `x86_64`, AVD `pdfchemy-api34-x86_64`.
- No physical Android device was connected during this validation run.

## Executed checks and actual results

### Native OCR provenance and security gate

```bash
python3 -B -m unittest tools.test_check_native_ocr && python3 -B tools/check_native_ocr.py check
```

**Passed.** 33 unit tests passed. Four ABIs and all 16 native-library hashes were verified. The OSV gate reported zero non-withdrawn findings for all pinned Git components.

### Host and module unit tests

```bash
./gradlew testDebugUnitTest --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
```

**Passed:** `BUILD SUCCESSFUL`. The result XML records **977 tests, 0 failures, 0 errors, 0 skipped**: app-host 646, pdf-ipc 127, and pdf-jail 204. `pdf-renderer` has no unit-test suite.

### Focused device regressions completed before the broader run

```bash
./gradlew :app-host:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.pdfchemy.app.logic.AcroFormAndRedactionAuditTest --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
```

**Passed:** 6 tests, 0 failed.

```bash
./gradlew :app-host:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.pdfchemy.app.logic.PdfRepairEngineTest,com.pdfchemy.app.ui.ScanPageEditorTest --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
```

**Passed:** 4 tests, 0 failed, including unrecoverable-input and no-partial-output coverage. Focused form geometry/validation and saved-state restoration tests also passed in the unit-test run above.

### Broader instrumentation

The first full `:app-host:connectedDebugAndroidTest` invocation was expected to run 614 tests, but the emulator went offline during `StartupWindowRegressionTest.repeatedNormalLaunchAndRecreationInstallsContent`. That invocation did not complete the suite.

Two isolated `StartupWindowRegressionTest` attempts also ended when the emulator disappeared. The first used a windowed software-graphics emulator with 3,072 MiB RAM and two cores; the second used a clean headless software-graphics emulator with 2,048 MiB RAM and two cores. Neither produced a passing startup result. Captured Android logs show the app activity reaching `RESUMED`; no application fatal exception was found before ADB disconnected. The logs do contain severe system/GMS stalls, so the evidence does not distinguish an app-triggered device failure from an emulator/host failure.

A hardware-accelerated API 34 emulator with 3,072 MiB RAM and four cores was then used to run all instrumentation except the two startup tests:

```bash
./gradlew :app-host:connectedDebugAndroidTest --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process -Pandroid.testInstrumentationRunnerArguments.notClass=com.pdfchemy.app.StartupWindowRegressionTest
```

**First completed result:** 612 tests ran; 610 passed and 2 failed. Both failures were in `TableExtractorUserPathTest`: preview extraction and CSV file export. Device logs show that the isolated worker failed to attach within Android's service-start timeout for the first case and suffered a service-execution ANR for the second, during severe emulator stalls. No application fatal exception was recorded for either case.

The affected class was rerun on its own:

```bash
./gradlew :app-host:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=com.pdfchemy.app.ui.TableExtractorUserPathTest --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
```

**Focused rerun:** `BUILD SUCCESSFUL`; 6 tests, 0 failed. Both previously failing real-worker paths passed. This does not erase the broad-run failures; a further broad run is required before treating them as environment-only failures. No extraction implementation was changed in response.

A separate hardware-accelerated `StartupWindowRegressionTest` invocation failed during `repeatedNormalLaunchAndRecreationInstallsContent`. A runtime thread dump placed the instrumentation thread in `ActivityScenario.recreate()` → `waitForActivityToBecomeAnyOf()` → `Instrumentation.waitForIdleSync()`, with the app main thread in hardware rendering. The emulator then went offline; Gradle reported one failed test, an incomplete two-test run, and no usable application assertion failure.

The other startup method was then run independently:

```bash
./gradlew :app-host:connectedDebugAndroidTest '-Pandroid.testInstrumentationRunnerArguments.class=com.pdfchemy.app.StartupWindowRegressionTest#backgroundAndResumeRetainsContent' --no-daemon --no-configuration-cache --max-workers=2 -Pkotlin.compiler.execution.strategy=in-process
```

**Passed:** `BUILD SUCCESSFUL`; 1 test, 0 failed. Device logs confirm all 10 background/resume cycles retained the same activity, task, content container, and Compose view with the expected lifecycle sequence. `repeatedNormalLaunchAndRecreationInstallsContent` is not counted as passed.

A second 612-test non-startup instrumentation run is in progress to recheck the two broad-run table failures.

## Outstanding validation and limits

- A clean broader instrumentation rerun remains necessary. The full 614-test single-run result is not established because startup validation has repeatedly coincided with emulator loss or prolonged stalls.
- Physical ARM32 (`armeabi-v7a`) and ARM64 (`arm64-v8a`) validation remains outstanding. The available runtime coverage is x86_64 emulator coverage only; no physical-device result is claimed.
- Complex real-world EPUB/Office interoperability, GMS camera behavior, accessibility, memory/latency, SAF-provider behavior, and long-document reliability still require their target-device/manual acceptance.
- PDF/A certification/conversion and Fast Web View generation remain unavailable by design.
- No signed/minified release acceptance, real Play Billing/UMP validation, or 62-route manual smoke certification is claimed by this record.
