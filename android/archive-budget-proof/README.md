# Archive Budget Proof (`A03` JVM Feasibility Slice)

Narrow, host-independent plain-JVM proof for the streaming archive-budget portion of `A03` (Experiment 3). It demonstrates that standard `java.util.zip.ZipInputStream` layered over a bounded counting `InputStream` plus a post-scan source drain can enforce inclusive caps on a non-seekable, unknown-length stream without buffering the archive, extracting to disk, or adding external dependencies.

## What this proves

- **Whole-stream compressed/source byte cap (`maxArchiveBytes`)**: every byte pulled from the underlying `InputStream`—including `ZipInputStream` read-ahead, local headers, entry payloads, central directory, end records, and trailing bytes—is counted and capped (with a 1-byte probe at the exact cap to distinguish clean EOF from overrun).
- **Entry count cap (`maxEntries`)**: stops before reading entry data once local entries exceed the inclusive cap.
- **Per-entry and cumulative expanded byte caps (`maxEntryExpandedBytes`, `maxTotalExpandedBytes`)**: fast-rejects declared sizes above the cap, and always counts and caps actual expanded bytes as they are read (so missing or falsified declared sizes cannot bypass the cap).
- **Non-seekable short reads**: works when the underlying stream reports `available() == 0`, `markSupported() == false`, and returns small arbitrary chunks per `read()`.
- **No false success**: partial reads (mid-entry or during post-scan drain), already-closed streams, failing `close()`, and cancellation never return `Status.OK`.
- **Stream cleanup and stateless retry**: the supplied `InputStream` is always closed before `scan(...)` returns, and the same `ArchiveBudgetScanner` instance can be reused on fresh valid input after any failure or cancellation.

## Files

- `src/org/leafreader/spike/archivebudget/ArchiveBudgetLimits.java` — inclusive toy/test caps.
- `src/org/leafreader/spike/archivebudget/ArchiveBudgetScanner.java` — single-pass scanner using `ZipInputStream`, `BoundedCountingInputStream`, leading 4-byte ZIP signature check, and post-scan raw drain.
- `src/org/leafreader/spike/archivebudget/ArchiveScanResult.java` — immutable result with status, reason, counters, and entry sizes. Results exclude source paths, archive member names, and raw exception text.
- `src/org/leafreader/spike/archivebudget/CancellationSignal.java` — cooperative cancellation hook.
- `test/org/leafreader/spike/archivebudget/ArchiveBudgetScannerTest.java` — plain-JVM test suite using ordinary toy fixtures and deliberately small limits.

## Compile and run (Windows PowerShell, installed spike JDK)

Compile into a temporary output directory outside the repository and run the plain-JVM test suite:

```powershell
$jdk = Join-Path $env:LOCALAPPDATA 'LeafAndroidSpike\jdk-21.0.13.1+2\bin'
$out = Join-Path $env:TEMP ("leaf-archive-budget-proof-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $out | Out-Null

$sources = Get-ChildItem -Recurse -Filter *.java src, test | ForEach-Object { $_.FullName }
& (Join-Path $jdk 'javac.exe') --release 21 -Xlint:all -Werror -d $out $sources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

& (Join-Path $jdk 'java.exe') -cp $out org.leafreader.spike.archivebudget.ArchiveBudgetScannerTest
```

## Explicit scope gaps and limitations

This proof is intentionally narrow and does **not** establish production readiness:

1. **Structural validation**: `ZipInputStream` reads local file headers sequentially. After the first entry, truncation within the first 29 bytes of a subsequent local header can look like a normal end of entries. The scanner can also return `Status.OK` with a missing or truncated central directory or end record. It does not cross-check the central directory against local headers or detect duplicate entries through that directory. Trailing bytes count toward `maxArchiveBytes`.
2. **Parser parity**: `java.util.zip.ZipInputStream` semantics are not guaranteed to match `epub.js`/JSZip, Readium, or Android `ZipFile` on edge-case or ambiguous ZIP structures.
3. **Unknown formats and non-ZIP checks**: Encrypted entries, exotic compression methods, ZIP64 edge cases, EPUB OCF/OPF/XML/DRM validation, and decoded-image dimension/pixel budgets are out of scope here.
4. **Reopened-resource TOCTOU**: This scanner bounds a single `InputStream` pass. If a later Android flow scans a `content://` URI and then reopens the URI for reading, the underlying file can change between opens unless guarded by content fingerprinting or single-pass session streaming.
5. **No Android, device, or production-cap claims**: All limits in the test suite are deliberately small toy limits. Production numeric budgets, native/WebView memory profiling, 20-cycle open/close retention, and Android 12+ physical-device qualification remain separate `A03`/`A05` work.
