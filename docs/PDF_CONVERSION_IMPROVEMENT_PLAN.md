# PDF-to-Office Conversion Improvement Plan

**Status:** Planning document  
**Prepared:** 2026-12-13  
**Repository:** `kiss2oblivion/pdfchemy-android`  
**Target branch for this document:** `docs/pdf-conversion-improvement-plan`  
**Scope:** PDF-to-Word first; PDF-to-Excel and PDF-to-PowerPoint follow-on recommendations  
**Implementation status:** No implementation changes are included in this document.

---

## 1. Executive summary

The current PDF-to-Word path is primarily a text-extraction-and-packaging pipeline. It extracts page text and writes that text into a DOCX archive. It does not yet reconstruct the PDF as a structured, spatially laid-out document.

That distinction explains the main quality gap: a DOCX file can be generated successfully while losing paragraph structure, typography, columns, tables, images, page geometry and other layout information. A scanned PDF can also yield an empty or nearly empty Word document because the Word export path calls native text extraction directly and does not currently invoke the OCR fallback used elsewhere in the text-extraction subsystem.

**Recommended direction:** retain the existing isolated-process architecture, PDFBox integration, IPC contracts and transactional output pipeline. Replace and progressively extend the Word conversion algorithm. Introduce a structured intermediate document representation (IR) between PDF analysis and DOCX generation. Use native PDF text extraction where reliable, OCR where needed, and a hybrid approach for mixed documents.

The target is high-quality editable reconstruction, not a guarantee of pixel-perfect PDF-to-Word fidelity. PDF and Word have different layout models, and some source documents will require approximation.

## 2. Current implementation findings

The following findings are based on static source inspection of the repository's `main` branch. They are not a claim that a fresh build, automated test run or physical-device test was performed.

### 2.1 PDF-to-Word

Relevant files:

- `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/OfficeExportEngineWorker.kt`
- `app-host/src/main/java/com/pdfchemy/app/logic/OfficeExportEngine.kt`
- `app-host/src/main/java/com/pdfchemy/app/ui/MainViewModel.kt`
- `app-host/src/main/java/com/pdfchemy/app/logic/PdfGateway.kt`
- `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfTextExtractorWorker.kt`

Observed behaviour:

1. The worker opens the PDF with PDFBox.
2. It calls `PdfTextExtractorWorker.extractAllPagesText(doc)`.
3. It packages extracted page text into a DOCX OpenXML ZIP archive.
4. Each non-empty extracted line is emitted as an individual Word paragraph.
5. The generated page size is hardcoded to US Letter dimensions.
6. The Word export path does not currently call the OCR fallback path.
7. The worker reports success after writing the archive; it does not first enforce a meaningful-content threshold.
8. The host wrapper converts unsuccessful worker responses into generic exceptions, losing useful failure detail at the UI boundary.

Consequences:

- Paragraphs and line groupings are not reconstructed reliably.
- Font family, size, weight, italic, colour, alignment, indentation and spacing are not represented as document formatting.
- Page dimensions and orientation are not faithfully carried across.
- Columns, tables, images, headers, footers, lists and complex page structures are not reconstructed.
- Scanned PDFs may produce empty or nearly empty DOCX output while the operation is reported as successful.
- A DOCX archive being syntactically generated is not sufficient evidence that the conversion is useful.

### 2.2 PDF-to-Excel

The current Excel path extracts text and applies heuristics to split it into rows and cells (including tab, repeated-space and comma-based splitting). This is not equivalent to table detection.

Risks include:

- Prose being mistaken for tabular data.
- Columns being split inconsistently.
- Numeric values and labels being assigned to the wrong cells.
- Actual tables being lost when their visual alignment is not represented by the extracted text separators.

The Excel converter should eventually consume the same page-analysis and layout IR as Word, with a table-detection and spreadsheet-mapping stage of its own.

### 2.3 PDF-to-PowerPoint

The current PowerPoint path creates slides containing page images. This is a reasonable visual-preservation mode, but the resulting slide content is not an editable reconstruction of the original text, shapes or tables.

Keep this mode as a predictable **visual-fidelity export**. Consider a separate editable-slide mode only as a later project, with explicit UX wording about its limitations.

### 2.4 Architecture to preserve

The current design routes conversion through the existing gateway and isolated worker/rendering processes. Preserve the relevant protections and infrastructure:

- PDF parsing remains outside `app-host`.
- Continue using the existing IPC contracts and admission/response validation.
- Preserve source/destination separation and staged output handling.
- Preserve validation and transactional commit semantics in `PdfGateway`.
- Preserve worker deadlines, cancellation/termination behaviour and cleanup guarantees.
- Keep conversion local and offline. No cloud conversion or AI service is part of this plan.

Do not bypass the gateway or move PDF parsing into the UI process to simplify implementation.

## 3. Product goals and non-goals

### Goals

- Produce genuinely editable DOCX documents from ordinary digital PDFs.
- Support scanned PDFs through OCR.
- Support mixed PDFs using per-page native/OCR decisions.
- Preserve meaningful reading order, paragraphs and basic formatting.
- Reconstruct common columns, tables and images progressively.
- Preserve page size, orientation and useful page-level structure.
- Detect and report unusable conversions instead of returning false success.
- Keep resource use bounded and behaviour deterministic on Android devices.
- Make conversion quality measurable through a stable regression corpus.

### Non-goals for the first implementation milestone

- Pixel-perfect reproduction of every PDF.
- Full support for every feature of Microsoft Word.
- Perfect reconstruction of arbitrary artistic, poster-like or magazine layouts.
- Cloud processing, remote OCR or generative-AI-based reconstruction.
- Replacing the existing isolation and output transaction architecture.
- Building a fully editable PowerPoint converter in the same milestone.

## 4. Target conversion architecture

Introduce a structured intermediate representation (IR) between PDF analysis and Office-format generation.

```text
                  SOURCE PDF
                      |
                      v
              PAGE ANALYSIS
       dimensions / rotation / text coverage
       images / fonts / drawing resources
                      |
           +----------+----------+
           |                     |
           v                     v
    NATIVE EXTRACTION          OCR
    text + geometry       text + geometry
           |                     |
           +----------+----------+
                      |
                      v
          DOCUMENT INTERMEDIATE MODEL
       pages / sections / columns / paragraphs
       text runs / tables / images / page geometry
                      |
          +-----------+------------+
          |           |            |
          v           v            v
        DOCX        XLSX          PPTX
     reconstruction table mapping visual or
                    (later)       editable mode
                      |
                      v
            OUTPUT VALIDATION
      package integrity / content / relationships
                      |
                      v
          EXISTING TRANSACTIONAL OUTPUT
```

The IR must be independent of PDFBox implementation details and independent of DOCX XML. This allows extraction strategies and output formats to evolve without coupling every subsystem to every other subsystem.

### 4.1 Suggested model concepts

The exact class design is an implementation decision, but the model should represent at least:

- Document: metadata, page collection and source characteristics.
- Page: dimensions, rotation, coordinate system, margins and content regions.
- Region: type, bounding box, reading-order position and confidence.
- Paragraph: alignment, indentation, spacing, direction and contained runs.
- Text run: text, font attributes, colour, source coordinates and provenance.
- Table: rows, cells, spans, borders and cell geometry.
- Image: image data/reference, crop, transform and placement.
- List: list type, nesting level and numbering information.
- Section: page size, orientation, margins and section-level settings.
- Extraction provenance: native text, OCR text, or inferred structure.
- Confidence/diagnostics: uncertainty and fallback decisions.

Use a documented coordinate convention. PDF coordinates, Android bitmap coordinates and Word units must not be mixed implicitly. Convert at well-defined boundaries and add unit tests for the conversions.

### 4.2 Extraction strategy

Classify pages independently rather than assigning one processing mode to the entire PDF.

- **Digital page:** use native PDF text and positional/font information.
- **Scanned page:** use OCR and OCR bounding boxes.
- **Mixed page:** retain reliable native text and OCR image-only regions, with overlap/deduplication checks.
- **Uncertain page:** record diagnostics and select a conservative fallback rather than silently dropping content.

Do not use a single global text-count threshold as the only scan detector. A page may contain a small amount of valid text over a large scanned image, or a sparse but intentional diagram. Combine text coverage, image coverage, extraction quality and page-level diagnostics.

## 5. Phased implementation roadmap

### Phase 0 — Correctness and truthful success reporting

**Priority:** P0  
**Objective:** Stop producing apparently successful but unusable output.

Tasks:

1. Add page-level extraction diagnostics: text length, meaningful character count, image coverage and selected extraction mode.
2. Detect empty and near-empty extraction results.
3. Add a conversion-level validation rule that rejects output with no recoverable meaningful content, unless a clearly defined image-preservation mode is intentionally selected.
4. Integrate the existing OCR capability into the Word path for pages that need it. Reuse existing infrastructure where possible; do not create a second OCR stack without a technical justification.
5. Preserve source page dimensions and orientation instead of hardcoding US Letter.
6. Preserve paragraph grouping where it can be inferred; do not treat every visual line as an independent semantic paragraph by default.
7. Preserve the worker's actionable error details through the host wrapper and into the UI.
8. Reopen/inspect the generated DOCX before declaring success.
9. Add tests for empty, image-only, scanned and mixed-content PDFs.

**Exit criteria:**

- A scanned PDF does not silently produce an empty DOCX reported as success.
- A digital PDF with extractable text still converts.
- A page with no recoverable content produces a specific, actionable failure or warning.
- Page dimensions and orientation are derived from the source PDF.
- DOCX package validation runs before the output transaction is committed.
- Error details survive the worker → contract → host → UI path without leaking sensitive document content into logs.

### Phase 1 — Structured text and paragraph reconstruction

**Priority:** P1  
**Objective:** Convert text into editable Word structure rather than a stream of lines.

Tasks:

1. Extract positioned text elements, not only page strings.
2. Capture available font family/name, size, weight/style flags and colour.
3. Capture character/line bounding boxes and baseline information.
4. Group characters into words, lines and paragraphs using explicit geometric heuristics.
5. Infer paragraph alignment, indentation and spacing.
6. Detect likely headings using typography and relative position, not text content alone.
7. Generate DOCX paragraphs and runs with styles and direct formatting.
8. Preserve Unicode, including Romanian diacritics.
9. Define deterministic reading-order rules and test them.
10. Keep unsupported font substitutions explicit and graceful.

**Exit criteria:**

- Bold, italic and font-size differences are represented when source information is available.
- Paragraph grouping and basic spacing are recognisable.
- Text reading order is stable across repeated runs.
- The converter does not silently discard unsupported Unicode characters.
- Tests verify DOCX XML structure and extracted text, not merely file creation.

### Phase 2 — Geometric layout reconstruction

**Priority:** P1/P2  
**Objective:** Reconstruct common document layouts.

Tasks:

1. Detect page content regions and whitespace boundaries.
2. Detect one-column and multi-column layouts.
3. Determine reading order across columns.
4. Detect tables using text alignment, repeated row/column geometry and drawing boundaries.
5. Reconstruct ordinary tables as editable Word tables.
6. Extract and place images where feasible.
7. Detect recurring headers and footers.
8. Reconstruct margins, page breaks and section/page orientation.
9. Handle mixed page sizes within one document where supported by the DOCX section model.
10. Add diagnostics when the layout model is uncertain.

**Exit criteria:**

- A typical two-column document reads in the expected order.
- Common tables are represented as editable tables rather than flattened text.
- Images are retained with reasonable placement.
- Page orientation and size are correct for supported cases.
- Uncertain layout decisions are observable in diagnostics and do not crash conversion.

### Phase 3 — OCR and hybrid processing hardening

**Priority:** P1/P2  
**Objective:** Make scanned and mixed documents a supported conversion path.

Tasks:

1. Establish page-level native/OCR selection criteria.
2. Reuse OCR process isolation and resource controls.
3. Preserve OCR bounding boxes and confidence values in the IR.
4. Deduplicate overlapping native and OCR text.
5. Support mixed pages with both native text and raster regions.
6. Test Romanian diacritics and representative multilingual documents.
7. Add time, memory and image-resolution limits.
8. Ensure cancellation and worker termination also stop OCR subprocesses.
9. Surface OCR usage and low-confidence warnings in the conversion result.

**Exit criteria:**

- Scanned pages produce editable OCR text when recognition succeeds.
- Mixed pages do not systematically duplicate text.
- OCR respects existing isolation, timeout and cleanup guarantees.
- Low-confidence OCR is not presented as guaranteed accurate text.

### Phase 4 — Advanced Word fidelity

**Priority:** P2/P3  
**Objective:** Improve handling of complex documents after the core pipeline is reliable.

Potential tasks:

- Nested and numbered lists.
- Merged table cells and more complex borders.
- Footnotes and endnotes where detectable.
- Text boxes and floating images.
- Multiple header/footer variants.
- Mathematical notation and equations.
- Vertical text and unusual writing directions.
- Complex forms and field-like structures.
- Better handling of embedded and subset fonts.

These features should be separately scoped and prioritised using real user documents. Do not block the basic converter on rare layout cases.

### Phase 5 — Performance, observability and release quality

**Priority:** P1 throughout; final hardening milestone  
**Objective:** Ensure conversion is dependable on real Android hardware.

Tasks:

1. Process pages in bounded batches where practical.
2. Avoid retaining unnecessary full-resolution page bitmaps.
3. Establish memory budgets for PDF parsing, OCR and image extraction.
4. Add progress reporting by stage/page.
5. Ensure cancellation is prompt and cleans temporary data.
6. Add large-document and malformed-document tests.
7. Add deterministic conversion tests.
8. Validate DOCX ZIP structure, required parts and relationships.
9. Add semantic and visual regression checks.
10. Test on physical Android devices, including lower-memory devices.
11. Confirm temporary files and staging outputs are cleaned on every failure path.

## 6. PDF-to-Excel and PDF-to-PowerPoint follow-on plan

These should reuse the page-analysis and IR layers but should not be forced into the Word generator.

### Excel

Replace delimiter-based splitting as the primary table strategy with geometric table detection.

- Identify cell boundaries from text alignment and drawing lines.
- Infer rows and columns using repeated x/y positions.
- Preserve cell text and numeric values separately where possible.
- Detect merged cells and multi-line cells conservatively.
- Keep uncertain content in a readable fallback sheet rather than inventing cell boundaries.
- Add tests for financial statements, invoices, schedules and ordinary prose pages.

Do not claim reliable spreadsheet conversion merely because extracted text has been placed into cells.

### PowerPoint

Retain the existing page-image export as a **visual export** mode. It is a useful and honest option for preserving appearance.

If an editable-slide mode is pursued later:

- Extract text, images and vector shapes independently.
- Map PDF geometry to slide coordinates.
- Create editable text boxes and supported shapes.
- Preserve images as separate objects.
- Clearly communicate that unsupported effects and complex layouts may be approximated.

Do not silently label image-only slides as fully editable PowerPoint conversion.

## 7. UX requirements

The UI should communicate the conversion strategy and limitations without overwhelming the user.

Suggested flow:

1. User chooses the output format.
2. App analyses the PDF.
3. App identifies digital, scanned or mixed pages.
4. App explains the conversion approach.
5. App displays staged progress.
6. App validates the output.
7. App saves the file and reports the result.

Suggested status language:

| Condition | Suggested message |
|---|---|
| Digital pages | Extracting text and document layout |
| Scanned pages | Recognising text using OCR |
| Mixed pages | Processing digital and scanned content |
| Complex layout | Reconstructing columns and tables |
| Low-confidence OCR | Some recognised text may need review |
| No recoverable text | No usable text could be recovered from this PDF |
| Validation failure | The generated Word document failed validation |
| Success | Word document created and validated |

The completion screen should distinguish between successful file creation and quality limitations. Avoid promising perfect preservation.

## 8. Regression corpus and test strategy

Create a version-controlled, privacy-safe test corpus. Use synthetic or redistributable documents; do not commit private user documents.

| Fixture | Primary assertions |
|---|---|
| Simple one-column digital PDF | Text completeness and paragraph grouping |
| Two-column academic paper | Reading order and column detection |
| Heading-rich report | Heading and run formatting |
| Financial statement | Table rows, columns and numeric alignment |
| Image-heavy PDF | Image extraction and placement |
| Fully scanned PDF | OCR path and non-empty output |
| Mixed digital/scanned PDF | Hybrid selection and deduplication |
| Romanian-language document | Diacritics and Unicode |
| Landscape PDF | Orientation |
| A3/A4/A5 documents | Page dimensions |
| Mixed-size pages | Page/section handling |
| Large multi-page PDF | Memory, duration and cancellation |
| Malformed or adversarial PDF | Error handling, isolation and cleanup |

For every fixture, test multiple layers:

1. **Extraction:** expected text and page-level diagnostics.
2. **IR:** expected paragraphs, runs, regions and tables.
3. **DOCX structure:** required XML parts, relationships and expected editable objects.
4. **Semantic result:** text coverage, ordering and duplication.
5. **Visual result:** render the DOCX in a controlled test environment and compare against expected tolerances.
6. **Android integration:** worker lifecycle, cancellation, output transaction and physical-device behaviour.

A file existing or opening is only a minimum smoke test, not a conversion-quality test.

## 9. Recommended first milestone

Implement **Phase 0 and the foundation of Phase 1** as the first development milestone.

Suggested order:

1. Add tests that reproduce the current empty-output/scanned-PDF failure.
2. Add page analysis and extraction diagnostics.
3. Add OCR fallback for pages that require it.
4. Add empty-output rejection and meaningful error propagation.
5. Preserve source page size and orientation.
6. Introduce the first version of the IR for positioned text and paragraphs.
7. Generate DOCX paragraphs and formatted runs from the IR.
8. Add regression fixtures and verify the resulting DOCX structure.

Do not begin with sophisticated table reconstruction or floating-image support. First ensure that the correct content is extracted, in the correct order, with truthful success/failure reporting.

## 10. Agent execution instructions

This document is a roadmap, not authorisation to implement every phase at once.

When an agent picks up this work:

1. Re-read the current implementation on the target branch. Do not assume the source still matches this report.
2. Inspect the current OCR implementation and determine how it can be reused safely.
3. Inspect the current IPC contract, response validator and output transaction before changing worker response fields or output handling.
4. Identify existing tests and add focused regression tests before refactoring.
5. Propose a small implementation plan for the active phase, including files to change and risks.
6. Implement one phase or bounded sub-phase at a time.
7. Keep changes isolated from unrelated security, UI and release work.
8. Run the relevant unit tests, instrumentation tests and build tasks; record exact commands and results.
9. Do not claim physical-device validation unless it was actually performed.
10. Update this report with completed work, changed architecture, remaining limitations and test evidence.

### Required agent deliverables for each implementation task

- Summary of the observed defect or limitation.
- Root-cause analysis tied to current source files.
- Files changed and rationale.
- Tests added or modified.
- Exact test/build commands and results.
- Known limitations and follow-up work.
- Confirmation that isolation, timeout, cancellation, cleanup and transactional output behaviour remain intact.

### Guardrails

- No cloud services or network processing.
- No AI dependency in the runtime conversion path.
- No PDF parsing in `app-host`.
- No bypass of `PdfGateway` or its validation/transaction flow.
- No silent success for empty or invalid output.
- No logging of extracted document text or sensitive document contents.
- No broad dependency addition without a measured technical need.
- No unrelated refactors bundled into conversion work.

## 11. Definition of done

The first production-quality Word milestone is complete only when:

- Ordinary digital PDFs produce editable DOCX output with correct text order.
- Basic paragraphs and available text formatting are reconstructed.
- Scanned PDFs use OCR and do not silently produce empty success.
- Mixed PDFs are handled through page-level processing.
- Source page dimensions and orientation are preserved for supported cases.
- Common two-column layouts have tested reading-order behaviour.
- Common tables are reconstructed in the planned follow-on milestone before claiming table fidelity.
- Romanian diacritics are preserved.
- DOCX structure is validated before commit.
- Failures retain actionable error information.
- Automated regression tests pass.
- Android integration and physical-device checks are recorded.
- Existing isolation and transactional output guarantees remain intact.

---

## 12. Source files reviewed

The initial assessment was based primarily on these source files:

- `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/OfficeExportEngineWorker.kt`
- `app-host/src/main/java/com/pdfchemy/app/logic/OfficeExportEngine.kt`
- `app-host/src/main/java/com/pdfchemy/app/ui/MainViewModel.kt`
- `app-host/src/main/java/com/pdfchemy/app/logic/PdfGateway.kt`
- `pdf-jail/src/main/java/com/pdfchemy/app/jail/engines/PdfTextExtractorWorker.kt`

**Assessment limitation:** this is a source-level engineering plan. No fresh build, test suite, benchmark, DOCX visual comparison or physical-device conversion run was performed as part of preparing it. Agents must verify current behaviour before implementation.
