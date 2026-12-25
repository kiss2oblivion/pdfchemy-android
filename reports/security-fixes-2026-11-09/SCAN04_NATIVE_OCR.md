# SCAN-04: native OCR dependency remediation

## 2026-12-16 IJG libjpeg 10 follow-up

The source recipe now pins the official IJG `jpegsrc.v10.tar.gz` release archive
(25-Jan-2026) with SHA-256
`8b9eaa13242690ebd03e1728ab1edf97a81a78ed6e83624d493655f31ac95ab5`.
The vendored 9f baseline matched the official 9f archive after LF/CRLF
normalization; its only additional file was the Android `jconfig.h`. Version 10
changes `JPEG_LIB_VERSION` from 90 to 100, extends public structs for LSE and
introduces independent `JPEG_DATA_PRECISION`, alongside DCT/IDCT changes. The
Android configuration retains 8-bit data precision and the reviewed `jconfig.h`;
Leptonica is recompiled against the matching version 10 headers.

The preparation gate verifies the archive hash, limits its size and rejects
links, non-file/non-directory members, absolute paths and traversal. Prepared
JPEG file hashes are included in the build receipt. The native artifact policy
requires the version 10 string in all four `libjpeg.so` binaries. The existing
four-component Git OSV gate remains unchanged.

Independent advisory coverage is explicit: the OSV ConanCenter query for
`libjpeg` version `10` returned zero findings and no next page. The NVD keyword
review identified CVE-2020-14152 as affecting versions before 9d,
CVE-2020-14153 as affecting 8 through 9c, and CVE-2026-112403 as a Pillow
draft-scaling defect rather than PDFchemy's native decoder path. These queries
do not establish that libjpeg is vulnerability-free and are not substitutes for
the exact Git-revision checks used for the other four components.

The first JPEG 10 AAR candidate, SHA-256
`a141c24a8d9fac522b5705513af3c6021da2dcd4938fb6275e96c8146b66cb23`,
was not accepted as final. Its API 24 x86 focused selection ran 15 methods in
22.019 seconds: 13 passed and two failed. Both
`nativePngAndJpegDecodersRetainImageDimensions` and
`truncatedJpegIsRejectedAndTheDecoderRemainsUsable` failed with
`Native decoder must produce a Pix` on valid JPEG input. Generated x86 Ninja
rules showed that Leptonica `jpegio.c` used the old 9f `libjpeg/src` headers
while linking the version 10 library. The recipe now changes Leptonica's
`JPEG_PATH` as well as libjpeg's source path and has a focused policy regression;
the existing JPEG device tests provide runtime coverage of the corrected build.

### Corrected JPEG 10 artifact and validation

The accepted local replacement is 12,652,685 bytes with SHA-256
`43aa9d076ab01519fea8550d7e5352b0e8bc9aee35a7bd35b99cc238ef7a1a1c`.
The pinned JDK 21 / NDK 28.2.13676358 / CMake 3.22.1 recipe ran
`:tesseract4android:assembleStandardRelease --no-daemon
--no-configuration-cache --max-workers=1` and finished in 31m 2s with 36
executed tasks. A generated-rule audit verified `libjpeg/src-10` for Leptonica
`jpegio.c` on all four ABIs and no remaining old-header include. Candidate
minimum checks passed before replacement. The policy suite passed 33 tests in
17.029 seconds on the candidate and, after promotion, 33 tests in 15.191
seconds. Inventory regeneration from the corrected build receipt and the live
native gate also passed; exact-revision OSV results remained clear of
non-withdrawn findings for Tesseract, Leptonica, libpng and cpu_features. No
CVE was suppressed or allowlisted.

The debug and AndroidTest APK build succeeded in 1m 25s: 134 actionable tasks,
six executed and 128 up-to-date. All 16 native libraries in the debug APK match
the new inventory; its SHA-256 is
`9fc5c975f0bf3ea665f574c8686f066c73e2b4bf5045e9b94de3450cc1d655c5`.
Focused device results for the corrected artifact are:

- API 24 x86: 15/15 passed in 22.396 seconds, with an empty crash buffer. Both
  previously failing JPEG methods passed.
- API 30 x86_64: the first run executed 15 methods with two failures in 96.991
  seconds: a 10-second service-binding timeout and a subsequent
  `DeadObjectException` after the intentional worker-kill failure-path test.
  The retry passed 15/15 in 44.517 seconds. Production code was unchanged.
- API 34 x86_64: 15/15 passed in 151.753 seconds, with an empty crash buffer.
- API 36 x86_64: three initial attempts ended before test discovery with
  `Process crashed`, instrumentation code 0 and no test summary. Crash buffers
  were empty and no native tombstone was found. The four-core/4 GB retry's ANR
  trace shows the app main thread in ART DEX extraction during
  `handleBindApplication`; Android then killed PID 2866 for failure to complete
  startup. No PDFchemy or native OCR frame occurs in that stack. A fourth run
  AOT-compiled the app and test packages with `cmd package compile -m speed -f`
  before instrumentation; both compilations succeeded and the focused suite
  passed 15/15 in 147.201 seconds with strict terminal validation and an empty
  crash buffer. The three failed attempts remain failures, not passes and not
  evidence of a JPEG runtime regression.

No physical-device validation of this corrected artifact has run: ADB listed
only the emulator. Physical ARM32 therefore remains outstanding, and the
available phone's lack of 32-bit application support still prevents that check
when it is connected. The full 600-test instrumentation matrix was not rerun
for this artifact and remains incomplete.

The host-side `:pdf-ipc:testDebugUnitTest :pdf-jail:testDebugUnitTest
:app-host:testDebugUnitTest` command completed successfully in 36 seconds with
105 actionable tasks: two executed and 103 up-to-date. All three unit-test tasks
were up-to-date; their existing results were reused rather than newly executed.

Dependency inventory, release lint and unsigned release assembly completed
successfully in 6m 58s with 170 actionable tasks: 17 executed and 153 up-to-date.
The inventory resolved 194 production dependencies. Lint reported three warnings
and no errors. `scripts/check_release_gate.py --artifact` passed, including
corpus, manifest, artifact-hygiene and Gson runtime contracts. All 16 packaged
native libraries match the corrected inventory, and `zipalign -c -P 16 4`
passed. The unsigned verification APK is 41,896,187 bytes with SHA-256
`c36197f53b24463aa5d5848293abf8320263f8aa99d983fb97ffdf76d60ae43e`; it is not
a signed release or an authorization to publish.

Raw source diffs, prepared-tree verification and advisory responses are retained
outside the repository under `../validation/libjpeg10/` and
`../native-ocr-libjpeg10/upstream/` relative to the repository root.

## 2026-12-15 follow-up

The legacy NDK CPU-feature compatibility follow-up identified below is now
implemented with google/cpu_features `ndk_compat` at reviewed revision
`4814778e45acc394b37ca0837441ad32a2305bb1`. Its CMake project version is 0.11.0,
but this exact main revision is untagged. The current source pin, receipt-backed
inventory and validation status are maintained under `native/`. The remainder of
this receipt is historical: its older component versions, hashes, query counts
and pending-migration wording describe the original SCAN-04 batch.

The migrated AAR has SHA-256
`3729b830e83ec2f1e2b242f3c4a15ea73305c89d3cdce8323540aaa2e15ff614`. The
four-ABI build, 27 policy regressions and four-component live advisory gate
passed. The focused 14-method native/OCR selection ultimately passed on API 24
x86, API 30 x86_64, API 34 x86_64, API 36 x86_64 and physical Android 15/API 35
ARM64, with no fatal log entries in the successful runs. The ARM32 `ndk_compat`
archive exports the expected compatibility functions and is linked with
`--no-undefined`; physical ARM32 execution remains outstanding because the
available phone supports only ARM64.

Status: implemented and locally verified; commit, push and same-source CI are
delivery gates. Physical ARM32, signed artifact and full-matrix/integration gates
remain separate. This receipt does not authorize a release.

### Current migration validation detail

- API 30 first executed 14 methods with two failures: a 10-second direct service
  binding timeout and a subsequent `DeadObjectException`. A clean-restart retry
  passed all 14 in 25.504 seconds and passed strict terminal-result validation.
- API 34 first executed 14 methods with four failures (30-second and 10-second
  service-binding timeouts, `WorkerDiedException` and `DeadObjectException`). The
  second attempt had the direct-binding timeout and subsequent dead-object failure;
  the third passed all 14 in 156.629 seconds with strict validation and an empty
  fatal-log capture. Application and test code were unchanged across these runs.
  The failed attempts remain evidence of emulator/service-start instability and
  are not passes or proof of a native Leptonica regression.
- The full 600-test API 34 Gradle run lost its emulator during
  `StartupWindowRegressionTest`; it reported `Expected 600 tests, received 0` and
  failed after 4m 26s. The full API 36 direct-runner attempt ended in a process
  crash/startup ANR without a valid summary, and its retry stalled. The physical
  ARM64 full UI attempt could not resume activities in disposable background user
  14 and was stopped; that user was removed. The full 600-test matrix is therefore
  not complete, and none of these attempts is counted as a pass.
- Release assembly, dependency inventory, lint and the artifact release gate
  passed. Host tasks reused 958 cached results with zero recorded failures,
  errors or skips; they were not newly executed against this AAR. Debug and
  release APKs contain all 16 reviewed native libraries with matching hashes and
  passed `zipalign -c -P 16 4`.

Raw current-migration logs are retained outside the repository under
`../validation/native-cpu-features/` relative to the repository root.

## Change

The custom Tesseract4Android 4.9.0 AAR is rebuilt from pinned Git inputs with
Tesseract 5.5.4, Leptonica 1.87.0 and libpng 1.6.59, preserving the tracked
in-memory model initialization patch. The original artifact contained Tesseract
5.5.1, Leptonica 1.85.0 and libpng 1.6.48. IJG libjpeg remains 9f. Independent
review and a version 10 compatibility migration remain explicitly tracked.

The native wrapper now targets the app's existing API 24 minimum. The first
replacement candidate retained the wrapper's API 21 floor: 13 of 14 API 24
native checks passed, but direct JNI JPEG decoding returned no Pix. The wrapper
targets below API 23 disable Leptonica's `fmemopen` backend; its memory JPEG
reader then falls back to `tmpfile`. The API 24 rebuild enables the upstream
memory backend without changing the application's supported API range. The
native API floor is an enforced artifact-policy input.

The source recipe, exact revisions, toolchain, licenses and native inventory
live under `native/` and `tools/prepare_native_ocr.py`. The artifact gate checks
four ABIs, the Java byte-buffer overloads and JNI export, all 16 native library
hashes, architecture and 64-bit ELF load alignment. Its build receipt must match
the tracked recipe, patch and source/toolchain pins. CI adds artifact-policy
regressions and live Git-revision advisory checks alongside Maven scanning.

## Advisory disposition and limits

- [Tesseract 5.5.4](https://github.com/tesseract-ocr/tesseract/releases/tag/5.5.4)
  reports fixes for 17 security advisories. Updating the source includes those
  upstream changes. This batch does not reproduce all advisories or claim every
  vulnerable parser path was reachable from document images. Production models
  are separately pinned assets, supplied through the byte-buffer JNI contract.
- [libpng GHSA-qvg3-h654-xq3j](https://github.com/pnggroup/libpng/security/advisories/GHSA-qvg3-h654-xq3j)
  is fixed in 1.6.59. The advisory's early `png_read_end` sequence is not how
  Leptonica's reviewed PNG reader operates: old and replacement `pngio.c` use
  `png_read_png`, which upstream excludes from this advisory's affected sequence.
  The library update also incorporates intervening upstream fixes. No specific
  app exploit is asserted from a version match.
- Live OSV queries on 2026-11-10 returned zero non-withdrawn findings for the
  exact replacement Tesseract, Leptonica and libpng Git revisions. This is not
  complete native coverage: IJG libjpeg and Android system codecs are outside
  those three queries. Pagination, malformed responses and non-withdrawn
  findings fail the gate rather than silently passing.
- The NDK `android/cpufeatures` shim is explicitly marked as legacy support in
  its source headers. The rebuild records its exact NDK source hashes and BSD
  notice; migration to `google/cpu_features` remains a compatibility follow-up.
  The external wrapper also emits Gradle 10 removal warnings for Groovy space
  assignment. That syntax migration is tracked before changing the pinned
  Gradle 9.4.1 toolchain.
- The original artifact's 64-bit ELF loads already met Android's 16 KB
  requirement. The first checker attempt incorrectly rejected normal 32-bit
  4 KB loads. That checker error was corrected and regression-tested before
  accepting a replacement. It is not reported as an artifact alignment fix.

## Verification record

- Four-ABI standard AAR build succeeded using NDK 28.2.13676358, CMake 3.22.1,
  AGP 9.2.1, Gradle 9.4.1 and JDK 21. The x86_64 first build took 5m 36s; the
  resumed four-ABI task completed successfully. The recipe's Ninja job pools
  bound compile/link parallelism. Upstream Leptonica ignored-return warnings
  remain in native build output and are not claimed as fixed vulnerabilities.
- All prepared changed-source hashes match the build receipt and current
  recipe/patch pins. The rebuilt artifact passes minimum ABI/JNI/version policy.
- Twenty-four artifact-policy regressions passed against the first replacement AAR.
  Mock advisory responses used by those tests are not live scan evidence.
- The corrected baseline gate rejects the original artifact's old libpng and
  Tesseract versions. Source/build logs are `scan04-*.log` and runtime evidence
  is under `.scan04-evidence/`.
- The final API 24 native rebuild passed in 16m 5s. All 26 artifact-policy
  regressions pass against it, including API-floor, memory-backend and portable
  LF/CRLF provenance regressions. The native inventory and live advisory gate
  pass. Final AAR SHA-256:
  `ef7a618021f07d98bbebdc99884ffd7c0458e4b89b277f34227c26ab2b00909e`.
- The final application verification passed in 3m 13s: debug and instrumentation
  APKs, release lint (zero errors, 622 warnings), security audit and architecture
  checks. Unit tasks are green with 577 host, 115 IPC and 136 worker results
  (zero failures/errors/skips); host/IPC tasks reused unchanged results, worker
  tests executed during the first application check and were cached in the final
  check. These are not 828 newly executed tests against the final native build.
- All 14 OCR methods pass on both API 24 x86 and API 36 x86_64 (28 executions).
  The four new methods cover runtime version, invalid in-memory model, direct
  native PNG/JPEG decoding and recovery after truncated PNG. The ten existing
  methods cover isolated-worker OCR, searchability, geometry, cancellation,
  progress, failure handling and repeated worker survival. The formerly failing
  JPEG assertion is unchanged. Both runs have strict terminal-result validation.
- All 16 OCR shared libraries in the final debug APK match the reviewed native
  inventory. `zipalign -c -P 16 4` passes. The local API 36 emulator reports 4 KB
  pages; this is ELF/ZIP alignment evidence, not a 16 KB runtime test.
- Final app APK SHA-256:
  `e5441671bce203b8a326b07a3613801b9c193c5b02e1966a63c3ff49676c81ce`.
  Test APK SHA-256:
  `cbdff09f5a24cd07a1c7d42026ddb4388f15509af57414700d01470f9c55b26c`.
  Raw final logs are `scan04-api24-full-verification.log`,
  `scan04-policy-unit-api24.log`, `scan04-live-native-api24.log` and
  `scan04-native-api24-emulator-5580.log` / `5582.log`. The failed first candidate
  remains separately recorded in `scan04-native-emulator-5582.log`.

## Workspace recovery

C: ran out of space during the initial artifact replacement, truncating that
copy in the isolated worktree. No application build used the partial copy. The
verified original was restored from D: (SHA-256
`d8e6197e73ee8cb7f98079d1ae85e6b6dbff826f2011af84e2b493549bcf62fa`).
The installer now stages and hashes a temporary sibling before replacing the
artifact and requires disk headroom. Original E: checkouts remain untouched.
Verified generated Gradle transform entries were relocated to D: individually,
with junctions retaining their existing paths, recovering 3 GB headroom. Locked
entries were skipped, and generated cache data was retained on D:. The complete
cache-root move was refused by Windows and did not change that root path.

## Preceding speech batch CI closure

The speech fixture repair `8a4e787d749e42838b8022c8184ec8374b4ddb7d` passes all
nine jobs in [CI 42787794110](https://github.com/kiss2oblivion/pdfchemy-android/actions/runs/42787794110),
including 532 native methods on each API 24/30/34/36 (2,128 total). This closes
the earlier CI Looper fixture failure. The two incomplete local API 34 broader
selections remain recorded as host emulator crashes, not passes.
