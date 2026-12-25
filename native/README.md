# Custom Android OCR artifact

`ocr-sources.json` pins the upstream inputs for the standard (non-OpenMP) custom
Tesseract4Android AAR. `ocr-inventory.json` records the resulting AAR, Java and
16 native library hashes, ELF architecture/load alignment and build provenance.
The wrapper retains the repository's `init(byte[], language, mode)` JNI patch.
Its native minimum SDK matches the application's API 24 floor. This enables
Leptonica's POSIX memory-stream backend for JPEG and avoids its temporary-file
fallback when decoding encoded image bytes through JNI.

The current security rebuild retains Tesseract 5.5.4 and libpng 1.6.59 and
advances Leptonica from 1.87.0 to `c493a776e6bc6cfb1d8d15152a0b74f3d15b33fd`,
which contains the CVE-2026-137063 fix. Upstream describes this revision as
`1.87.0-168-gc493a77`; its `configure.ac` declares 1.88.0, but its version notes
mark 1.88.0 "Not yet released" and no upstream tag contains the revision. The
complete 168-commit interval was reviewed. IJG libjpeg 10 (25-Jan-2026) comes
from the official `jpegsrc.v10.tar.gz` release archive, pinned by SHA-256. The 9f
baseline matched the official archive after line-ending normalization. Version
10's API/ABI, bit-depth and DCT/IDCT changes were reviewed; the Android build keeps
8-bit data precision and recompiles Leptonica against the matching headers.
CPU-feature detection uses the `ndk_compat` interface from google/cpu_features at
`4814778e45acc394b37ca0837441ad32a2305bb1`. This is an untagged main revision;
0.11.0 is its CMake project version, not a containing release. The 14-commit
interval since v0.11.0 was reviewed, including ARMv8 kernel detection, bounded
CPU-mask shifts and string/buffer safety fixes. The complete pinned source tree
and its hashes are recorded in the external build receipt.

## Build

Use JDK 21, the repository Gradle 9.4.1 wrapper, NDK 28.2.13676358 and CMake
3.22.1, targeting API 24. The recipe fetches exact Git revisions and the
SHA-256-pinned IJG release archive, refuses modified existing source trees,
applies the tracked patch and records the preparation inputs. Select a
fresh workspace on a drive with sufficient build/temp space. No signing keys are
needed. Example PowerShell, from the repository root:

```powershell
$nativeWorkspace = 'D:\AndroidEmulator\pdfchemy-fix01\native-ocr-rebuild'
$env:JAVA_HOME = '<JDK 21 directory>'
$env:TEMP = '<existing directory on the build drive>'
$env:TMP = $env:TEMP
python -B tools/prepare_native_ocr.py --workspace $nativeWorkspace --sdk E:/Android_SDK
$env:JITPACK = 'true'
.\gradlew.bat -p "$nativeWorkspace/tesseract4android" :tesseract4android:assembleStandardRelease --no-daemon --no-configuration-cache --max-workers=1
python -B tools/check_native_ocr.py minimums --artifact "$nativeWorkspace/tesseract4android/tesseract4android/build/outputs/aar/tesseract4android-standard-release.aar"
```

The recipe limits Ninja compile/link parallelism and builds the pinned
google/cpu_features `ndk_compat` target with tests, executables and install rules
disabled. Codec source settings retain upstream defaults; the API floor enables
the memory-stream support selected by Leptonica's environment header; the
replacement CMake source/include paths select the pinned component trees.
The wrapper uses static libc++; no extra libc++ shared object is shipped.

Review build output before replacing the AAR. Copy to a temporary sibling,
verify its SHA-256, then rename it into place. Update the Gradle pin only after
that verification, and record the new inventory with `record --build-receipt
<workspace>/prepared-ocr.json`. Never regenerate an inventory to silence an
unexplained artifact difference. Timestamped ZIPs may differ between rebuilds;
this recipe records provenance and hashes and does not promise bit-identical ZIPs.

## Checks and coverage

```powershell
python -B -m unittest tools.test_check_native_ocr
python -B tools/check_native_ocr.py check
```

The live gate queries OSV for the exact Tesseract, Leptonica, libpng and
cpu_features Git commits and fails on non-withdrawn findings, pagination or
malformed responses.
`--offline` checks artifact integrity only. CI runs both the regression tests
and live gate. A zero-result response is advisory database evidence, not a claim
that a component has no vulnerabilities. The IJG archive hash and native version
string are enforced locally; its independent NVD keyword and OSV ConanCenter
reviews are recorded in SCAN-04, but are not Git-revision OSV queries. Android
system codecs remain outside this gate. Maven inventory remains a separate gate.

The first JPEG 10 candidate, SHA-256
`a141c24a8d9fac522b5705513af3c6021da2dcd4938fb6275e96c8146b66cb23`,
was rejected after its API 24 x86 focused run executed 15 methods in 22.019
seconds: 13 passed, but both native JPEG methods failed because valid JPEG input
returned no `Pix`. Its generated x86 rules compiled Leptonica `jpegio.c` with the
old `libjpeg/src` 9f headers while linking version 10. The recipe now selects
`src-10` for both the JPEG implementation and Leptonica's public-header include;
a policy regression covers that wiring. The existing valid/truncated JPEG device
tests remain mandatory runtime regression coverage for the corrected rebuild.

The corrected JPEG 10 AAR is 12,652,685 bytes with SHA-256
`43aa9d076ab01519fea8550d7e5352b0e8bc9aee35a7bd35b99cc238ef7a1a1c`.
It was built with JDK 21, NDK 28.2.13676358 and CMake 3.22.1 using
`:tesseract4android:assembleStandardRelease --no-daemon
--no-configuration-cache --max-workers=1`; the build completed in 31m 2s with
36 executed tasks. Generated compile-rule verification confirmed that all four
ABIs compile Leptonica `jpegio.c` with `libjpeg/src-10` and none uses the old
header directory. Candidate minimum checks, 33 artifact-policy tests in 17.029
seconds and the receipt-backed inventory regeneration passed. After promotion,
the 33 policy tests passed again in 15.191 seconds and the live native gate
verified API 24, all four ABIs, all 16 library hashes, the memory backend,
custom JNI and 64-bit 16 KB ELF loads. Its exact-revision OSV queries returned
zero non-withdrawn findings for Tesseract, Leptonica, libpng and cpu_features.

Application debug and AndroidTest APKs built successfully in 1m 25s (134
actionable tasks: six executed, 128 up-to-date). All 16 debug-APK libraries
match the regenerated inventory; that APK has SHA-256
`9fc5c975f0bf3ea665f574c8686f066c73e2b4bf5045e9b94de3450cc1d655c5`.
The corrected focused 15-test selection passed on API 24 x86 in 22.396 seconds,
API 30 x86_64 on its retry in 44.517 seconds, and API 34 x86_64 in 151.753
seconds. API 30's first run had a 10-second service-binding timeout followed by
`DeadObjectException` after the intentional worker-kill failure-path test; no
production code changed before the retry. The first three API 36 x86_64
attempts ended before test discovery with `Process crashed` and no native
tombstone. Captured ANR evidence shows Android Runtime decompressing DEX files
during application startup before the system killed PDFchemy for a startup ANR.
A fourth run AOT-compiled both installed packages with `cmd package compile -m
speed -f` before instrumentation and passed all 15 tests in 147.201 seconds with
strict result validation and an empty crash buffer. The failed attempts remain
recorded and are not counted as passes. No physical-device run of this corrected
artifact has occurred: the phone was not visible to ADB. Physical ARM32 remains
outstanding because the available phone advertises only ARM64.

The broader host-test command completed successfully in 36 seconds: 105
actionable tasks, two executed and 103 up-to-date. The `pdf-ipc`, `pdf-jail` and
`app-host` debug unit-test tasks were all up-to-date, so this run reused their
existing results and did not execute those tests again.

Dependency inventory, release lint and unsigned release assembly passed in 6m
58s: 170 actionable tasks, 17 executed and 153 up-to-date. Dependency inventory
resolved 194 production dependencies; lint reported three warnings and no
errors. The release artifact gate passed its corpus, manifest, hygiene and Gson
contracts. All 16 native libraries in the unsigned release APK match the
inventory, and `zipalign -c -P 16 4` passed. That APK is 41,896,187 bytes with
SHA-256 `c36197f53b24463aa5d5848293abf8320263f8aa99d983fb97ffdf76d60ae43e`.
It is an unsigned verification artifact, not a signed release.

The earlier 2026-12-15 cpu_features migration rebuild has SHA-256
`3729b830e83ec2f1e2b242f3c4a15ea73305c89d3cdce8323540aaa2e15ff614`. Its four-ABI
build and 27 artifact-policy regressions passed. The focused 14-method native/OCR
selection ultimately passed on API 24 x86, API 30 x86_64, API 34 x86_64,
API 36 x86_64 and a physical Android 15/API 35 ARM64 device. The successful runs
had no fatal log entries. API 30 initially recorded two service-binding/worker
failures before a clean-restart retry passed all 14 in 25.504 seconds. API 34
recorded four failures on its first attempt and two on its second before the
third passed all 14 in 156.629 seconds. The application and test code were
unchanged between these attempts; failed logs remain under
`../validation/native-cpu-features/` relative to the repository root and are not
counted as passes.

The full 600-test instrumentation matrix did not complete. The API 34 emulator
disconnected during the first startup test; API 36 ended in a process
crash/startup ANR and its retry stalled; the physical ARM64 UI attempt was invalid
because a background user could not resume activities. Release assembly,
inventory, lint and the artifact release gate passed, while host test tasks reused
958 cached results rather than executing them again. The ARM32 link explicitly
includes `ndk_compat` and uses `--no-undefined`; physical ARM32 runtime validation
remains outstanding because the available ARM64 phone does not support 32-bit apps.

Android's 16 KB ELF alignment requirement applies to the 64-bit ABIs. The
original artifact already met that requirement; 4 KB loads on 32-bit ABIs are
accepted. APK ZIP alignment must also be checked independently with `zipalign
-c -P 16 4 <apk>`.

`NativeOcrArtifactCompatibilityTest` exercises native version reporting, invalid
in-memory model initialization and direct JNI PNG/JPEG decoding. It bypasses
the public `ReadFile.readMem` method, which delegates to Android BitmapFactory.
The existing isolated-worker OCR tests verify searchable output and worker
survival. These are compatibility checks, not reproductions of every upstream
advisory. Physical ARM32 execution of the compatibility path remains a release gate.

## Attribution

The wrapper and Tesseract are Apache-2.0; Leptonica uses its BSD-style license;
libpng uses the PNG Reference Library license; IJG libjpeg has its own terms.
google/cpu_features is Apache-2.0, with its `ndk_compat` files additionally under
the Android Open Source Project BSD-style terms recorded in its upstream license.
The original texts are retained under `native/licenses`. The JPEG software is
based in part on the work of the Independent JPEG Group. Modifications comprise
the repository's in-memory JNI patch and the source/toolchain wiring described
above; these are not an upstream release.


### Bundled Android OCR languages

The Romanian, French, German and Spanish model files are byte-identical to the
[official tessdata_fast 4.1.0 release](https://github.com/tesseract-ocr/tessdata_fast/tree/4.1.0).
The build pins their SHA-256 digests. The models and upstream Apache 2.0 license
are packaged under `pdf-jail/src/main/assets/tessdata`.
