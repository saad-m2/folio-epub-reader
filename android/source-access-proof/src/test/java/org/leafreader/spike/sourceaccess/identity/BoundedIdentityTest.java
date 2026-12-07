package org.leafreader.spike.sourceaccess.identity;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Executable, dependency-free plain-JVM tests for the A02 bounded EPUB identity slice.
 *
 * <p>Uses only ordinary in-memory toy bytes (no real user EPUBs, no disk files, no network, no
 * Android runtime). Exits non-zero on any failure.
 */
public final class BoundedIdentityTest {

    // Standard SHA-256("abc") test vector.
    private static final String SHA256_ABC =
            "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";

    private static final String SOURCE_A = "content://org.leafreader.test.provider/document/book-a";
    private static final String SOURCE_B = "content://org.leafreader.test.provider/document/book-b";
    private static final String SOURCE_C = "content://org.leafreader.test.provider/document/book-c";

    private static int passed;
    private static int failed;

    private BoundedIdentityTest() {
    }

    public static void main(String[] args) {
        run("known SHA-256 vector on toy bytes", BoundedIdentityTest::knownSha256Vector);
        run("non-seekable unknown-length short-chunk stream succeeds",
                BoundedIdentityTest::nonSeekableShortChunkStreamSucceeds);
        run("reported available size is never trusted or queried",
                BoundedIdentityTest::reportedAvailableSizeNeverTrusted);
        run("exact inclusive byte cap succeeds via one-byte probe",
                BoundedIdentityTest::exactInclusiveCapSucceeds);
        run("one byte over inclusive cap fails closed without draining stream",
                BoundedIdentityTest::oneByteOverCapFailsClosedWithoutDraining);
        run("long max-value cap and probe increment are overflow-safe",
                BoundedIdentityTest::longMaxValueProbeIsOverflowSafe);
        run("infinite stream stops at cap plus one with fixed scratch buffer",
                BoundedIdentityTest::infiniteStreamStopsAtCapPlusOne);
        run("empty stream fails closed as EMPTY_STREAM and closes",
                BoundedIdentityTest::emptyStreamFailsClosed);
        run("single-byte stream at cap 1 succeeds",
                BoundedIdentityTest::singleByteAtCapOneSucceeds);
        run("cancellation before first read stops immediately and closes",
                BoundedIdentityTest::cancellationBeforeReadClosesStream);
        run("cancellation mid-stream stops reading and closes",
                BoundedIdentityTest::cancellationMidStreamClosesStream);
        run("cancellation before one-byte probe stops and closes",
                BoundedIdentityTest::cancellationBeforeProbeClosesStream);
        run("cancellation after EOF before finalization fails closed",
                BoundedIdentityTest::cancellationAfterEofFailsClosed);
        run("read IOException returns fixed safe error without leaking message",
                BoundedIdentityTest::readExceptionReturnsSafeFixedError);
        run("close IOException on otherwise clean read fails closed safely",
                BoundedIdentityTest::closeExceptionOnSuccessFailsClosed);
        run("close IOException does not mask limit-exceeded, cancellation, or read error",
                BoundedIdentityTest::closeExceptionPreservesPrimaryFailure);
        run("repeated zero-byte reads fail closed without hanging",
                BoundedIdentityTest::repeatedZeroReadsFailClosed);
        run("invalid stream read count above request fails closed",
                BoundedIdentityTest::invalidReadCountFailsClosed);
        run("fingerprinter is stateless and reusable after every failure mode",
                BoundedIdentityTest::fingerprinterReusableAfterFailures);
        run("identical bytes at same source report no identity conflict",
                BoundedIdentityTest::identicalBytesAtSameSource);
        run("identical bytes at distinct sources detected as content duplicate",
                BoundedIdentityTest::identicalBytesAtDistinctSources);
        run("changed bytes at same source require explicit replacement and report saved progress",
                BoundedIdentityTest::changedBytesAtSameSource);
        run("changed bytes at same source with matching packageIdHint remain SOURCE_CONTENT_CHANGED",
                BoundedIdentityTest::changedBytesAtSameSourceWithSamePackageIdHint);
        run("different content sharing exact packageIdHint is replacement candidate not duplicate",
                BoundedIdentityTest::differentContentSharingPackageIdHint);
        run("multiple existing books sharing exact packageIdHint are all reported",
                BoundedIdentityTest::multipleBooksSharingPackageIdHint);
        run("absent or non-exact packageIdHint never matches",
                BoundedIdentityTest::absentOrNonExactPackageIdHintNeverMatches);
        run("distinct new book when source, bytes, and packageIdHint differ",
                BoundedIdentityTest::distinctNewBook);
        run("same-source changed bytes takes precedence over distinct-source duplicate",
                BoundedIdentityTest::sameSourceChangePrecedence);
        run("pre-open revalidation reports no conflict on match and flags changed bytes",
                BoundedIdentityTest::preOpenRevalidation);
        run("independently reopened stream can differ and requires binding or revalidation",
                BoundedIdentityTest::independentlyReopenedStreamRequiresRevalidation);
        run("toString and diagnostics of all value and result types omit sensitive data",
                BoundedIdentityTest::diagnosticsOmitSensitiveData);
        run("invalid arguments and malformed fingerprints are rejected",
                BoundedIdentityTest::invalidArgumentsRejected);

        System.out.println();
        System.out.println(passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void knownSha256Vector() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 16);
        ToyPipeStream stream = new ToyPipeStream(
                "abc".getBytes(StandardCharsets.UTF_8), 2, 0);

        FingerprintResult result = fingerprinter.fingerprint(stream);

        assertTrue(result.isOk(), "expected OK");
        assertEquals(FingerprintResult.Status.OK, result.status(), "status");
        assertEquals(3L, result.bytesRead(), "bytesRead");
        assertNotNull(result.fingerprint(), "fingerprint");
        assertEquals(SHA256_ABC, result.fingerprint().sha256Hex(), "sha256Hex");
        assertEquals(3L, result.fingerprint().byteLength(), "byteLength");
        assertTrue(stream.closed, "stream must be closed");
    }

    private static void nonSeekableShortChunkStreamSucceeds() {
        byte[] toyBytes = asciiBytes("leaf-toy-epub-payload-nonseekable-chunked-stream-0123456789");
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(256, 32);

        ToyPipeStream singleByteChunks = new ToyPipeStream(toyBytes, 1, 0);
        ToyPipeStream oddChunks = new ToyPipeStream(toyBytes, 7, 0);

        FingerprintResult r1 = fingerprinter.fingerprint(singleByteChunks);
        FingerprintResult r2 = fingerprinter.fingerprint(oddChunks);

        assertTrue(r1.isOk() && r2.isOk(), "both chunked streams must succeed");
        assertEquals(r1.fingerprint(), r2.fingerprint(), "fingerprints must match across chunk sizes");
        assertEquals((long) toyBytes.length, r1.bytesRead(), "bytesRead");
        assertTrue(singleByteChunks.closed && oddChunks.closed, "both streams closed");
        assertEquals(0, singleByteChunks.availableCalls, "available() must not be called");
        assertEquals(0, oddChunks.availableCalls, "available() must not be called");
    }

    private static void reportedAvailableSizeNeverTrusted() {
        byte[] smallBytes = asciiBytes("small-toy-book");
        byte[] oversizedBytes = asciiBytes("this-stream-lies-about-being-tiny-but-exceeds-cap");
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(20, 8);

        // Stream lies and claims Integer.MAX_VALUE available, but actual bytes fit within cap.
        ToyPipeStream inflatedClaim = new ToyPipeStream(smallBytes, 5, Integer.MAX_VALUE);
        FingerprintResult okResult = fingerprinter.fingerprint(inflatedClaim);
        assertTrue(okResult.isOk(), "inflated available() claim must not reject valid stream");
        assertEquals(0, inflatedClaim.availableCalls, "available() must not be called");
        assertTrue(inflatedClaim.closed, "stream closed");

        // Stream lies and claims 1 byte available, but actual bytes exceed cap.
        ToyPipeStream deflatedClaim = new ToyPipeStream(oversizedBytes, 5, 1);
        FingerprintResult rejected = fingerprinter.fingerprint(deflatedClaim);
        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED, rejected.status(), "must reject overrun");
        assertNull(rejected.fingerprint(), "no fingerprint on overrun");
        assertEquals(21L, rejected.bytesRead(), "must stop at cap + 1");
        assertEquals(0, deflatedClaim.availableCalls, "available() must not be called");
        assertTrue(deflatedClaim.closed, "stream closed");
    }

    private static void exactInclusiveCapSucceeds() {
        byte[] exactBytes = asciiBytes("0123456789abcdef"); // 16 bytes
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(16, 4);
        ToyPipeStream stream = new ToyPipeStream(exactBytes, 3, 0);

        FingerprintResult result = fingerprinter.fingerprint(stream);

        assertTrue(result.isOk(), "exact cap must succeed");
        assertEquals(16L, result.bytesRead(), "bytesRead at exact cap");
        assertEquals(16L, result.fingerprint().byteLength(), "fingerprint byteLength");
        assertTrue(stream.closed, "stream closed");
    }

    private static void oneByteOverCapFailsClosedWithoutDraining() {
        byte[] bytes = asciiBytes("0123456789abcdefX_extra_tail_that_must_not_be_read");
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(16, 8);
        ToyPipeStream stream = new ToyPipeStream(bytes, 4, 0);

        FingerprintResult result = fingerprinter.fingerprint(stream);

        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(17L, result.bytesRead(), "bytesRead must be maxBytes + 1");
        assertEquals(17, stream.position, "must not drain beyond cap + 1");
        assertTrue(stream.closed, "stream closed");
    }

    private static void longMaxValueProbeIsOverflowSafe() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(Long.MAX_VALUE, 16);
        ToyPipeStream stream = new ToyPipeStream("abc".getBytes(StandardCharsets.UTF_8), 2, 0);
        FingerprintResult ok = fingerprinter.fingerprint(stream);
        assertTrue(ok.isOk(), "Long.MAX_VALUE cap must work on bounded streams");
        assertEquals(SHA256_ABC, ok.fingerprint().sha256Hex(), "digest");

        assertEquals(1L, BoundedSha256Fingerprinter.saturatingIncrement(0L), "0 + 1");
        assertEquals(Long.MAX_VALUE,
                BoundedSha256Fingerprinter.saturatingIncrement(Long.MAX_VALUE - 1L),
                "MAX_VALUE - 1 + 1");
        assertEquals(Long.MAX_VALUE,
                BoundedSha256Fingerprinter.saturatingIncrement(Long.MAX_VALUE),
                "MAX_VALUE saturates instead of overflowing");

        FingerprintResult saturated = FingerprintResult.limitExceeded(
                BoundedSha256Fingerprinter.saturatingIncrement(Long.MAX_VALUE));
        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED, saturated.status(), "status");
        assertNull(saturated.fingerprint(), "no fingerprint");
        assertEquals(Long.MAX_VALUE, saturated.bytesRead(), "saturated bytesRead");
    }

    private static void infiniteStreamStopsAtCapPlusOne() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(256, 64);
        InfiniteToyStream infinite = new InfiniteToyStream();

        FingerprintResult result = fingerprinter.fingerprint(infinite);

        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(257L, result.bytesRead(), "bytesRead must stop at cap + 1");
        assertEquals(257L, infinite.emittedBytes, "stream must not be drained");
        assertTrue(infinite.closed, "stream closed");
    }

    private static void emptyStreamFailsClosed() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 16);
        ToyPipeStream empty = new ToyPipeStream(new byte[0], 4, 0);

        FingerprintResult result = fingerprinter.fingerprint(empty);

        assertEquals(FingerprintResult.Status.EMPTY_STREAM, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(0L, result.bytesRead(), "bytesRead");
        assertTrue(empty.closed, "stream closed");
    }

    private static void singleByteAtCapOneSucceeds() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(1, 1);
        ToyPipeStream oneByte = new ToyPipeStream(new byte[] { 0x42 }, 1, 0);

        FingerprintResult result = fingerprinter.fingerprint(oneByte);

        assertTrue(result.isOk(), "single byte at cap 1 must succeed");
        assertEquals(1L, result.bytesRead(), "bytesRead");
        assertTrue(oneByte.closed, "stream closed");
    }

    private static void cancellationBeforeReadClosesStream() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 8);
        ToyPipeStream stream = new ToyPipeStream(asciiBytes("toy-bytes"), 4, 0);

        FingerprintResult result = fingerprinter.fingerprint(stream, () -> true);

        assertEquals(FingerprintResult.Status.CANCELLED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(0L, result.bytesRead(), "bytesRead");
        assertEquals(0, stream.readCalls, "no reads should occur when already cancelled");
        assertTrue(stream.closed, "stream must still be closed");
    }

    private static void cancellationMidStreamClosesStream() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 4);
        ToyPipeStream stream = new ToyPipeStream(asciiBytes("0123456789abcdefghij"), 4, 0);
        AtomicInteger checks = new AtomicInteger(0);

        // Check 0 (pre-loop): false, Check 1 (iter 1): false, Check 2 (iter 2): false, Check 3: true
        CancellationSignal signal = () -> checks.getAndIncrement() >= 3;
        FingerprintResult result = fingerprinter.fingerprint(stream, signal);

        assertEquals(FingerprintResult.Status.CANCELLED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(8L, result.bytesRead(), "should have read two 4-byte chunks before cancel");
        assertTrue(stream.closed, "stream must be closed");
    }

    private static void cancellationBeforeProbeClosesStream() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(8, 8);
        ToyPipeStream stream = new ToyPipeStream(asciiBytes("01234567X"), 8, 0);
        AtomicInteger checks = new AtomicInteger(0);

        // Pre-loop (0): false, iter 1 read 8 bytes (1): false, iter 2 before probe (2): true
        CancellationSignal signal = () -> checks.getAndIncrement() >= 2;
        FingerprintResult result = fingerprinter.fingerprint(stream, signal);

        assertEquals(FingerprintResult.Status.CANCELLED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(8L, result.bytesRead(), "bytesRead");
        assertEquals(8, stream.position, "probe byte should not be read after cancellation");
        assertTrue(stream.closed, "stream closed");
    }

    private static void cancellationAfterEofFailsClosed() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 16);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream stream = new InputStream() {
            private final byte[] data = asciiBytes("toy");
            private int pos;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                if (pos >= data.length) {
                    cancelled.set(true);
                    return -1;
                }
                int n = Math.min(len, data.length - pos);
                System.arraycopy(data, pos, b, off, n);
                pos += n;
                return n;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        FingerprintResult result = fingerprinter.fingerprint(stream, cancelled::get);

        assertEquals(FingerprintResult.Status.CANCELLED, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(3L, result.bytesRead(), "bytesRead");
        assertTrue(closed.get(), "stream must be closed");
    }

    private static void readExceptionReturnsSafeFixedError() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 8);
        String secretUri = "content://com.secret.provider/document/private-book.epub";
        FailingToyStream failing = new FailingToyStream(
                asciiBytes("partial"),
                "boom at " + secretUri + " C:\\Users\\owner\\secret.epub",
                null);

        FingerprintResult result = fingerprinter.fingerprint(failing);

        assertEquals(FingerprintResult.Status.READ_ERROR, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertEquals(7L, result.bytesRead(), "bytesRead before failure");
        assertTrue(failing.closed, "stream must be closed");
        assertTrue(!result.safeMessage().contains("secret"), "must not leak exception text");
        assertTrue(!result.safeMessage().contains("content://"), "must not leak URI");
        assertTrue(!result.safeMessage().contains("Users"), "must not leak path");
    }

    private static void closeExceptionOnSuccessFailsClosed() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(64, 8);
        FailingToyStream failingClose = new FailingToyStream(
                asciiBytes("clean-bytes"),
                null,
                "close boom content://private/uri");

        FingerprintResult result = fingerprinter.fingerprint(failingClose);

        assertEquals(FingerprintResult.Status.CLOSE_ERROR, result.status(), "close failure must prevent OK");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertTrue(failingClose.closed, "close was attempted");
        assertTrue(!result.safeMessage().contains("content://"), "must not leak close error text");
        assertTrue(!result.safeMessage().contains("boom"), "must not leak close error text");
    }

    private static void closeExceptionPreservesPrimaryFailure() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(4, 4);

        FailingToyStream overrunAndBadClose = new FailingToyStream(
                asciiBytes("0123456789"),
                null,
                "close boom content://private/uri");
        FingerprintResult overrun = fingerprinter.fingerprint(overrunAndBadClose);
        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED, overrun.status(),
                "primary LIMIT_EXCEEDED must not be masked by close error");
        assertNull(overrun.fingerprint(), "fingerprint must be null");
        assertTrue(overrunAndBadClose.closed, "close was attempted on overrun");

        FailingToyStream cancelledAndBadClose = new FailingToyStream(
                asciiBytes("0123"),
                null,
                "close boom content://private/uri");
        FingerprintResult cancelled = fingerprinter.fingerprint(cancelledAndBadClose, () -> true);
        assertEquals(FingerprintResult.Status.CANCELLED, cancelled.status(),
                "primary CANCELLED must not be masked by close error");
        assertNull(cancelled.fingerprint(), "fingerprint must be null");
        assertTrue(cancelledAndBadClose.closed, "close was attempted on cancel");

        FailingToyStream readFailAndBadClose = new FailingToyStream(
                asciiBytes("ab"),
                "read boom content://private/uri",
                "close boom content://private/uri");
        FingerprintResult readErr = fingerprinter.fingerprint(readFailAndBadClose);
        assertEquals(FingerprintResult.Status.READ_ERROR, readErr.status(),
                "primary READ_ERROR must not be masked by close error");
        assertNull(readErr.fingerprint(), "fingerprint must be null");
        assertTrue(readFailAndBadClose.closed, "close was attempted on read error");
    }

    private static void repeatedZeroReadsFailClosed() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(32, 8);
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream zeroStream = new InputStream() {
            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return 0;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        FingerprintResult result = fingerprinter.fingerprint(zeroStream);

        assertEquals(FingerprintResult.Status.READ_ERROR, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertTrue(closed.get(), "stream must be closed");
    }

    private static void invalidReadCountFailsClosed() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(32, 8);
        AtomicBoolean closed = new AtomicBoolean(false);
        InputStream brokenStream = new InputStream() {
            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return len + 5;
            }

            @Override
            public void close() {
                closed.set(true);
            }
        };

        FingerprintResult result = fingerprinter.fingerprint(brokenStream);

        assertEquals(FingerprintResult.Status.READ_ERROR, result.status(), "status");
        assertNull(result.fingerprint(), "fingerprint must be null");
        assertTrue(closed.get(), "stream must be closed");
    }

    private static void fingerprinterReusableAfterFailures() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(8, 4);

        assertEquals(FingerprintResult.Status.LIMIT_EXCEEDED,
                fingerprinter.fingerprint(new ToyPipeStream(asciiBytes("0123456789"), 4, 0)).status(),
                "limit exceeded");
        assertEquals(FingerprintResult.Status.CANCELLED,
                fingerprinter.fingerprint(new ToyPipeStream(asciiBytes("abc"), 4, 0), () -> true).status(),
                "cancelled");
        assertEquals(FingerprintResult.Status.EMPTY_STREAM,
                fingerprinter.fingerprint(new ToyPipeStream(new byte[0], 4, 0)).status(),
                "empty");
        assertEquals(FingerprintResult.Status.READ_ERROR,
                fingerprinter.fingerprint(new FailingToyStream(asciiBytes("a"), "io", null)).status(),
                "read error");
        assertEquals(FingerprintResult.Status.CLOSE_ERROR,
                fingerprinter.fingerprint(new FailingToyStream(asciiBytes("a"), null, "close")).status(),
                "close error");

        FingerprintResult ok = fingerprinter.fingerprint(
                new ToyPipeStream("abc".getBytes(StandardCharsets.UTF_8), 2, 0));
        assertTrue(ok.isOk(), "reused fingerprinter must succeed on fresh stream");
        assertEquals(SHA256_ABC, ok.fingerprint().sha256Hex(), "exact digest after reuse");
    }

    private static void identicalBytesAtSameSource() {
        ContentFingerprint fp = fingerprintToy("toy-book-v1");
        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, fp, "urn:uuid:pkg-1", true);
        CandidateIdentity candidate = new CandidateIdentity(
                SOURCE_A, fp, "urn:uuid:pkg-1");

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.IDENTICAL_SAME_SOURCE, decision.kind(), "kind");
        assertEquals(List.of("book-1"), decision.matchedBookIds(), "matchedBookIds");
        assertTrue(decision.isContentDuplicate(), "isContentDuplicate");
        assertTrue(!decision.hasIdentityConflict(), "no identity conflict");
        assertTrue(!decision.requiresExplicitReplacementApproval(), "no replacement needed");
        assertTrue(!decision.requiresReferenceChangeConfirmation(), "no reference change needed");
        assertTrue(!decision.allowsAddSeparately(), "identical source is not added separately");
        assertTrue(decision.existingHasSavedProgress(), "reports existing saved progress");
    }

    private static void identicalBytesAtDistinctSources() {
        ContentFingerprint fp = fingerprintToy("toy-book-v1");
        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, fp, "urn:uuid:pkg-1", true);
        CandidateIdentity candidate = new CandidateIdentity(
                SOURCE_B, fp, "urn:uuid:pkg-1");

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.DUPLICATE_CONTENT_AT_DISTINCT_SOURCE, decision.kind(), "kind");
        assertEquals(List.of("book-1"), decision.matchedBookIds(), "matchedBookIds");
        assertTrue(decision.isContentDuplicate(), "identical bytes at distinct source is duplicate");
        assertTrue(decision.hasIdentityConflict(), "distinct-source duplicate raises conflict");
        assertTrue(decision.requiresReferenceChangeConfirmation(),
                "must ask before changing existing source reference");
        assertTrue(!decision.requiresExplicitReplacementApproval(), "not content replacement");
        assertTrue(!decision.allowsAddSeparately(), "identical duplicate is not added separately");
        assertTrue(decision.existingHasSavedProgress(), "existingHasSavedProgress");
    }

    private static void changedBytesAtSameSource() {
        ContentFingerprint originalFp = fingerprintToy("toy-book-v1");
        ContentFingerprint changedFp = fingerprintToy("toy-book-v2-edited");
        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, originalFp, "urn:uuid:pkg-1", true);
        CandidateIdentity candidate = new CandidateIdentity(SOURCE_A, changedFp, null);

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.SOURCE_CONTENT_CHANGED, decision.kind(), "kind");
        assertEquals(List.of("book-1"), decision.matchedBookIds(), "matchedBookIds");
        assertTrue(!decision.isContentDuplicate(), "changed bytes are not a duplicate");
        assertTrue(decision.hasIdentityConflict(), "changed bytes raise identity conflict");
        assertTrue(decision.requiresExplicitReplacementApproval(),
                "changed source requires explicit replacement approval");
        assertTrue(!decision.allowsAddSeparately(), "same-source change does not add separately");
        assertTrue(decision.existingHasSavedProgress(), "existingHasSavedProgress");
    }

    private static void changedBytesAtSameSourceWithSamePackageIdHint() {
        ContentFingerprint originalFp = fingerprintToy("toy-book-v1");
        ContentFingerprint changedFp = fingerprintToy("toy-book-v2-revised-edition");
        String pkgHint = "urn:uuid:pkg-1";
        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, originalFp, pkgHint, true);
        CandidateIdentity candidate = new CandidateIdentity(SOURCE_A, changedFp, pkgHint);

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.SOURCE_CONTENT_CHANGED, decision.kind(), "kind");
        assertTrue(!decision.isContentDuplicate(), "not a duplicate");
        assertTrue(decision.hasIdentityConflict(), "raises conflict");
        assertTrue(decision.requiresExplicitReplacementApproval(), "requires replacement approval");
        assertTrue(decision.existingHasSavedProgress(), "reports existing saved progress");
    }

    private static void differentContentSharingPackageIdHint() {
        ContentFingerprint fp1 = fingerprintToy("toy-book-edition-1");
        ContentFingerprint fp2 = fingerprintToy("toy-book-edition-2");
        String pkgHint = "urn:uuid:shared-package-id";

        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, fp1, pkgHint, true);
        CandidateIdentity candidate = new CandidateIdentity(SOURCE_B, fp2, pkgHint);

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.PACKAGE_REPLACEMENT_CANDIDATE, decision.kind(), "kind");
        assertEquals(List.of("book-1"), decision.matchedBookIds(), "matchedBookIds");
        assertTrue(!decision.isContentDuplicate(),
                "same-package hint with different bytes must NOT be treated as a duplicate");
        assertTrue(decision.hasIdentityConflict(),
                "must raise conflict so it never silently replaces");
        assertTrue(decision.requiresExplicitReplacementApproval(),
                "must require explicit Replace / Add separately / Cancel decision");
        assertTrue(decision.allowsAddSeparately(), "must allow offering Add separately");
        assertTrue(decision.existingHasSavedProgress(), "existingHasSavedProgress");
    }

    private static void multipleBooksSharingPackageIdHint() {
        ContentFingerprint fp1 = fingerprintToy("toy-edition-1");
        ContentFingerprint fp2 = fingerprintToy("toy-edition-2");
        ContentFingerprint fp3 = fingerprintToy("toy-edition-3");
        String pkgHint = "urn:uuid:shared-pkg";

        List<LibraryIdentityRecord> existing = List.of(
                new LibraryIdentityRecord("book-1", SOURCE_A, fp1, pkgHint, false),
                new LibraryIdentityRecord("book-2", SOURCE_B, fp2, pkgHint, true));
        CandidateIdentity candidate = new CandidateIdentity(SOURCE_C, fp3, pkgHint);

        IdentityDecision decision = new IdentityEvaluator().evaluateCandidate(candidate, existing);

        assertEquals(IdentityDecision.Kind.PACKAGE_REPLACEMENT_CANDIDATE, decision.kind(), "kind");
        assertEquals(List.of("book-1", "book-2"), decision.matchedBookIds(), "all matches returned");
        assertTrue(!decision.isContentDuplicate(), "never a duplicate");
        assertTrue(decision.hasIdentityConflict(), "raises conflict");
        assertTrue(decision.existingHasSavedProgress(), "true when any match has saved progress");
        assertTrue(decision.allowsAddSeparately(), "allowsAddSeparately");
    }

    private static void absentOrNonExactPackageIdHintNeverMatches() {
        ContentFingerprint fp1 = fingerprintToy("toy-book-1");
        ContentFingerprint fp2 = fingerprintToy("toy-book-2");
        IdentityEvaluator evaluator = new IdentityEvaluator();

        LibraryIdentityRecord existingWithHint = new LibraryIdentityRecord(
                "book-1", SOURCE_A, fp1, "urn:uuid:book-1", true);
        LibraryIdentityRecord existingWithoutHint = new LibraryIdentityRecord(
                "book-2", SOURCE_A, fp1, null, true);

        // Candidate has hint, existing has null.
        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                evaluator.evaluateCandidate(
                        new CandidateIdentity(SOURCE_B, fp2, "urn:uuid:book-1"),
                        List.of(existingWithoutHint)).kind(),
                "absent existing packageIdHint must not match");

        // Candidate has null, existing has hint.
        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                evaluator.evaluateCandidate(
                        new CandidateIdentity(SOURCE_B, fp2, null),
                        List.of(existingWithHint)).kind(),
                "absent candidate packageIdHint must not match");

        // Case mismatch.
        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                evaluator.evaluateCandidate(
                        new CandidateIdentity(SOURCE_B, fp2, "urn:uuid:Book-1"),
                        List.of(existingWithHint)).kind(),
                "case mismatch must not match");

        // Whitespace mismatch (no trimming).
        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                evaluator.evaluateCandidate(
                        new CandidateIdentity(SOURCE_B, fp2, " urn:uuid:book-1 "),
                        List.of(existingWithHint)).kind(),
                "whitespace mismatch must not match");

        // Prefix mismatch.
        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK,
                evaluator.evaluateCandidate(
                        new CandidateIdentity(SOURCE_B, fp2, "urn:uuid:book-10"),
                        List.of(existingWithHint)).kind(),
                "prefix mismatch must not match");
    }

    private static void distinctNewBook() {
        ContentFingerprint fp1 = fingerprintToy("toy-book-alpha");
        ContentFingerprint fp2 = fingerprintToy("toy-book-beta");
        LibraryIdentityRecord existing = new LibraryIdentityRecord(
                "book-1", SOURCE_A, fp1, "urn:uuid:alpha", true);
        CandidateIdentity candidate = new CandidateIdentity(
                SOURCE_B, fp2, "urn:uuid:beta");

        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(existing));

        assertEquals(IdentityDecision.Kind.DISTINCT_NEW_BOOK, decision.kind(), "kind");
        assertEquals(List.of(), decision.matchedBookIds(), "no matched books");
        assertTrue(!decision.isContentDuplicate(), "not duplicate");
        assertTrue(!decision.hasIdentityConflict(), "no identity conflict");
        assertTrue(!decision.requiresExplicitReplacementApproval(), "no replacement approval");
        assertTrue(!decision.requiresReferenceChangeConfirmation(), "no reference change");
        assertTrue(decision.allowsAddSeparately(), "can offer add separately after validation");
        assertTrue(!decision.existingHasSavedProgress(), "no existing book matched");
    }

    private static void sameSourceChangePrecedence() {
        ContentFingerprint fp1 = fingerprintToy("toy-book-1");
        ContentFingerprint fp2 = fingerprintToy("toy-book-2");
        List<LibraryIdentityRecord> existing = new ArrayList<>();
        existing.add(new LibraryIdentityRecord("book-1", SOURCE_A, fp1, null, true));
        existing.add(new LibraryIdentityRecord("book-2", SOURCE_B, fp2, null, false));

        // SOURCE_A previously held fp1, now holds fp2 (which also matches book-2 at SOURCE_B).
        // Same-source change must win so book-1's changed source is never silently ignored.
        CandidateIdentity candidate = new CandidateIdentity(SOURCE_A, fp2, null);
        IdentityDecision decision = new IdentityEvaluator().evaluateCandidate(candidate, existing);

        assertEquals(IdentityDecision.Kind.SOURCE_CONTENT_CHANGED, decision.kind(), "kind");
        assertEquals(List.of("book-1"), decision.matchedBookIds(), "matchedBookIds");
        assertTrue(decision.hasIdentityConflict(), "raises conflict");
        assertEquals(2, existing.size(), "evaluator must never mutate input list");
    }

    private static void preOpenRevalidation() {
        ContentFingerprint originalFp = fingerprintToy("toy-book-original");
        ContentFingerprint changedFp = fingerprintToy("toy-book-modified");
        LibraryIdentityRecord stored = new LibraryIdentityRecord(
                "book-1", SOURCE_A, originalFp, "urn:uuid:pkg-1", true);
        IdentityEvaluator evaluator = new IdentityEvaluator();

        IdentityDecision unchanged = evaluator.evaluatePreOpenRevalidation(stored, originalFp);
        assertEquals(IdentityDecision.Kind.IDENTICAL_SAME_SOURCE, unchanged.kind(), "unchanged kind");
        assertTrue(!unchanged.hasIdentityConflict(), "no identity conflict on match");
        assertTrue(!unchanged.requiresExplicitReplacementApproval(), "no replacement needed");
        assertTrue(unchanged.existingHasSavedProgress(), "has saved progress");

        IdentityDecision changed = evaluator.evaluatePreOpenRevalidation(stored, changedFp);
        assertEquals(IdentityDecision.Kind.SOURCE_CONTENT_CHANGED, changed.kind(), "changed kind");
        assertTrue(changed.hasIdentityConflict(), "must flag conflict on changed bytes");
        assertTrue(changed.requiresExplicitReplacementApproval(), "must require replacement approval");
        assertTrue(changed.existingHasSavedProgress(), "has saved progress");
    }

    private static void independentlyReopenedStreamRequiresRevalidation() {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(256, 32);
        IdentityEvaluator evaluator = new IdentityEvaluator();

        // Pass 1: original open of SOURCE_A.
        FingerprintResult pass1 = fingerprinter.fingerprint(
                new ToyPipeStream(asciiBytes("toy-epub-open-1"), 4, 0));
        assertTrue(pass1.isOk(), "pass1 ok");
        LibraryIdentityRecord stored = new LibraryIdentityRecord(
                "book-1", SOURCE_A, pass1.fingerprint(), null, true);

        // Pass 2: an independent reopen of SOURCE_A after external modification yields different bytes.
        FingerprintResult pass2 = fingerprinter.fingerprint(
                new ToyPipeStream(asciiBytes("toy-epub-open-2-changed"), 4, 0));
        assertTrue(pass2.isOk(), "pass2 ok");

        assertTrue(!pass1.fingerprint().equals(pass2.fingerprint()),
                "independent reopen yielded different bytes and fingerprint");
        IdentityDecision revalidation = evaluator.evaluatePreOpenRevalidation(stored, pass2.fingerprint());
        assertEquals(IdentityDecision.Kind.SOURCE_CONTENT_CHANGED, revalidation.kind(),
                "revalidation must detect changed bytes on reopened stream");
        assertTrue(revalidation.hasIdentityConflict(), "must flag conflict");
        assertTrue(revalidation.requiresExplicitReplacementApproval(), "must require replacement approval");
        assertTrue(revalidation.existingHasSavedProgress(), "must report existing saved progress");
    }

    private static void diagnosticsOmitSensitiveData() {
        String sensitiveUri = "content://com.example.private/document/my-secret-book.epub";
        String sensitiveFilename = "my-secret-book";
        String sensitiveBookId = "book-secret-42";
        String sensitivePkg = "urn:uuid:secret-package-999";
        String sensitiveBytes = "secret-chapter-text-never-log";

        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(1024, 16);
        FingerprintResult okResult = fingerprinter.fingerprint(
                new ToyPipeStream(asciiBytes(sensitiveBytes), 5, 0));
        assertTrue(okResult.isOk(), "okResult");
        ContentFingerprint fp = okResult.fingerprint();
        String syntheticHash = fp.sha256Hex();

        FingerprintResult errorResult = fingerprinter.fingerprint(new FailingToyStream(
                asciiBytes(sensitiveBytes),
                "boom " + sensitiveUri + " " + sensitiveBookId + " " + sensitivePkg,
                null));
        FingerprintResult overrunResult = FingerprintResult.limitExceeded(1025L);
        FingerprintResult cancelledResult = FingerprintResult.cancelled(5L);
        FingerprintResult emptyResult = FingerprintResult.emptyStream();
        FingerprintResult closeErrorResult = FingerprintResult.closeError(5L);

        LibraryIdentityRecord record = new LibraryIdentityRecord(
                sensitiveBookId, sensitiveUri, fp, sensitivePkg, true);
        CandidateIdentity candidate = new CandidateIdentity(sensitiveUri, fp, sensitivePkg);
        IdentityDecision decision = new IdentityEvaluator()
                .evaluateCandidate(candidate, List.of(record));

        List<String> formattedOutputs = List.of(
                fp.toString(),
                okResult.toString(),
                okResult.safeMessage(),
                errorResult.toString(),
                errorResult.safeMessage(),
                overrunResult.toString(),
                overrunResult.safeMessage(),
                cancelledResult.toString(),
                cancelledResult.safeMessage(),
                emptyResult.toString(),
                emptyResult.safeMessage(),
                closeErrorResult.toString(),
                closeErrorResult.safeMessage(),
                record.toString(),
                candidate.toString(),
                decision.toString(),
                decision.safeSummary());

        List<String> forbidden = List.of(
                syntheticHash,
                syntheticHash.substring(0, 12),
                sensitiveBookId,
                sensitiveUri,
                sensitiveFilename,
                sensitivePkg,
                sensitiveBytes,
                "secret-chapter-text");

        for (String output : formattedOutputs) {
            for (String secret : forbidden) {
                assertTrue(!output.contains(secret),
                        "formatted output must omit sensitive token: " + output);
            }
        }
    }

    private static void invalidArgumentsRejected() {
        assertThrows(IllegalArgumentException.class, () -> new BoundedSha256Fingerprinter(0));
        assertThrows(IllegalArgumentException.class, () -> new BoundedSha256Fingerprinter(-5));
        assertThrows(IllegalArgumentException.class, () -> new BoundedSha256Fingerprinter(10, 0));
        assertThrows(IllegalArgumentException.class,
                () -> new BoundedSha256Fingerprinter(10, BoundedSha256Fingerprinter.MAX_BUFFER_SIZE + 1));

        BoundedSha256Fingerprinter fp = new BoundedSha256Fingerprinter(10);
        assertThrows(NullPointerException.class, () -> fp.fingerprint(null));
        assertThrows(NullPointerException.class,
                () -> fp.fingerprint(new ToyPipeStream(asciiBytes("a"), 1, 0), null));

        assertThrows(IllegalArgumentException.class, () -> new ContentFingerprint("short", 1));
        assertThrows(IllegalArgumentException.class,
                () -> new ContentFingerprint(SHA256_ABC.toUpperCase(), 3));
        assertThrows(IllegalArgumentException.class, () -> new ContentFingerprint(SHA256_ABC, 0));

        ContentFingerprint validFp = new ContentFingerprint(SHA256_ABC, 3);
        assertThrows(IllegalArgumentException.class,
                () -> new LibraryIdentityRecord(" ", SOURCE_A, validFp, null, false));
        assertThrows(IllegalArgumentException.class,
                () -> new LibraryIdentityRecord("book-1", "content://bad uri/doc", validFp, null, false));
        assertThrows(IllegalArgumentException.class,
                () -> new LibraryIdentityRecord("book-1", SOURCE_A, validFp, "", false));
        assertThrows(IllegalArgumentException.class,
                () -> new LibraryIdentityRecord("book-1", SOURCE_A, validFp, "   ", false));
        assertThrows(IllegalArgumentException.class,
                () -> new CandidateIdentity("", validFp, null));
        assertThrows(IllegalArgumentException.class,
                () -> new CandidateIdentity(SOURCE_A, validFp, ""));
        assertThrows(IllegalArgumentException.class,
                () -> new CandidateIdentity(SOURCE_A, validFp, " \t "));
        assertThrows(IllegalArgumentException.class,
                () -> new IdentityDecision(
                        IdentityDecision.Kind.IDENTICAL_SAME_SOURCE,
                        List.of(" "),
                        false,
                        "summary"));

        IdentityDecision decision = new IdentityEvaluator().evaluateCandidate(
                new CandidateIdentity(SOURCE_A, validFp, null),
                List.of(new LibraryIdentityRecord("book-1", SOURCE_A, validFp, null, false)));
        assertThrows(UnsupportedOperationException.class,
                () -> decision.matchedBookIds().add("book-999"));
    }

    private static ContentFingerprint fingerprintToy(String text) {
        BoundedSha256Fingerprinter fingerprinter = new BoundedSha256Fingerprinter(1024, 16);
        FingerprintResult result = fingerprinter.fingerprint(
                new ToyPipeStream(asciiBytes(text), 5, 0));
        assertTrue(result.isOk(), "toy fingerprint must succeed");
        return result.fingerprint();
    }

    private static byte[] asciiBytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (Throwable failure) {
            failed++;
            System.out.println("FAIL " + name + ": " + failure.getMessage());
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }

    private static void assertTrue(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }

    private static void assertNull(Object value, String message) {
        if (value != null) {
            throw new AssertionError(message + ": expected null but was <" + value + ">");
        }
    }

    private static void assertNotNull(Object value, String message) {
        if (value == null) {
            throw new AssertionError(message + ": expected non-null");
        }
    }

    private static void assertThrows(Class<? extends Throwable> expectedType, Runnable action) {
        try {
            action.run();
        } catch (Throwable thrown) {
            if (expectedType.isInstance(thrown)) {
                return;
            }
            throw new AssertionError("expected " + expectedType.getSimpleName()
                    + " but threw " + thrown.getClass().getSimpleName());
        }
        throw new AssertionError("expected " + expectedType.getSimpleName() + " to be thrown");
    }

    /** Non-seekable, short-reading stream that rejects mark/reset/skip and tracks available() calls. */
    private static final class ToyPipeStream extends InputStream {
        private final byte[] bytes;
        private final int maxChunk;
        private final int reportedAvailable;
        int position;
        int readCalls;
        int availableCalls;
        boolean closed;

        ToyPipeStream(byte[] bytes, int maxChunk, int reportedAvailable) {
            this.bytes = bytes;
            this.maxChunk = maxChunk;
            this.reportedAvailable = reportedAvailable;
        }

        @Override
        public int read() throws IOException {
            throw new UnsupportedOperationException("single-byte read() should not be used");
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("stream already closed");
            }
            readCalls++;
            if (position >= bytes.length) {
                return -1;
            }
            int toCopy = Math.min(Math.min(len, maxChunk), bytes.length - position);
            System.arraycopy(bytes, position, b, off, toCopy);
            position += toCopy;
            return toCopy;
        }

        @Override
        public int available() {
            availableCalls++;
            return reportedAvailable;
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public synchronized void mark(int readlimit) {
            throw new UnsupportedOperationException("non-seekable stream");
        }

        @Override
        public synchronized void reset() {
            throw new UnsupportedOperationException("non-seekable stream");
        }

        @Override
        public long skip(long n) {
            throw new UnsupportedOperationException("non-seekable stream");
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Unbounded stream of deterministic toy bytes to verify fixed-cap early stop. */
    private static final class InfiniteToyStream extends InputStream {
        long emittedBytes;
        boolean closed;

        @Override
        public int read() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (closed) {
                throw new IOException("closed");
            }
            int chunk = Math.min(len, 17);
            for (int i = 0; i < chunk; i++) {
                b[off + i] = (byte) ((emittedBytes + i) & 0x7F);
            }
            emittedBytes += chunk;
            return chunk;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    /** Stream that injects an IOException on read after emitting a prefix and/or on close. */
    private static final class FailingToyStream extends InputStream {
        private final byte[] prefix;
        private final String readFailureMessage;
        private final String closeFailureMessage;
        private int position;
        boolean closed;

        FailingToyStream(byte[] prefix, String readFailureMessage, String closeFailureMessage) {
            this.prefix = prefix;
            this.readFailureMessage = readFailureMessage;
            this.closeFailureMessage = closeFailureMessage;
        }

        @Override
        public int read() {
            throw new UnsupportedOperationException();
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (position < prefix.length) {
                int n = Math.min(len, prefix.length - position);
                System.arraycopy(prefix, position, b, off, n);
                position += n;
                return n;
            }
            if (readFailureMessage != null) {
                throw new IOException(readFailureMessage);
            }
            return -1;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            if (closeFailureMessage != null) {
                throw new IOException(closeFailureMessage);
            }
        }
    }
}
