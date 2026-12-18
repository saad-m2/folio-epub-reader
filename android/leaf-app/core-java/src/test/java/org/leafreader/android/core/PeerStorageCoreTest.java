package org.leafreader.android.core;

import java.util.Arrays;
import java.util.UUID;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import org.leafreader.android.core.credential.CredentialBinding;
import org.leafreader.android.core.credential.CredentialCipher;
import org.leafreader.android.core.credential.CredentialKeyLookup;
import org.leafreader.android.core.credential.CredentialKeyResolver;
import org.leafreader.android.core.credential.CredentialOpenResult;
import org.leafreader.android.core.credential.CredentialProvisioningGate;
import org.leafreader.android.core.credential.CredentialPurpose;
import org.leafreader.android.core.credential.CredentialSealResult;
import org.leafreader.android.core.model.BookAvailability;
import org.leafreader.android.core.model.BridgeResult;
import org.leafreader.android.core.model.LibraryBookRecord;
import org.leafreader.android.core.model.ReaderSession;
import org.leafreader.android.core.model.SafeErrorCode;
import org.leafreader.android.core.model.UriBindingRecord;
import org.leafreader.android.core.store.InMemoryLeafStoreBackend;
import org.leafreader.android.core.store.LeafLibraryService;

public final class PeerStorageCoreTest {
    private static final String SHA_A = "a".repeat(64);
    private static final String DEVICE_ANDROID = "11111111-1111-4111-8111-111111111111";
    private static final String DEVICE_DESKTOP = "22222222-2222-4222-8222-222222222222";

    public static void main(String[] args) throws Exception {
        testMeaningfulMovementAndSyncApply();
        testKeepFreshAndSessionNonInvalidation();
        testPeerIdentityKeystoreFailClosed();
        System.out.println("PeerStorageCoreTest: ALL PASSED");
    }

    private static void testMeaningfulMovementAndSyncApply() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);

        UriBindingRecord uri = new UriBindingRecord(
                UUID.randomUUID().toString(),
                "content://org.leaf.docs/book1",
                "org.leaf.docs",
                true,
                1_000L);
        LibraryBookRecord imported = service.importBook(
                "Test Book", "Author", "pkg-1", SHA_A, 1024L, uri, null, null, 1_000L).value();
        assertTrue(!imported.positionSyncInitialized(), "Fresh import must have positionSyncInitialized=false");
        assertEquals(0L, imported.positionUpdatedAtEpochMs(), "Fresh import positionUpdatedAt=0");
        assertEquals(null, imported.positionUpdatedBy(), "Fresh import positionUpdatedBy=null");

        ReaderSession session = service.openSession(imported.bookId(), 2_000L).value();
        LibraryBookRecord afterOpen = backend.getBook(imported.bookId());
        assertEquals(0L, afterOpen.positionUpdatedAtEpochMs(), "openSession must not bump positionUpdatedAt");
        assertTrue(!afterOpen.positionSyncInitialized(), "openSession must not flip positionSyncInitialized");

        // First real locator save bumps timestamp & initializes sync
        LibraryBookRecord moved = service.saveLocator(
                session.sessionId(),
                imported.bookId(),
                "{\"href\":\"ch1.xhtml\",\"resourceProgress\":0.25}",
                0.25,
                3_000L,
                DEVICE_ANDROID).value();
        assertTrue(moved.positionSyncInitialized(), "saveLocator sets positionSyncInitialized=true");
        assertEquals(3_000L, moved.positionUpdatedAtEpochMs(), "saveLocator bumps positionUpdatedAt");
        assertEquals(DEVICE_ANDROID, moved.positionUpdatedBy(), "saveLocator stamps localDeviceId");

        // Tiny reflow jitter within tolerance does NOT bump positionUpdatedAt
        LibraryBookRecord jitter = service.saveLocator(
                session.sessionId(),
                imported.bookId(),
                "{\"href\":\"ch1.xhtml\",\"resourceProgress\":0.2503}",
                0.2503,
                4_000L,
                DEVICE_ANDROID).value();
        assertEquals(3_000L, jitter.positionUpdatedAtEpochMs(), "Reflow jitter must not bump positionUpdatedAt");

        // Availability change and relink preserve positionUpdatedAt
        service.markAvailability(imported.bookId(), BookAvailability.RESTORED_NEEDS_RELINK, 5_000L);
        LibraryBookRecord relinked = service.relinkRestoredBook(imported.bookId(), uri, SHA_A, 6_000L).value();
        assertEquals(3_000L, relinked.positionUpdatedAtEpochMs(), "Relink must preserve positionUpdatedAt");
        assertEquals(DEVICE_ANDROID, relinked.positionUpdatedBy(), "Relink must preserve positionUpdatedBy");
    }

    private static void testKeepFreshAndSessionNonInvalidation() {
        InMemoryLeafStoreBackend backend = new InMemoryLeafStoreBackend();
        LeafLibraryService service = new LeafLibraryService(backend);

        UriBindingRecord uri = new UriBindingRecord(
                UUID.randomUUID().toString(),
                "content://org.leaf.docs/book2",
                "org.leaf.docs",
                true,
                1_000L);
        LibraryBookRecord imported = service.importBook(
                "Book 2", "Author", null, SHA_A, 2048L, uri, null, null, 1_000L).value();
        ReaderSession session = service.openSession(imported.bookId(), 2_000L).value();

        // applySyncedLocator works without invalidating active session
        LibraryBookRecord synced = service.applySyncedLocator(
                imported.bookId(),
                "{\"href\":\"ch3.xhtml\",\"resourceProgress\":0.62}",
                0.62,
                10_000L,
                DEVICE_DESKTOP,
                12_000L,
                15_000L).value();
        assertEquals(0.62, synced.progress(), "Synced progress applied");
        assertEquals(10_000L, synced.positionUpdatedAtEpochMs(), "Synced positionUpdatedAt applied");
        assertEquals(DEVICE_DESKTOP, synced.positionUpdatedBy(), "Synced positionUpdatedBy applied");
        assertEquals(12_000L, synced.lastOpenedAtEpochMs(), "Synced lastOpened merged via MAX");
        assertTrue(service.hasActiveSession(session.sessionId()), "applySyncedLocator must not invalidate active session");

        // Reject forbidden keys in synced locator
        BridgeResult<LibraryBookRecord> bad = service.applySyncedLocator(
                imported.bookId(),
                "{\"href\":\"ch3.xhtml\",\"translationText\":\"forbidden\"}",
                0.62,
                16_000L,
                DEVICE_DESKTOP,
                16_000L,
                16_000L);
        assertEquals(SafeErrorCode.INVALID_REQUEST, bad.errorCode(), "Forbidden key rejected");

        // Keep fresh at 0% stamps local ownership and clears locator
        LibraryBookRecord fresh = service.markPositionKeepFresh(imported.bookId(), DEVICE_ANDROID, 20_000L).value();
        assertEquals(0.0, fresh.progress(), "Keep fresh sets progress to 0");
        assertEquals(null, fresh.locatorJson(), "Keep fresh clears locatorJson");
        assertEquals(20_000L, fresh.positionUpdatedAtEpochMs(), "Keep fresh stamps nowMs");
        assertEquals(DEVICE_ANDROID, fresh.positionUpdatedBy(), "Keep fresh stamps localDeviceId");
        assertTrue(fresh.positionSyncInitialized(), "Keep fresh initializes sync");
    }

    private static void testPeerIdentityKeystoreFailClosed() throws Exception {
        KeyGenerator gen = KeyGenerator.getInstance("AES");
        gen.init(256);
        SecretKey key = gen.generateKey();

        final CredentialKeyLookup[] mode = new CredentialKeyLookup[] { CredentialKeyLookup.available(key) };
        CredentialKeyResolver resolver = new CredentialKeyResolver() {
            @Override
            public CredentialKeyLookup resolveExisting(CredentialBinding binding) {
                return mode[0];
            }

            @Override
            public CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding) {
                return mode[0];
            }
        };

        CredentialBinding binding = new CredentialBinding("iroh", "local-device", CredentialPurpose.PEER_IDENTITY);
        CredentialCipher cipher = new CredentialCipher(resolver);
        byte[] rawKey = new byte[32];
        for (int i = 0; i < 32; i++) {
            rawKey[i] = (byte) (0x40 + i);
        }

        CredentialSealResult sealed = cipher.sealInitialRecord(
                binding, rawKey, () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES);
        assertTrue(sealed.isSuccess(), "Seal PEER_IDENTITY succeeds");

        CredentialOpenResult opened = cipher.open(binding, sealed.envelope());
        assertTrue(opened.isSuccess(), "Open PEER_IDENTITY succeeds");
        assertTrue(Arrays.equals(rawKey, opened.plaintext()), "Decrypted key matches original");
        opened.wipe();

        // Fail closed on invalidated keystore key
        mode[0] = CredentialKeyLookup.invalidated();
        CredentialOpenResult failed = cipher.open(binding, sealed.envelope());
        assertTrue(!failed.isSuccess(), "Invalidated key must fail closed");
    }

    private static void assertTrue(boolean condition, String label) {
        if (!condition) {
            throw new AssertionError("Assertion failed: " + label);
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(label + ": expected <" + expected + "> but got <" + actual + ">");
        }
    }
}
