package org.leafreader.credential.crypto;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

/**
 * Host-independent plain-JVM proof tests for the credential cipher boundary.
 *
 * <p>Uses only synthetic identifiers and sentinel strings. Key material is a fixed
 * <b>test-only software key</b> ({@link #TEST_ONLY_KEY_A}, {@link #TEST_ONLY_KEY_B}, or
 * deterministic synthetic bytes in the concurrency seam test) supplied by test-only fakes. It is
 * not generated, stored, or protected by Android Keystore and must never be used outside this
 * proof.</p>
 *
 * <p>No Android types, device, emulator, adb, network, external dependency, or real credential is
 * involved.</p>
 */
public final class CredentialCipherProofTest {
    private static final byte[] TEST_ONLY_KEY_A = syntheticKey((byte) 0x11);
    private static final byte[] TEST_ONLY_KEY_B = syntheticKey((byte) 0x22);
    private static final String PLAINTEXT_SENTINEL = "S3NT1NEL-PROOF-CREDENTIAL";
    private static final byte[] PLAINTEXT = PLAINTEXT_SENTINEL.getBytes(StandardCharsets.UTF_8);
    private static final byte[] UPDATED_PLAINTEXT =
            "S3NT1NEL-UPDATED-CREDENTIAL".getBytes(StandardCharsets.UTF_8);

    private static int passed;
    private static int failed;

    public static void main(String[] args) {
        run("bindingValidation", CredentialCipherProofTest::bindingValidation);
        run("aadCanonicalization", CredentialCipherProofTest::aadCanonicalization);
        run("sealOpenRoundTrip", CredentialCipherProofTest::sealOpenRoundTrip);
        run("freshNoncePerSeal", CredentialCipherProofTest::freshNoncePerSeal);
        run("bindingMismatchRejected", CredentialCipherProofTest::bindingMismatchRejected);
        run("tamperRejected", CredentialCipherProofTest::tamperRejected);
        run("envelopeBounds", CredentialCipherProofTest::envelopeBounds);
        run("envelopeParseStrictness", CredentialCipherProofTest::envelopeParseStrictness);
        run("openNeverCreatesOrRotatesKey", CredentialCipherProofTest::openNeverCreatesOrRotatesKey);
        run("existingKeyAbsentSealAndUpdateRejected",
                CredentialCipherProofTest::existingKeyAbsentSealAndUpdateRejected);
        run("explicitFirstCreateProvisioning",
                CredentialCipherProofTest::explicitFirstCreateProvisioning);
        run("concurrentSameAliasEnsureSerialized",
                CredentialCipherProofTest::concurrentSameAliasEnsureSerialized);
        run("tagLengthAndFailurePrivacy", CredentialCipherProofTest::tagLengthAndFailurePrivacy);
        run("defensiveCopiesAndWipe", CredentialCipherProofTest::defensiveCopiesAndWipe);

        System.out.println("CredentialCipherProofTest: " + passed + " passed, " + failed + " failed");
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void bindingValidation() {
        expectIllegalArgument(() -> new CredentialBinding(null, "account", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("", "account", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("DeepL", "account", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("1deepl", "account", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("deepl_api", "account", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("a".repeat(
                CredentialBinding.MAX_PROVIDER_ID_BYTES + 1), "account", CredentialPurpose.API_KEY));

        CredentialBinding maxProvider = new CredentialBinding(
                "a".repeat(CredentialBinding.MAX_PROVIDER_ID_BYTES), "account",
                CredentialPurpose.API_KEY);
        assertEquals(CredentialBinding.MAX_PROVIDER_ID_BYTES, maxProvider.providerId().length(),
                "max provider length accepted");

        new CredentialBinding("microsoft", "konto-\u00fc", CredentialPurpose.API_KEY);
        expectIllegalArgument(() -> new CredentialBinding("deepl", "", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("deepl", "a\nb", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("deepl", "\uD800", CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("deepl", null, CredentialPurpose.API_KEY));
        expectIllegalArgument(() -> new CredentialBinding("deepl", "account", null));

        new CredentialBinding("deepl", "a".repeat(CredentialBinding.MAX_ACCOUNT_ID_BYTES),
                CredentialPurpose.API_KEY);
        expectIllegalArgument(() -> new CredentialBinding("deepl",
                "a".repeat(CredentialBinding.MAX_ACCOUNT_ID_BYTES + 1), CredentialPurpose.API_KEY));
        // 64 x U+00FC is exactly 128 UTF-8 bytes; 65 is 130 bytes and must fail.
        new CredentialBinding("deepl", "\u00fc".repeat(64), CredentialPurpose.API_KEY);
        expectIllegalArgument(() -> new CredentialBinding("deepl", "\u00fc".repeat(65),
                CredentialPurpose.API_KEY));

        try {
            new CredentialBinding("BadProvider", "account", CredentialPurpose.API_KEY);
            fail("invalid provider accepted");
        } catch (IllegalArgumentException e) {
            assertFalse(String.valueOf(e.getMessage()).contains("BadProvider"),
                    "validation message must not echo the supplied identifier");
        }
    }

    private static void aadCanonicalization() {
        CredentialBinding base = new CredentialBinding("deepl", "account", CredentialPurpose.API_KEY);
        byte[] first = CredentialAad.encode(base);
        byte[] second = CredentialAad.encode(base);
        assertArrayEquals(first, second, "AAD is deterministic");
        assertTrue(first.length <= CredentialAad.MAX_AAD_BYTES, "AAD bounded");
        assertEquals(CredentialAad.DOMAIN_SEPARATOR, new String(first, 0,
                        CredentialAad.DOMAIN_SEPARATOR.length(), StandardCharsets.US_ASCII),
                "AAD domain prefix");

        assertFalse(Arrays.equals(first, CredentialAad.encode(
                        new CredentialBinding("deepl", "account", CredentialPurpose.API_SECRET))),
                "purpose changes AAD");
        assertFalse(Arrays.equals(first, CredentialAad.encode(
                        new CredentialBinding("deepl", "other", CredentialPurpose.API_KEY))),
                "account changes AAD");
        assertFalse(Arrays.equals(first, CredentialAad.encode(
                        new CredentialBinding("traduck", "account", CredentialPurpose.API_KEY))),
                "provider changes AAD");

        byte[] providerAbAccountC = CredentialAad.encode(
                new CredentialBinding("ab", "c", CredentialPurpose.API_KEY));
        byte[] providerAAccountBc = CredentialAad.encode(
                new CredentialBinding("a", "bc", CredentialPurpose.API_KEY));
        assertFalse(Arrays.equals(providerAbAccountC, providerAAccountBc),
                "length prefixes prevent concatenation ambiguity");
    }

    private static void sealOpenRoundTrip() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("deepl", "account-1",
                CredentialPurpose.API_KEY);

        CredentialSealResult sealed = cipher.seal(binding, PLAINTEXT);
        assertTrue(sealed.isSuccess(), "seal succeeds");
        assertEquals(null, sealed.failure(), "success has no failure code");
        assertEquals(1, resolver.existingCalls, "seal uses existing-key lookup");
        assertEquals(0, resolver.ensureCalls, "seal never invokes provisioning");
        byte[] encoded = sealed.envelope();
        assertEnvelopeBounds(encoded);

        CredentialEnvelope.ParseResult parsed = CredentialEnvelope.parse(encoded);
        assertTrue(parsed.isSuccess(), "sealed envelope parses");
        CredentialEnvelope envelope = parsed.envelope();
        assertEquals(CredentialEnvelope.FORMAT_VERSION, envelope.version(), "envelope version");
        assertEquals(CredentialEnvelope.IV_LENGTH_BYTES, envelope.iv().length, "nonce length");
        assertEquals(PLAINTEXT.length + CredentialEnvelope.AUTH_TAG_LENGTH_BYTES,
                envelope.ciphertext().length, "ciphertext+tag length");
        assertFalse(Arrays.equals(PLAINTEXT, envelope.ciphertext()),
                "ciphertext differs from plaintext");

        CredentialOpenResult opened = cipher.open(binding, encoded);
        assertTrue(opened.isSuccess(), "open succeeds");
        assertArrayEquals(PLAINTEXT, opened.plaintext(), "round trip plaintext");
        opened.wipe();
        expectIllegalState(opened::plaintext, "wiped result refuses plaintext");
    }

    private static void freshNoncePerSeal() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("zpk", "account-1",
                CredentialPurpose.API_SECRET);

        byte[] first = cipher.seal(binding, PLAINTEXT).envelope();
        byte[] second = cipher.seal(binding, PLAINTEXT).envelope();
        byte[] firstIv = CredentialEnvelope.parse(first).envelope().iv();
        byte[] secondIv = CredentialEnvelope.parse(second).envelope().iv();

        assertFalse(Arrays.equals(firstIv, secondIv), "each seal uses a fresh nonce");
        assertFalse(Arrays.equals(first, second), "each seal produces distinct ciphertext");
        assertArrayEquals(PLAINTEXT, cipher.open(binding, first).plaintext(),
                "first envelope still opens");
        assertArrayEquals(PLAINTEXT, cipher.open(binding, second).plaintext(),
                "second envelope still opens");
    }

    private static void bindingMismatchRejected() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        byte[] encoded = cipher.seal(new CredentialBinding("lara", "account-1",
                CredentialPurpose.API_SECRET), PLAINTEXT).envelope();

        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED, cipher.open(
                new CredentialBinding("lara", "account-2", CredentialPurpose.API_SECRET), encoded),
                "account mismatch");
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED, cipher.open(
                new CredentialBinding("traduck", "account-1", CredentialPurpose.API_SECRET), encoded),
                "provider mismatch");
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED, cipher.open(
                new CredentialBinding("lara", "account-1", CredentialPurpose.API_KEY), encoded),
                "purpose mismatch");
    }

    private static void tamperRejected() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("microsoft", "account-1",
                CredentialPurpose.API_KEY);
        byte[] encoded = cipher.seal(binding, PLAINTEXT).envelope();

        byte[] versionFlipped = encoded.clone();
        versionFlipped[0] = (byte) (versionFlipped[0] ^ 0x01);
        assertFailure(CredentialFailureCode.UNSUPPORTED_ENVELOPE_VERSION,
                cipher.open(binding, versionFlipped), "version tamper");

        byte[] ivFlipped = encoded.clone();
        ivFlipped[CredentialEnvelope.HEADER_LENGTH_BYTES] ^= 0x01;
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED,
                cipher.open(binding, ivFlipped), "nonce tamper");

        byte[] ciphertextFlipped = encoded.clone();
        ciphertextFlipped[CredentialEnvelope.HEADER_LENGTH_BYTES
                + CredentialEnvelope.IV_LENGTH_BYTES] ^= 0x01;
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED,
                cipher.open(binding, ciphertextFlipped), "ciphertext tamper");

        byte[] tagFlipped = encoded.clone();
        tagFlipped[tagFlipped.length - 1] ^= 0x01;
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED,
                cipher.open(binding, tagFlipped), "tag tamper");

        assertFailure(CredentialFailureCode.MALFORMED_ENVELOPE,
                cipher.open(binding, Arrays.copyOf(encoded, encoded.length - 1)), "truncation");
        assertFailure(CredentialFailureCode.MALFORMED_ENVELOPE,
                cipher.open(binding, Arrays.copyOf(encoded, encoded.length + 1)), "trailing byte");

        TestOnlySoftwareKeyResolver wrongKey = TestOnlySoftwareKeyResolver.available();
        wrongKey.useKey(TEST_ONLY_KEY_B);
        assertFailure(CredentialFailureCode.AUTHENTICATION_FAILED,
                new CredentialCipher(wrongKey).open(binding, encoded), "wrong key");
    }

    private static void envelopeBounds() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("traduck", "account-1",
                CredentialPurpose.API_KEY);

        assertFailure(CredentialFailureCode.EMPTY_PLAINTEXT,
                cipher.seal(binding, new byte[0]), "empty plaintext");
        assertEquals(0, resolver.existingCalls, "empty plaintext does not touch the key source");
        assertEquals(0, resolver.ensureCalls, "empty plaintext does not touch provisioning");

        assertFailure(CredentialFailureCode.PLAINTEXT_TOO_LARGE,
                cipher.seal(binding, new byte[CredentialEnvelope.MAX_PLAINTEXT_BYTES + 1]),
                "oversized plaintext");
        assertEquals(0, resolver.existingCalls, "oversized plaintext does not touch the key source");

        AtomicInteger gateCalls = new AtomicInteger();
        CredentialProvisioningGate countingGate = () -> {
            gateCalls.incrementAndGet();
            return CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES;
        };
        assertFailure(CredentialFailureCode.EMPTY_PLAINTEXT,
                cipher.sealInitialRecord(binding, new byte[0], countingGate),
                "initial seal rejects empty plaintext before gate");
        assertFailure(CredentialFailureCode.PLAINTEXT_TOO_LARGE,
                cipher.sealInitialRecord(binding,
                        new byte[CredentialEnvelope.MAX_PLAINTEXT_BYTES + 1], countingGate),
                "initial seal rejects oversized plaintext before gate");
        assertEquals(0, gateCalls.get(), "invalid plaintext does not consult provisioning gate");
        assertEquals(0, resolver.ensureCalls, "invalid plaintext does not touch provisioning");

        byte[] max = syntheticBytes(CredentialEnvelope.MAX_PLAINTEXT_BYTES);
        CredentialSealResult sealed = cipher.seal(binding, max);
        assertTrue(sealed.isSuccess(), "max plaintext accepted");
        assertEnvelopeBounds(sealed.envelope());
        assertTrue(sealed.envelope().length <= CredentialEnvelope.MAX_ENVELOPE_BYTES,
                "max plaintext envelope bounded");
        assertArrayEquals(max, cipher.open(binding, sealed.envelope()).plaintext(),
                "max plaintext round trip");
    }

    private static void envelopeParseStrictness() {
        assertEquals(CredentialFailureCode.MALFORMED_ENVELOPE,
                CredentialEnvelope.parse(new byte[0]).failure(), "empty envelope");
        assertEquals(CredentialFailureCode.UNSUPPORTED_ENVELOPE_VERSION,
                CredentialEnvelope.parse(new byte[] {0x02}).failure(), "short unknown version");

        byte[] valid = validEnvelope();
        byte[] unknownVersion = valid.clone();
        unknownVersion[0] = 0x02;
        assertEquals(CredentialFailureCode.UNSUPPORTED_ENVELOPE_VERSION,
                CredentialEnvelope.parse(unknownVersion).failure(), "unknown version");

        byte[] oversized = new byte[CredentialEnvelope.MAX_ENVELOPE_BYTES + 1];
        oversized[0] = (byte) CredentialEnvelope.FORMAT_VERSION;
        assertEquals(CredentialFailureCode.ENVELOPE_TOO_LARGE,
                CredentialEnvelope.parse(oversized).failure(), "oversized envelope");

        byte[] shortHeader = Arrays.copyOf(valid, CredentialEnvelope.MIN_ENVELOPE_BYTES - 1);
        assertEquals(CredentialFailureCode.MALFORMED_ENVELOPE,
                CredentialEnvelope.parse(shortHeader).failure(), "short envelope");

        byte[] wrongIvLength = valid.clone();
        wrongIvLength[1] = 11;
        assertEquals(CredentialFailureCode.MALFORMED_ENVELOPE,
                CredentialEnvelope.parse(wrongIvLength).failure(), "wrong nonce length");

        byte[] tagOnly = valid.clone();
        tagOnly[5] = (byte) CredentialEnvelope.AUTH_TAG_LENGTH_BYTES;
        assertEquals(CredentialFailureCode.MALFORMED_ENVELOPE,
                CredentialEnvelope.parse(tagOnly).failure(), "ciphertext without plaintext byte");

        byte[] declaredTooLarge = valid.clone();
        declaredTooLarge[2] = (byte) 0xFF;
        declaredTooLarge[3] = (byte) 0xFF;
        declaredTooLarge[4] = (byte) 0xFF;
        declaredTooLarge[5] = (byte) 0xFF;
        assertEquals(CredentialFailureCode.ENVELOPE_TOO_LARGE,
                CredentialEnvelope.parse(declaredTooLarge).failure(), "declared oversized ciphertext");

        byte[] declaredShort = valid.clone();
        int declared = CredentialEnvelope.parse(valid).envelope().ciphertext().length - 1;
        declaredShort[2] = (byte) (declared >>> 24);
        declaredShort[3] = (byte) (declared >>> 16);
        declaredShort[4] = (byte) (declared >>> 8);
        declaredShort[5] = (byte) declared;
        assertEquals(CredentialFailureCode.MALFORMED_ENVELOPE,
                CredentialEnvelope.parse(declaredShort).failure(), "declared length mismatch");

        expectIllegalArgument(() -> new CredentialEnvelope(new byte[11],
                new byte[CredentialEnvelope.AUTH_TAG_LENGTH_BYTES + 1]));
        expectIllegalArgument(() -> new CredentialEnvelope(
                new byte[CredentialEnvelope.IV_LENGTH_BYTES],
                new byte[CredentialEnvelope.AUTH_TAG_LENGTH_BYTES]));
        expectIllegalArgument(() -> new CredentialEnvelope(
                new byte[CredentialEnvelope.IV_LENGTH_BYTES],
                new byte[CredentialEnvelope.MAX_CIPHERTEXT_BYTES + 1]));
    }

    private static void openNeverCreatesOrRotatesKey() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("deepl", "account-1",
                CredentialPurpose.API_KEY);
        byte[] encoded = cipher.seal(binding, PLAINTEXT).envelope();
        resolver.resetCalls();

        resolver.existingLookup = CredentialKeyLookup.absent();
        assertFailure(CredentialFailureCode.KEY_ABSENT, cipher.open(binding, encoded), "absent key");
        assertEquals(1, resolver.existingCalls, "existing-key path queried once");
        assertEquals(0, resolver.ensureCalls, "open never asks to provision a key");

        resolver.resetCalls();
        resolver.existingLookup = CredentialKeyLookup.invalidated();
        assertFailure(CredentialFailureCode.KEY_INVALIDATED, cipher.open(binding, encoded),
                "invalidated key");
        assertEquals(0, resolver.ensureCalls, "invalidated key is not silently replaced");

        resolver.resetCalls();
        resolver.existingLookup = CredentialKeyLookup.unavailable();
        assertFailure(CredentialFailureCode.KEY_UNAVAILABLE, cipher.open(binding, encoded),
                "unavailable key");

        resolver.resetCalls();
        resolver.existingFailure = new RuntimeException("LEAK-SENTINEL-cause");
        CredentialOpenResult thrown = cipher.open(binding, encoded);
        assertFailure(CredentialFailureCode.KEY_UNAVAILABLE, thrown,
                "resolver runtime exception normalizes");
        assertFalse(thrown.toString().contains("LEAK-SENTINEL"),
                "resolver exception text does not leak");

        resolver.resetCalls();
        resolver.existingFailure = null;
        resolver.existingLookup = CredentialKeyLookup.available(
                new SecretKeySpec(TEST_ONLY_KEY_A, "AES"));
        assertFailure(CredentialFailureCode.MALFORMED_ENVELOPE,
                cipher.open(binding, new byte[] {0x01}), "unparseable envelope");
        assertEquals(0, resolver.existingCalls, "malformed envelope is rejected before key lookup");
    }

    private static void existingKeyAbsentSealAndUpdateRejected() {
        TestOnlyFakeKeyStore fakeStore = new TestOnlyFakeKeyStore();
        SerializedAliasKeyResolver resolver =
                new SerializedAliasKeyResolver("leaf.absent.alias.v1", fakeStore);
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("zpk", "account-1",
                CredentialPurpose.APPLICATION_ID);

        // Simulate a restored/reset store that has prior envelopes but no Keystore key:
        // default seal (used for both updates and adding rows) MUST fail closed with KEY_ABSENT
        // and MUST NOT generate a new key under the shared alias.
        CredentialSealResult updateAttempt = cipher.seal(binding, UPDATED_PLAINTEXT);
        assertFailure(CredentialFailureCode.KEY_ABSENT, updateAttempt,
                "default seal/update fails closed when key is absent");
        assertEquals(0, fakeStore.generateCalls.get(),
                "default seal/update never generates a key when alias is absent");

        // Also verify status propagation and exception sanitization on default seal.
        TestOnlySoftwareKeyResolver mockResolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher mockCipher = new CredentialCipher(mockResolver);

        mockResolver.existingLookup = CredentialKeyLookup.absent();
        assertFailure(CredentialFailureCode.KEY_ABSENT, mockCipher.seal(binding, PLAINTEXT),
                "absent existing key on seal");
        assertEquals(0, mockResolver.ensureCalls, "default seal never calls ensureKeyIfAbsent");

        mockResolver.existingLookup = CredentialKeyLookup.invalidated();
        assertFailure(CredentialFailureCode.KEY_INVALIDATED, mockCipher.seal(binding, PLAINTEXT),
                "invalidated existing key is reported, not replaced");
        assertEquals(0, mockResolver.ensureCalls, "invalidated seal never calls ensureKeyIfAbsent");

        mockResolver.existingLookup = CredentialKeyLookup.unavailable();
        assertFailure(CredentialFailureCode.KEY_UNAVAILABLE, mockCipher.seal(binding, PLAINTEXT),
                "unavailable existing key on seal");

        mockResolver.existingFailure = new RuntimeException("LEAK-SENTINEL-seal-cause");
        CredentialSealResult thrown = mockCipher.seal(binding, PLAINTEXT);
        assertFailure(CredentialFailureCode.KEY_UNAVAILABLE, thrown,
                "resolver runtime exception normalizes on seal");
        assertFalse(thrown.toString().contains("LEAK-SENTINEL"),
                "resolver exception text does not leak on seal");
    }

    private static void explicitFirstCreateProvisioning() {
        TestOnlyFakeKeyStore fakeStore = new TestOnlyFakeKeyStore();
        SerializedAliasKeyResolver resolver =
                new SerializedAliasKeyResolver("leaf.first.create.v1", fakeStore);
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("deepl", "account-1",
                CredentialPurpose.API_KEY);

        // Fail-closed gate decisions MUST deny provisioning before touching the key resolver.
        assertFailure(CredentialFailureCode.KEY_PROVISIONING_DENIED,
                cipher.sealInitialRecord(binding, PLAINTEXT,
                        () -> CredentialProvisioningGate.Decision.DENY_PRIOR_ENVELOPES_EXIST),
                "prior envelopes deny initial provisioning");
        assertFailure(CredentialFailureCode.KEY_PROVISIONING_DENIED,
                cipher.sealInitialRecord(binding, PLAINTEXT,
                        () -> CredentialProvisioningGate.Decision.DENY_STORE_UNAVAILABLE),
                "unavailable store denies initial provisioning");
        assertFailure(CredentialFailureCode.KEY_PROVISIONING_DENIED,
                cipher.sealInitialRecord(binding, PLAINTEXT, () -> null),
                "null gate decision fails closed");

        CredentialSealResult throwingGateResult = cipher.sealInitialRecord(binding, PLAINTEXT, () -> {
            throw new RuntimeException("LEAK-SENTINEL-store-path");
        });
        assertFailure(CredentialFailureCode.KEY_PROVISIONING_DENIED, throwingGateResult,
                "throwing gate fails closed");
        assertFalse(throwingGateResult.toString().contains("LEAK-SENTINEL"),
                "throwing gate exception text does not leak");
        assertEquals(0, fakeStore.generateCalls.get(),
                "denied provisioning never generates a key");

        // Authorized explicit first create provisions once and seals the first envelope.
        CredentialSealResult firstSealed = cipher.sealInitialRecord(binding, PLAINTEXT,
                () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES);
        assertTrue(firstSealed.isSuccess(), "authorized first create succeeds");
        assertEquals(1, fakeStore.generateCalls.get(), "key generated exactly once");

        // Subsequent open and update use existing-key-only path (no additional generation).
        CredentialOpenResult opened = cipher.open(binding, firstSealed.envelope());
        assertTrue(opened.isSuccess(), "open after first create succeeds");
        assertArrayEquals(PLAINTEXT, opened.plaintext(), "first create round trip");

        CredentialSealResult updated = cipher.seal(binding, UPDATED_PLAINTEXT);
        assertTrue(updated.isSuccess(), "subsequent update uses existing key");
        assertEquals(1, fakeStore.generateCalls.get(), "update does not regenerate key");
        assertArrayEquals(UPDATED_PLAINTEXT, cipher.open(binding, updated.envelope()).plaintext(),
                "updated envelope opens with same key");

        // Existing invalidated alias must be reported as KEY_INVALIDATED, never overwritten.
        TestOnlyFakeKeyStore invalidatedStore = new TestOnlyFakeKeyStore();
        invalidatedStore.markInvalidated("leaf.invalidated.alias.v1");
        SerializedAliasKeyResolver invalidatedResolver =
                new SerializedAliasKeyResolver("leaf.invalidated.alias.v1", invalidatedStore);
        CredentialCipher invalidatedCipher = new CredentialCipher(invalidatedResolver);
        assertFailure(CredentialFailureCode.KEY_INVALIDATED,
                invalidatedCipher.sealInitialRecord(binding, PLAINTEXT,
                        () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES),
                "invalidated key is never overwritten by initial provisioning");
        assertEquals(0, invalidatedStore.generateCalls.get(),
                "invalidated alias never triggers generateKey");
    }

    private static void concurrentSameAliasEnsureSerialized() {
        String alias = "leaf.concurrent.shared.v1";
        CountDownLatch firstEnteredGenerate = new CountDownLatch(1);
        CountDownLatch allowGenerateToFinish = new CountDownLatch(1);
        TestOnlyFakeKeyStore sharedFakeStore = new TestOnlyFakeKeyStore(
                firstEnteredGenerate, allowGenerateToFinish);

        // Two distinct resolver instances in the same process targeting the same alias.
        SerializedAliasKeyResolver resolverA = new SerializedAliasKeyResolver(alias, sharedFakeStore);
        SerializedAliasKeyResolver resolverB = new SerializedAliasKeyResolver(alias, sharedFakeStore);
        CredentialCipher cipherA = new CredentialCipher(resolverA);
        CredentialCipher cipherB = new CredentialCipher(resolverB);

        CredentialBinding bindingA = new CredentialBinding("deepl", "account-a",
                CredentialPurpose.API_KEY);
        CredentialBinding bindingB = new CredentialBinding("lara", "account-b",
                CredentialPurpose.API_SECRET);

        AtomicReference<CredentialSealResult> resultA = new AtomicReference<>();
        AtomicReference<CredentialSealResult> resultB = new AtomicReference<>();
        AtomicReference<Throwable> threadError = new AtomicReference<>();

        Thread threadA = new Thread(() -> {
            try {
                resultA.set(cipherA.sealInitialRecord(bindingA, PLAINTEXT,
                        () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES));
            } catch (Throwable t) {
                threadError.compareAndSet(null, t);
            }
        }, "concurrent-ensure-a");

        CountDownLatch threadBStarted = new CountDownLatch(1);
        Thread threadB = new Thread(() -> {
            try {
                threadBStarted.countDown();
                resultB.set(cipherB.sealInitialRecord(bindingB, UPDATED_PLAINTEXT,
                        () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES));
            } catch (Throwable t) {
                threadError.compareAndSet(null, t);
            }
        }, "concurrent-ensure-b");

        threadA.start();
        try {
            assertTrue(firstEnteredGenerate.await(2, TimeUnit.SECONDS),
                    "first resolver entered key generation");
            threadB.start();
            assertTrue(threadBStarted.await(2, TimeUnit.SECONDS), "second thread started");
            long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500);
            while (threadB.getState() != Thread.State.BLOCKED
                    && System.nanoTime() < deadlineNanos) {
                Thread.yield();
            }
            assertEquals(Thread.State.BLOCKED, threadB.getState(),
                    "second resolver instance blocks on the shared per-alias lock");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted while staging concurrent ensure test");
        } finally {
            allowGenerateToFinish.countDown();
        }

        try {
            threadA.join(2000);
            threadB.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("interrupted waiting for worker threads");
        }
        assertFalse(threadA.isAlive(), "thread A completed");
        assertFalse(threadB.isAlive(), "thread B completed");
        assertEquals(null, threadError.get(), "no unexpected worker error");

        assertTrue(resultA.get() != null && resultA.get().isSuccess(), "resolver A sealed");
        assertTrue(resultB.get() != null && resultB.get().isSuccess(), "resolver B sealed");
        assertEquals(1, sharedFakeStore.generateCalls.get(),
                "concurrent same-alias setup generates key exactly once");
        assertEquals(1, sharedFakeStore.maxConcurrentInGenerate.get(),
                "generateKey never runs concurrently for the same alias");

        // Cross-open proves both resolver instances used the exact same generated key.
        assertArrayEquals(UPDATED_PLAINTEXT,
                cipherA.open(bindingB, resultB.get().envelope()).plaintext(),
                "resolver A opens envelope sealed by resolver B");
        assertArrayEquals(PLAINTEXT,
                cipherB.open(bindingA, resultA.get().envelope()).plaintext(),
                "resolver B opens envelope sealed by resolver A");

        // Narrow seam edge cases: alias validation and exception sanitization.
        try {
            new SerializedAliasKeyResolver("bad alias!", sharedFakeStore);
            fail("invalid alias accepted");
        } catch (IllegalArgumentException e) {
            assertFalse(String.valueOf(e.getMessage()).contains("bad alias!"),
                    "alias validation message must not echo supplied alias");
        }
        SerializedAliasKeyResolver throwingResolver = new SerializedAliasKeyResolver(
                "leaf.throwing.ops.v1",
                new SerializedAliasKeyResolver.Operations() {
                    @Override
                    public boolean containsAlias(String ignored) {
                        throw new RuntimeException("LEAK-SENTINEL-ops");
                    }

                    @Override
                    public void generateKey(String ignored) {
                        throw new AssertionError("generateKey must not run when containsAlias fails");
                    }

                    @Override
                    public CredentialKeyLookup loadExistingKey(String ignored) {
                        throw new AssertionError("loadExistingKey must not run when containsAlias fails");
                    }
                });
        CredentialKeyLookup failedLookup = throwingResolver.ensureKeyIfAbsent(bindingA);
        assertEquals(CredentialKeyLookup.Status.UNAVAILABLE, failedLookup.status(),
                "throwing operations normalize to UNAVAILABLE");
        assertFalse(failedLookup.toString().contains("LEAK-SENTINEL"),
                "lookup toString does not leak operations exception text");
    }

    private static void tagLengthAndFailurePrivacy() {
        for (CredentialFailureCode code : CredentialFailureCode.values()) {
            assertFalse(code.safeMessage().isEmpty(), "safe message present: " + code.name());
            assertFalse(code.safeMessage().contains(PLAINTEXT_SENTINEL),
                    "safe message is constant: " + code.name());
        }

        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("deepl", "account-1",
                CredentialPurpose.API_KEY);
        byte[] encoded = cipher.seal(binding, PLAINTEXT).envelope();

        // Exact 128-bit GCM tag overhead check on produced ciphertext.
        CredentialEnvelope parsed = CredentialEnvelope.parse(encoded).envelope();
        assertEquals(PLAINTEXT.length + CredentialEnvelope.AUTH_TAG_LENGTH_BYTES,
                parsed.ciphertext().length, "sealed ciphertext carries exact 128-bit GCM tag");
        assertFalse(binding.toString().contains("account-1"),
                "binding toString does not include accountId");

        CredentialOpenResult failedOpen = cipher.open(new CredentialBinding("deepl", "account-2",
                CredentialPurpose.API_KEY), encoded);
        assertFalse(failedOpen.isSuccess(), "mismatch fails");
        String rendered = failedOpen + " " + failedOpen.failure().safeMessage();
        assertFalse(rendered.contains(PLAINTEXT_SENTINEL), "result does not leak plaintext");
        assertFalse(rendered.toLowerCase(Locale.ROOT).contains("sentinel"),
                "result does not leak sentinel text");
        assertFalse(rendered.contains("account-2"), "result does not leak accountId");
        expectIllegalState(failedOpen::plaintext, "failed open has no plaintext");

        CredentialSealResult failedSeal = cipher.seal(binding, new byte[0]);
        expectIllegalState(failedSeal::envelope, "failed seal has no envelope");
    }

    private static void defensiveCopiesAndWipe() {
        TestOnlySoftwareKeyResolver resolver = TestOnlySoftwareKeyResolver.available();
        CredentialCipher cipher = new CredentialCipher(resolver);
        CredentialBinding binding = new CredentialBinding("lara", "account-1",
                CredentialPurpose.ACCESS_KEY_ID);

        CredentialSealResult sealed = cipher.seal(binding, PLAINTEXT);
        byte[] returnedEnvelope = sealed.envelope();
        byte[] storedEnvelope = sealed.envelope();
        returnedEnvelope[returnedEnvelope.length - 1] ^= 0x01;
        assertArrayEquals(storedEnvelope, sealed.envelope(),
                "seal result accessor returns a copy");

        CredentialOpenResult opened = cipher.open(binding, sealed.envelope());
        assertTrue(opened.isSuccess(), "seal result unaffected by caller mutation");

        CredentialEnvelope envelope = CredentialEnvelope.parse(sealed.envelope()).envelope();
        byte[] ivBefore = envelope.iv();
        byte[] ciphertextBefore = envelope.ciphertext();
        byte[] ivCopy = envelope.iv();
        byte[] ciphertextCopy = envelope.ciphertext();
        ivCopy[0] ^= 0x01;
        ciphertextCopy[0] ^= 0x01;
        assertArrayEquals(ivBefore, envelope.iv(), "iv accessor returns a copy");
        assertArrayEquals(ciphertextBefore, envelope.ciphertext(),
                "ciphertext accessor returns a copy");

        byte[] plaintextCopy = opened.plaintext();
        plaintextCopy[0] ^= 0x01;
        assertArrayEquals(PLAINTEXT, opened.plaintext(), "plaintext accessor returns a copy");
        opened.wipe();
        expectIllegalState(opened::plaintext, "wipe zeroes retained plaintext");

        expectIllegalState(() -> CredentialKeyLookup.absent().key(), "absent lookup has no key");
        expectIllegalState(() -> CredentialKeyLookup.invalidated().key(),
                "invalidated lookup has no key");
        expectIllegalState(() -> CredentialKeyLookup.unavailable().key(),
                "unavailable lookup has no key");
    }

    /** Returns one valid v1 envelope under a synthetic binding for parser tests. */
    private static byte[] validEnvelope() {
        CredentialCipher cipher = new CredentialCipher(TestOnlySoftwareKeyResolver.available());
        return cipher.seal(new CredentialBinding("deepl", "account-1", CredentialPurpose.API_KEY),
                PLAINTEXT).envelope();
    }

    private static void assertEnvelopeBounds(byte[] encoded) {
        assertTrue(encoded.length >= CredentialEnvelope.MIN_ENVELOPE_BYTES,
                "envelope at least the minimum size");
        assertTrue(encoded.length <= CredentialEnvelope.MAX_ENVELOPE_BYTES,
                "envelope at most the maximum size");
        assertEquals(CredentialEnvelope.FORMAT_VERSION, encoded[0] & 0xFF, "version byte");
        assertEquals(CredentialEnvelope.IV_LENGTH_BYTES, encoded[1] & 0xFF, "nonce length byte");
    }

    private static void assertFailure(CredentialFailureCode expected, CredentialSealResult result,
            String label) {
        assertFalse(result.isSuccess(), label + ": expected failure");
        assertEquals(expected, result.failure(), label + ": failure code");
    }

    private static void assertFailure(CredentialFailureCode expected, CredentialOpenResult result,
            String label) {
        assertFalse(result.isSuccess(), label + ": expected failure");
        assertEquals(expected, result.failure(), label + ": failure code");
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

    private static void expectIllegalArgument(Runnable action) {
        try {
            action.run();
            fail("expected IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    private static void expectIllegalState(Runnable action, String label) {
        try {
            action.run();
            fail(label + ": expected IllegalStateException");
        } catch (IllegalStateException expected) {
            // expected
        }
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            fail(label + ": expected " + expected + " but was " + actual);
        }
    }

    private static void assertArrayEquals(byte[] expected, byte[] actual, String label) {
        if (!Arrays.equals(expected, actual)) {
            fail(label + ": byte arrays differ");
        }
    }

    private static void assertTrue(boolean condition, String label) {
        if (!condition) {
            fail(label);
        }
    }

    private static void assertFalse(boolean condition, String label) {
        if (condition) {
            fail(label);
        }
    }

    private static void fail(String message) {
        throw new AssertionError(message);
    }

    private static byte[] syntheticKey(byte seed) {
        byte[] key = new byte[32];
        for (int index = 0; index < key.length; index++) {
            key[index] = (byte) (seed + index);
        }
        return key;
    }

    private static byte[] syntheticBytes(int length) {
        byte[] bytes = new byte[length];
        for (int index = 0; index < length; index++) {
            bytes[index] = (byte) (index * 31 + 7);
        }
        return bytes;
    }

    /**
     * TEST ONLY. Supplies fixed software AES keys and never touches Android Keystore.
     *
     * <p>Explicitly fake: not generated by, stored in, or protected by Android Keystore, and not
     * suitable for any product use.</p>
     */
    private static final class TestOnlySoftwareKeyResolver implements CredentialKeyResolver {
        private CredentialKeyLookup existingLookup;
        private CredentialKeyLookup ensureLookup;
        private RuntimeException existingFailure;
        private RuntimeException ensureFailure;
        private int existingCalls;
        private int ensureCalls;

        static TestOnlySoftwareKeyResolver available() {
            TestOnlySoftwareKeyResolver resolver = new TestOnlySoftwareKeyResolver();
            resolver.useKey(TEST_ONLY_KEY_A);
            return resolver;
        }

        void useKey(byte[] rawKey) {
            SecretKey key = new SecretKeySpec(rawKey, "AES");
            this.existingLookup = CredentialKeyLookup.available(key);
            this.ensureLookup = CredentialKeyLookup.available(key);
        }

        void resetCalls() {
            existingCalls = 0;
            ensureCalls = 0;
        }

        @Override
        public CredentialKeyLookup resolveExisting(CredentialBinding binding) {
            existingCalls++;
            if (existingFailure != null) {
                throw existingFailure;
            }
            return existingLookup;
        }

        @Override
        public CredentialKeyLookup ensureKeyIfAbsent(CredentialBinding binding) {
            ensureCalls++;
            if (ensureFailure != null) {
                throw ensureFailure;
            }
            return ensureLookup;
        }
    }

    /**
     * TEST ONLY. In-memory fake keystore backing {@link SerializedAliasKeyResolver} to verify
     * per-alias serialization and non-overwriting generation on a plain JVM.
     */
    private static final class TestOnlyFakeKeyStore implements SerializedAliasKeyResolver.Operations {
        private final Map<String, SecretKey> keys = new HashMap<>();
        private final Set<String> invalidated = new HashSet<>();
        private final CountDownLatch onEnterGenerate;
        private final CountDownLatch releaseGenerate;
        private final AtomicInteger generateCalls = new AtomicInteger();
        private final AtomicInteger activeInGenerate = new AtomicInteger();
        private final AtomicInteger maxConcurrentInGenerate = new AtomicInteger();

        TestOnlyFakeKeyStore() {
            this(null, null);
        }

        TestOnlyFakeKeyStore(CountDownLatch onEnterGenerate, CountDownLatch releaseGenerate) {
            this.onEnterGenerate = onEnterGenerate;
            this.releaseGenerate = releaseGenerate;
        }

        void markInvalidated(String alias) {
            invalidated.add(alias);
        }

        @Override
        public boolean containsAlias(String alias) throws GeneralSecurityException {
            return keys.containsKey(alias) || invalidated.contains(alias);
        }

        @Override
        public void generateKey(String alias) throws GeneralSecurityException {
            int active = activeInGenerate.incrementAndGet();
            maxConcurrentInGenerate.accumulateAndGet(active, Math::max);
            try {
                if (onEnterGenerate != null) {
                    onEnterGenerate.countDown();
                }
                if (releaseGenerate != null) {
                    try {
                        releaseGenerate.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new GeneralSecurityException("interrupted");
                    }
                }
                int call = generateCalls.incrementAndGet();
                // Each call produces a distinct key so an accidental overwrite breaks cross-open.
                keys.put(alias, new SecretKeySpec(syntheticKey((byte) (0x30 + call)), "AES"));
            } finally {
                activeInGenerate.decrementAndGet();
            }
        }

        @Override
        public CredentialKeyLookup loadExistingKey(String alias) {
            if (invalidated.contains(alias)) {
                return CredentialKeyLookup.invalidated();
            }
            SecretKey key = keys.get(alias);
            return key == null ? CredentialKeyLookup.absent() : CredentialKeyLookup.available(key);
        }
    }
}
