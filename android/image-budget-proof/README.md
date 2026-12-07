# Image Budget Proof (`A03` Pre-Decode Feasibility Slice)

Narrow, host-independent plain-JVM proof plus a minimal Android SDK `BitmapFactory` adapter for the pre-decode image dimension and decoded-pixel budget portion of `A03` (Experiment 3). It runs without external dependencies, custom binary image header parsers, or a second Android project.

## What this proves

- **Exact positive dimensions**: only strictly positive `width > 0` and `height > 0` are admitted. Zero or negative bounds (such as Android `BitmapFactory.Options` `-1` failure sentinels) fail closed.
- **Per-axis and total decoded-pixel limits**: inclusive `maxWidth`, `maxHeight`, and `maxPixels` caps are enforced before full decode.
- **Overflow-safe pixel math**: pixel counts use 64-bit `Math.multiplyExact((long) width, (long) height)`. Dimensions that overflow 32-bit `int` (such as `50_000 x 50_000 = 2_500_000_000`) are evaluated accurately in 64-bit arithmetic, and 64-bit `long` overflows fail closed (`PIXEL_COUNT_OVERFLOW`).
- **Fail-closed unknown/failed metadata**: `null`/empty inputs, unknown metadata, non-positive bounds, corrupt/truncated image bytes, and exceptions thrown during probing all reject without invoking full decode. Diagnostics exclude file paths, URIs, entry names, image bytes, and raw exception text.
- **No full decode on budget rejection**: `GuardedImageDecoder` invokes `ImageFullDecoder` only after `ImageBudgetEvaluator` returns `Status.ADMITTED`. Host-independent tests verify zero full-decode calls on every rejection case.
- **Same-bytes binding (anti-TOCTOU)**: `EncodedImageBytes` takes an immutable defensive copy of the encoded bytes and exposes only read-only streams/buffers or defensive copies, ensuring preflight bounds inspection and full decode operate on the exact same bytes even if the caller mutates its original array.
- **Standard Android header/bounds-only API compatibility**: `BitmapFactoryImageAdapter` uses `android.graphics.BitmapFactory.Options` with `inJustDecodeBounds = true` for preflight and `BitmapFactory.decodeByteArray` (with `inScaled = false` and post-decode dimension verification) for admitted decodes, compiling cleanly against the locally installed Android SDK `android.jar`.

## Files

Core plain-JVM slice (`src/`, zero `android.*` imports):

- `src/org/leafreader/spike/imagebudget/ImageBudgetLimits.java` — inclusive toy/test dimension and pixel caps.
- `src/org/leafreader/spike/imagebudget/ImageDimensions.java` — validated positive dimensions and overflow-safe `checkedPixelCount(...)`.
- `src/org/leafreader/spike/imagebudget/ImageMetadataProbeResult.java` — fail-closed header probe outcome (`KNOWN`, `UNKNOWN`, `FAILED`).
- `src/org/leafreader/spike/imagebudget/ImageBudgetDecision.java` — immutable admission/rejection decision with safe diagnostics.
- `src/org/leafreader/spike/imagebudget/ImageBudgetEvaluator.java` — pure pre-decode dimension and pixel-budget evaluator.
- `src/org/leafreader/spike/imagebudget/EncodedImageBytes.java` — immutable defensive byte snapshot binding preflight to full decode.
- `src/org/leafreader/spike/imagebudget/ImageBoundsProber.java` — narrow bounds-only prober interface.
- `src/org/leafreader/spike/imagebudget/ImageFullDecoder.java` — narrow full-decode interface.
- `src/org/leafreader/spike/imagebudget/GuardedImageDecodeResult.java` — immutable guarded decode outcome.
- `src/org/leafreader/spike/imagebudget/GuardedImageDecoder.java` — preflight-then-decode coordinator.

Narrow Android SDK adapter (`src-android/`):

- `src-android/org/leafreader/spike/imagebudget/android/BitmapFactoryImageAdapter.java` — standard `BitmapFactory` (`inJustDecodeBounds = true`) adapter.

Host-independent JVM tests (`test/`):

- `test/org/leafreader/spike/imagebudget/ImageBudgetProofTest.java` — plain-JVM test suite using benign tiny synthetic in-memory PNG/GIF fixtures (`javax.imageio.ImageIO`) and toy limits.

## Compile and run (Windows PowerShell, installed spike JDK & Android SDK)

Run from `android/image-budget-proof`:

```powershell
$jdk = Join-Path $env:LOCALAPPDATA 'LeafAndroidSpike\jdk-21.0.13.1+2\bin'
$androidJar = Join-Path $env:LOCALAPPDATA 'LeafAndroidSpike\sdk\platforms\android-36\android.jar'
$outCore = Join-Path $env:TEMP ("leaf-image-budget-core-" + [Guid]::NewGuid().ToString("N"))
$outAndroid = Join-Path $env:TEMP ("leaf-image-budget-android-" + [Guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Path $outCore, $outAndroid | Out-Null

# 1. Compile host-independent core + tests (no android.jar on classpath)
$coreAndTests = Get-ChildItem -Recurse -Filter *.java src, test | ForEach-Object { $_.FullName }
& (Join-Path $jdk 'javac.exe') --release 17 -Xlint:all -Werror -d $outCore $coreAndTests
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 2. Run host-independent JVM tests
& (Join-Path $jdk 'java.exe') -cp $outCore org.leafreader.spike.imagebudget.ImageBudgetProofTest
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 3. Compile narrow Android BitmapFactory adapter against installed Android SDK
$androidSources = Get-ChildItem -Recurse -Filter *.java src-android | ForEach-Object { $_.FullName }
& (Join-Path $jdk 'javac.exe') --release 17 -Xlint:all -Werror -cp "$outCore;$androidJar" -d $outAndroid $androidSources
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
```

## Explicit scope gaps and remaining work

This proof is intentionally narrow and does **not** establish production readiness or freeze numeric caps:

1. **Pixel cap is not a memory cap, and no production caps are chosen**: capping decoded pixel count (`width * height`) does not bound total memory or heap usage. Actual memory depends on bytes per pixel (`ARGB_8888` 4 B/px, `RGBA_F16` 8 B/px, `RGB_565` 2 B/px, `ALPHA_8` 1 B/px), row alignment/padding, codec scratch/intermediate buffers, color-space conversion, GPU/hardware-bitmap backing, and concurrent images held in memory. All limits here are toy test values; production caps must be derived and frozen later from `A03`/`A05` profiling on target low-memory hardware.
2. **Decoded byte and heap costs**: on Android 8+, `Bitmap` pixel storage lives primarily in native heap (or hardware/Ashmem buffers), while WebView/Skia maintains separate renderer/GPU raster caches. Measuring native PSS, Java heap, and WebView memory across single-image and multi-image chapters remains unrun runtime work.
3. **Remaining engine decoder paths**: in a WebView (`epub.js`) or Readium host, chapter `<img>` elements, CSS background images, and canvas draws may be decoded directly by Chromium/Skia or the reading engine rather than `BitmapFactory`. Native preflight must be wired at the resource-delivery and cover-extraction boundary and checked against the selected engine's actual decode behavior.
4. **Supported, animated, vector, and other formats**:
   - **Animated formats** (GIF, animated WebP, APNG) can allocate multiple frames or frame-history buffers whose total pixel and memory cost far exceeds a single frame's `width * height`.
   - **Vector formats** (SVG) have no fixed raster pixel dimensions until rasterized at a target viewport/scale and introduce separate XML/entity/script/rendering-complexity risks.
   - **Other/optional raster formats** (AVIF, HEIF, BMP, ICO, TIFF, JPEG XL) vary in codec support across Android 12–16 and between `BitmapFactory`, `ImageDecoder`, and Chromium.
5. **Orientation, density, and downsampling**:
   - **EXIF orientation**: `BitmapFactory` reports raw coded dimensions and does not auto-rotate, whereas `ImageDecoder` (API 28+) and WebView apply EXIF orientation (which can swap displayed width and height).
   - **Density scaling**: `BitmapFactoryImageAdapter` sets `inScaled = false` for this proof; if density scaling is enabled later, output dimensions can exceed header dimensions.
   - **Downsampling**: `BitmapFactory.Options.inSampleSize` or `ImageDecoder.setTargetSize` reduces decoded dimensions relative to source header dimensions. Any future downsampling policy must decide separately what raw header dimensions are safe to feed into the codec versus what decoded target dimensions are allowed.
6. **Actual Android runtime work**: compiling `BitmapFactoryImageAdapter` against `android.jar` proves SDK API compatibility only—not runtime behavior. Remaining `A03`/`A05` work includes bounding encoded image byte reads before snapshotting (integrating with `archive-budget-proof`), evaluating `ImageDecoder` (`OnHeaderDecodedListener`) alongside `BitmapFactory`, cancellation handling, and real Android 12+ emulator/physical-device profiling (including 20-cycle open/close retention).
