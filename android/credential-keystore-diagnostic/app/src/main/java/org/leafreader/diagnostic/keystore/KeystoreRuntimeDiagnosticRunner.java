package org.leafreader.diagnostic.keystore;

import android.os.Build;
import android.security.keystore.KeyInfo;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.ProviderException;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.spec.InvalidKeySpecException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.SecretKeySpec;
import org.leafreader.credential.crypto.CredentialBinding;
import org.leafreader.credential.crypto.CredentialCipher;
import org.leafreader.credential.crypto.CredentialEnvelope;
import org.leafreader.credential.crypto.CredentialFailureCode;
import org.leafreader.credential.crypto.CredentialKeyLookup;
import org.leafreader.credential.crypto.CredentialOpenResult;
import org.leafreader.credential.crypto.CredentialProvisioningGate;
import org.leafreader.credential.crypto.CredentialPurpose;
import org.leafreader.credential.crypto.CredentialSealResult;
import org.leafreader.credential.keystore.AndroidKeystoreCredentialKeyResolver;

/**
 * Disposable runtime diagnostic exercising the read-only A14 {@link CredentialCipher} and
 * {@link AndroidKeystoreCredentialKeyResolver} against the device's {@code AndroidKeyStore}.
 *
 * <p>Uses only app-owned synthetic aliases and fixed toy in-memory values. Never logs, never
 * persists to disk, never exports key material, and deletes only the exact temporary alias
 * generated for the current run.</p>
 */
final class KeystoreRuntimeDiagnosticRunner {
    private static final String ALIAS_PREFIX = "leaf.diag.a14.";
    private static final int ALIAS_RANDOM_BYTES = 8;
    private static final List<String> EXPECTED_CHECKS = List.of(
            "unused_alias_default_seal_open",
            "explicit_initial_provisioning",
            "existing_key_update_roundtrip",
            "mismatched_binding_rejected",
            "second_resolver_same_alias_read",
            "native_keystore_metadata_non_exportable",
            "exact_alias_cleanup");

    private static final String TOY_INITIAL_VALUE = "leaf-diag-toy-initial-value-01";
    private static final String TOY_UPDATED_VALUE = "leaf-diag-toy-updated-value-02";

    private static final CredentialBinding PRIMARY_BINDING =
            new CredentialBinding("synthetic-provider", "synthetic-account-1",
                    CredentialPurpose.API_KEY);
    private static final CredentialBinding MISMATCH_ACCOUNT_BINDING =
            new CredentialBinding("synthetic-provider", "synthetic-account-2",
                    CredentialPurpose.API_KEY);
    private static final CredentialBinding MISMATCH_PURPOSE_BINDING =
            new CredentialBinding("synthetic-provider", "synthetic-account-1",
                    CredentialPurpose.API_SECRET);
    private static final CredentialBinding MISMATCH_PROVIDER_BINDING =
            new CredentialBinding("synthetic-other", "synthetic-account-1",
                    CredentialPurpose.API_KEY);

    private final SecureRandom secureRandom = new SecureRandom();
    private final Object aliasStateLock = new Object();
    private String activeRunAlias;

    static final class CheckLine {
        final String id;
        final boolean passed;
        final String detail;

        CheckLine(String id, boolean passed, String detail) {
            this.id = id;
            this.passed = passed;
            this.detail = detail;
        }

        String format() {
            return (passed ? "PASS " : "FAIL ") + id + ": " + detail;
        }
    }

    static final class RunReport {
        final int apiLevel;
        final List<CheckLine> checks;
        final int passedCount;

        RunReport(int apiLevel, List<CheckLine> checks) {
            this.apiLevel = apiLevel;
            List<CheckLine> reportedChecks = new ArrayList<>(checks);
            int count = 0;
            for (String id : EXPECTED_CHECKS) {
                int matches = 0;
                boolean passed = false;
                for (CheckLine line : checks) {
                    if (id.equals(line.id)) {
                        matches++;
                        passed = line.passed;
                    }
                }
                if (matches == 0) {
                    reportedChecks.add(new CheckLine(id, false, "not executed"));
                } else if (matches == 1 && passed) {
                    count++;
                }
            }
            this.checks = List.copyOf(reportedChecks);
            this.passedCount = count;
        }

        boolean allPassed() {
            return passedCount == EXPECTED_CHECKS.size() && checks.size() == EXPECTED_CHECKS.size();
        }

        String summaryLine() {
            return "STATUS: " + (allPassed() ? "PASS" : "FAIL")
                    + " (" + passedCount + "/" + EXPECTED_CHECKS.size() + ", API " + apiLevel + ")";
        }

        String formattedBody() {
            StringBuilder sb = new StringBuilder();
            sb.append("Android API: ").append(apiLevel).append('\n');
            sb.append("Scope: disposable A14 AndroidKeyStore runtime check\n");
            sb.append("Data: synthetic in-memory toy values only (no persistence)\n\n");
            for (int i = 0; i < checks.size(); i++) {
                sb.append(i + 1).append(". ").append(checks.get(i).format()).append('\n');
            }
            return sb.toString();
        }
    }

    /**
     * Executes all A14 AndroidKeyStore runtime diagnostic checks under a fresh synthetic alias and
     * cleans up only that exact alias in {@code finally}.
     */
    RunReport runAll() {
        List<CheckLine> checks = new ArrayList<>();
        KeyStore keyStore;
        try {
            keyStore = openAndroidKeyStore();
        } catch (GeneralSecurityException | IOException e) {
            checks.add(new CheckLine("keystore_init", false, "AndroidKeyStore unavailable"));
            return new RunReport(Build.VERSION.SDK_INT, checks);
        }

        String runAlias = allocateUnusedSyntheticAlias(keyStore);
        if (runAlias == null) {
            checks.add(new CheckLine("alias_allocation", false,
                    "unable to allocate unused synthetic run alias"));
            return new RunReport(Build.VERSION.SDK_INT, checks);
        }

        synchronized (aliasStateLock) {
            activeRunAlias = runAlias;
        }

        AndroidKeystoreCredentialKeyResolver resolver1 = null;
        AndroidKeystoreCredentialKeyResolver resolver2 = null;
        byte[] initialEnvelope = null;
        byte[] updatedEnvelope = null;

        try {
            resolver1 = new AndroidKeystoreCredentialKeyResolver(runAlias);
            CredentialCipher cipher1 = new CredentialCipher(resolver1);

            // 1. Default seal/open with unused alias fails without key generation
            checks.add(checkUnusedAliasFailsWithoutKeyGen(keyStore, runAlias, cipher1));

            // 2. Explicit initial provisioning + roundtrip
            ProvisioningOutcome provisioning =
                    checkExplicitInitialProvisioning(keyStore, runAlias, cipher1);
            checks.add(provisioning.line);
            initialEnvelope = provisioning.envelope;

            // 3. Existing-key update / roundtrip
            UpdateOutcome update = checkExistingKeyUpdateRoundtrip(cipher1, initialEnvelope);
            checks.add(update.line);
            updatedEnvelope = update.envelope;

            // 4. Mismatched credential binding rejects without revealing text
            checks.add(checkMismatchedBindingsRejected(cipher1, updatedEnvelope));

            // 5. Second resolver / same alias can read
            try {
                resolver2 = new AndroidKeystoreCredentialKeyResolver(runAlias);
            } catch (KeyStoreException e) {
                checks.add(new CheckLine("second_resolver_same_alias_read", false,
                        "second resolver construction failed"));
            }
            if (resolver2 != null) {
                checks.add(checkSecondResolverReads(resolver2, initialEnvelope, updatedEnvelope));
                // 6. Optional native proof: AndroidKeyStore metadata & non-exportability via API
                checks.add(checkNativeKeystoreMetadataAndNonExportable(resolver2));
            } else {
                checks.add(new CheckLine("native_keystore_metadata_non_exportable", false,
                        "skipped due to second resolver init failure"));
            }
        } catch (KeyStoreException | RuntimeException e) {
            checks.add(new CheckLine("diagnostic_runner", false, "diagnostic execution failed"));
        } finally {
            if (initialEnvelope != null) {
                Arrays.fill(initialEnvelope, (byte) 0);
            }
            if (updatedEnvelope != null) {
                Arrays.fill(updatedEnvelope, (byte) 0);
            }
            // 7. Cleanup only the exact temporary test alias generated for this run
            checks.add(cleanupExactAlias(keyStore, runAlias, resolver2 != null ? resolver2 : resolver1));
        }

        return new RunReport(Build.VERSION.SDK_INT, checks);
    }

    /**
     * Deletes only the exact temporary alias tracked for the most recent run, if it still exists.
     * Never enumerates or deletes any other alias.
     */
    String cleanupTrackedAliasOnly() {
        String alias;
        synchronized (aliasStateLock) {
            alias = activeRunAlias;
        }
        if (alias == null) {
            return "CLEANUP: NO_ACTIVE_ALIAS (already cleaned or no run executed)";
        }
        try {
            KeyStore keyStore = openAndroidKeyStore();
            boolean existedBefore = keyStore.containsAlias(alias);
            if (existedBefore) {
                keyStore.deleteEntry(alias);
            }
            boolean existsAfter = keyStore.containsAlias(alias);
            if (!existsAfter) {
                synchronized (aliasStateLock) {
                    if (alias.equals(activeRunAlias)) {
                        activeRunAlias = null;
                    }
                }
                return existedBefore
                        ? "CLEANUP: PASS (exact tracked alias deleted; post-check ABSENT)"
                        : "CLEANUP: PASS (exact tracked alias already ABSENT)";
            }
            return "CLEANUP: FAIL (exact tracked alias still present after deleteEntry)";
        } catch (GeneralSecurityException | IOException | ProviderException e) {
            return "CLEANUP: FAIL (AndroidKeyStore error during exact alias delete)";
        }
    }

    private CheckLine checkUnusedAliasFailsWithoutKeyGen(
            KeyStore keyStore, String runAlias, CredentialCipher cipher) {
        byte[] toy = toyInitialBytes();
        byte[] dummyEnvelope = createSyntacticallyValidEnvelope();
        try {
            boolean absentBefore = !keyStore.containsAlias(runAlias);
            CredentialSealResult sealRes = cipher.seal(PRIMARY_BINDING, toy);
            CredentialOpenResult openRes = cipher.open(PRIMARY_BINDING, dummyEnvelope);
            CredentialSealResult deniedInit = cipher.sealInitialRecord(
                    PRIMARY_BINDING,
                    toy,
                    () -> CredentialProvisioningGate.Decision.DENY_PRIOR_ENVELOPES_EXIST);
            boolean absentAfter = !keyStore.containsAlias(runAlias);

            boolean ok = absentBefore
                    && !sealRes.isSuccess()
                    && sealRes.failure() == CredentialFailureCode.KEY_ABSENT
                    && !openRes.isSuccess()
                    && openRes.failure() == CredentialFailureCode.KEY_ABSENT
                    && !deniedInit.isSuccess()
                    && deniedInit.failure() == CredentialFailureCode.KEY_PROVISIONING_DENIED
                    && absentAfter;

            String detail = "seal=" + codeName(sealRes.failure())
                    + ", open=" + codeName(openRes.failure())
                    + ", denied_gate=" + codeName(deniedInit.failure())
                    + ", alias_absent_after=" + absentAfter;
            return new CheckLine("unused_alias_default_seal_open", ok, detail);
        } catch (KeyStoreException | ProviderException e) {
            return new CheckLine("unused_alias_default_seal_open", false,
                    "keystore check threw error");
        } finally {
            Arrays.fill(toy, (byte) 0);
            Arrays.fill(dummyEnvelope, (byte) 0);
        }
    }

    private static final class ProvisioningOutcome {
        final CheckLine line;
        final byte[] envelope;

        ProvisioningOutcome(CheckLine line, byte[] envelope) {
            this.line = line;
            this.envelope = envelope;
        }
    }

    private ProvisioningOutcome checkExplicitInitialProvisioning(
            KeyStore keyStore, String runAlias, CredentialCipher cipher) {
        byte[] toy = toyInitialBytes();
        byte[] recovered = null;
        CredentialOpenResult openRes = null;
        try {
            CredentialSealResult sealRes = cipher.sealInitialRecord(
                    PRIMARY_BINDING,
                    toy,
                    () -> CredentialProvisioningGate.Decision.ALLOW_NO_PRIOR_ENVELOPES);
            if (!sealRes.isSuccess()) {
                return new ProvisioningOutcome(
                        new CheckLine("explicit_initial_provisioning", false,
                                "sealInitialRecord=" + codeName(sealRes.failure())),
                        null);
            }
            byte[] envelope = sealRes.envelope();
            boolean aliasPresent = keyStore.containsAlias(runAlias);
            openRes = cipher.open(PRIMARY_BINDING, envelope);
            if (!openRes.isSuccess()) {
                return new ProvisioningOutcome(
                        new CheckLine("explicit_initial_provisioning", false,
                                "open=" + codeName(openRes.failure())
                                        + ", alias_present=" + aliasPresent),
                        envelope);
            }
            recovered = openRes.plaintext();
            boolean matches = MessageDigest.isEqual(toy, recovered);
            openRes.wipe();
            boolean wipedClosed = isWipedClosed(openRes);

            boolean ok = aliasPresent && matches && wipedClosed;
            String detail = "sealed=true, alias_present=" + aliasPresent
                    + ", roundtrip_match=" + matches + ", wiped_closed=" + wipedClosed;
            return new ProvisioningOutcome(
                    new CheckLine("explicit_initial_provisioning", ok, detail),
                    envelope);
        } catch (KeyStoreException | ProviderException e) {
            return new ProvisioningOutcome(
                    new CheckLine("explicit_initial_provisioning", false,
                            "keystore check threw error"),
                    null);
        } finally {
            Arrays.fill(toy, (byte) 0);
            if (recovered != null) {
                Arrays.fill(recovered, (byte) 0);
            }
            if (openRes != null) {
                openRes.wipe();
            }
        }
    }

    private static final class UpdateOutcome {
        final CheckLine line;
        final byte[] envelope;

        UpdateOutcome(CheckLine line, byte[] envelope) {
            this.line = line;
            this.envelope = envelope;
        }
    }

    private UpdateOutcome checkExistingKeyUpdateRoundtrip(
            CredentialCipher cipher, byte[] initialEnvelope) {
        if (initialEnvelope == null) {
            return new UpdateOutcome(
                    new CheckLine("existing_key_update_roundtrip", false,
                            "skipped because initial provisioning failed"),
                    null);
        }
        byte[] toyInitial = toyInitialBytes();
        byte[] toyUpdated = toyUpdatedBytes();
        byte[] recovered = null;
        CredentialOpenResult openRes = null;
        try {
            CredentialSealResult sealRes = cipher.seal(PRIMARY_BINDING, toyUpdated);
            if (!sealRes.isSuccess()) {
                return new UpdateOutcome(
                        new CheckLine("existing_key_update_roundtrip", false,
                                "seal=" + codeName(sealRes.failure())),
                        null);
            }
            byte[] updatedEnvelope = sealRes.envelope();
            boolean distinctNonce = hasDistinctNonce(initialEnvelope, updatedEnvelope);
            openRes = cipher.open(PRIMARY_BINDING, updatedEnvelope);
            if (!openRes.isSuccess()) {
                return new UpdateOutcome(
                        new CheckLine("existing_key_update_roundtrip", false,
                                "open=" + codeName(openRes.failure())),
                        updatedEnvelope);
            }
            recovered = openRes.plaintext();
            boolean matchesUpdated = MessageDigest.isEqual(toyUpdated, recovered);
            boolean differsInitial = !MessageDigest.isEqual(toyInitial, recovered);
            openRes.wipe();

            boolean ok = distinctNonce && matchesUpdated && differsInitial;
            String detail = "seal_existing=true, fresh_nonce=" + distinctNonce
                    + ", updated_match=" + matchesUpdated;
            return new UpdateOutcome(
                    new CheckLine("existing_key_update_roundtrip", ok, detail),
                    updatedEnvelope);
        } finally {
            Arrays.fill(toyInitial, (byte) 0);
            Arrays.fill(toyUpdated, (byte) 0);
            if (recovered != null) {
                Arrays.fill(recovered, (byte) 0);
            }
            if (openRes != null) {
                openRes.wipe();
            }
        }
    }

    private CheckLine checkMismatchedBindingsRejected(
            CredentialCipher cipher, byte[] updatedEnvelope) {
        if (updatedEnvelope == null) {
            return new CheckLine("mismatched_binding_rejected", false,
                    "skipped because updated envelope unavailable");
        }
        CredentialOpenResult badAccount = cipher.open(MISMATCH_ACCOUNT_BINDING, updatedEnvelope);
        CredentialOpenResult badPurpose = cipher.open(MISMATCH_PURPOSE_BINDING, updatedEnvelope);
        CredentialOpenResult badProvider = cipher.open(MISMATCH_PROVIDER_BINDING, updatedEnvelope);

        boolean accountRejected = isAuthFailedWithoutLeak(badAccount);
        boolean purposeRejected = isAuthFailedWithoutLeak(badPurpose);
        boolean providerRejected = isAuthFailedWithoutLeak(badProvider);

        boolean ok = accountRejected && purposeRejected && providerRejected;
        String detail = "account=" + codeName(badAccount.failure())
                + ", purpose=" + codeName(badPurpose.failure())
                + ", provider=" + codeName(badProvider.failure())
                + ", no_text_revealed=" + ok;
        return new CheckLine("mismatched_binding_rejected", ok, detail);
    }

    private CheckLine checkSecondResolverReads(
            AndroidKeystoreCredentialKeyResolver resolver2,
            byte[] initialEnvelope,
            byte[] updatedEnvelope) {
        if (initialEnvelope == null || updatedEnvelope == null) {
            return new CheckLine("second_resolver_same_alias_read", false,
                    "skipped because prior envelopes unavailable");
        }
        CredentialCipher cipher2 = new CredentialCipher(resolver2);
        byte[] toyInitial = toyInitialBytes();
        byte[] toyUpdated = toyUpdatedBytes();
        byte[] plain1 = null;
        byte[] plain2 = null;
        CredentialOpenResult res1 = null;
        CredentialOpenResult res2 = null;
        try {
            res1 = cipher2.open(PRIMARY_BINDING, initialEnvelope);
            res2 = cipher2.open(PRIMARY_BINDING, updatedEnvelope);
            if (!res1.isSuccess() || !res2.isSuccess()) {
                return new CheckLine("second_resolver_same_alias_read", false,
                        "open_initial=" + (res1.isSuccess() ? "OK" : codeName(res1.failure()))
                                + ", open_updated=" + (res2.isSuccess() ? "OK" : codeName(res2.failure())));
            }
            plain1 = res1.plaintext();
            plain2 = res2.plaintext();
            boolean match1 = MessageDigest.isEqual(toyInitial, plain1);
            boolean match2 = MessageDigest.isEqual(toyUpdated, plain2);
            res1.wipe();
            res2.wipe();

            boolean ok = match1 && match2;
            String detail = "open_initial_match=" + match1 + ", open_updated_match=" + match2;
            return new CheckLine("second_resolver_same_alias_read", ok, detail);
        } finally {
            Arrays.fill(toyInitial, (byte) 0);
            Arrays.fill(toyUpdated, (byte) 0);
            if (plain1 != null) {
                Arrays.fill(plain1, (byte) 0);
            }
            if (plain2 != null) {
                Arrays.fill(plain2, (byte) 0);
            }
            if (res1 != null) {
                res1.wipe();
            }
            if (res2 != null) {
                res2.wipe();
            }
        }
    }

    private CheckLine checkNativeKeystoreMetadataAndNonExportable(
            AndroidKeystoreCredentialKeyResolver resolver) {
        CredentialKeyLookup lookup = resolver.resolveExisting(PRIMARY_BINDING);
        if (lookup.status() != CredentialKeyLookup.Status.AVAILABLE) {
            return new CheckLine("native_keystore_metadata_non_exportable", false,
                    "resolveExisting=" + lookup.status().name());
        }
        SecretKey key = lookup.key();
        try {
            SecretKeyFactory factory = SecretKeyFactory.getInstance(
                    key.getAlgorithm(),
                    AndroidKeystoreCredentialKeyResolver.ANDROID_KEYSTORE);
            KeyInfo info = (KeyInfo) factory.getKeySpec(key, KeyInfo.class);

            int keySize = info.getKeySize();
            int expectedPurposes = KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT;
            boolean purposesOk = (info.getPurposes() & expectedPurposes) == expectedPurposes;
            boolean gcmOk = containsToken(info.getBlockModes(), KeyProperties.BLOCK_MODE_GCM);
            boolean noPaddingOk = containsToken(
                    info.getEncryptionPaddings(), KeyProperties.ENCRYPTION_PADDING_NONE);
            boolean originGenerated = info.getOrigin() == KeyProperties.ORIGIN_GENERATED;
            boolean authNotRequired = !info.isUserAuthenticationRequired();
            String securityLevel = formatSecurityLevel(info.getSecurityLevel());

            boolean rawExportRejected = false;
            try {
                factory.getKeySpec(key, SecretKeySpec.class);
            } catch (InvalidKeySpecException expected) {
                rawExportRejected = true;
            }

            boolean ok = keySize == AndroidKeystoreCredentialKeyResolver.KEY_SIZE_BITS
                    && purposesOk
                    && gcmOk
                    && noPaddingOk
                    && originGenerated
                    && authNotRequired
                    && rawExportRejected;

            String detail = "bits=" + keySize
                    + ", origin=" + (originGenerated ? "GENERATED" : "OTHER")
                    + ", gcm=" + gcmOk
                    + ", no_pad=" + noPaddingOk
                    + ", auth_req=" + info.isUserAuthenticationRequired()
                    + ", sec_level=" + securityLevel
                    + ", export_rejected=" + rawExportRejected;
            return new CheckLine("native_keystore_metadata_non_exportable", ok, detail);
        } catch (GeneralSecurityException | ProviderException | ClassCastException e) {
            return new CheckLine("native_keystore_metadata_non_exportable", false,
                    "KeyInfo inspection failed");
        }
    }

    private CheckLine cleanupExactAlias(
            KeyStore keyStore,
            String runAlias,
            AndroidKeystoreCredentialKeyResolver resolverForPostCheck) {
        try {
            boolean existedBefore = keyStore.containsAlias(runAlias);
            if (existedBefore) {
                keyStore.deleteEntry(runAlias);
            }
            boolean absentAfter = !keyStore.containsAlias(runAlias);
            boolean resolverReportsAbsent = true;
            if (resolverForPostCheck != null) {
                resolverReportsAbsent = resolverForPostCheck.resolveExisting(PRIMARY_BINDING).status()
                        == CredentialKeyLookup.Status.ABSENT;
            }
            if (absentAfter) {
                synchronized (aliasStateLock) {
                    if (runAlias.equals(activeRunAlias)) {
                        activeRunAlias = null;
                    }
                }
            }
            boolean ok = absentAfter && resolverReportsAbsent;
            String detail = "deleted_exact_alias=" + existedBefore
                    + ", post_absent=" + absentAfter
                    + ", resolver_absent=" + resolverReportsAbsent;
            return new CheckLine("exact_alias_cleanup", ok, detail);
        } catch (KeyStoreException | RuntimeException e) {
            return new CheckLine("exact_alias_cleanup", false,
                    "deleteEntry failed for exact run alias");
        }
    }

    private String allocateUnusedSyntheticAlias(KeyStore keyStore) {
        for (int attempt = 0; attempt < 4; attempt++) {
            String candidate = ALIAS_PREFIX + randomHex(ALIAS_RANDOM_BYTES);
            try {
                if (!keyStore.containsAlias(candidate)) {
                    return candidate;
                }
            } catch (KeyStoreException | ProviderException e) {
                return null;
            }
        }
        return null;
    }

    private String randomHex(int byteCount) {
        byte[] bytes = new byte[byteCount];
        secureRandom.nextBytes(bytes);
        char[] hex = new char[byteCount * 2];
        final char[] alphabet = "0123456789abcdef".toCharArray();
        for (int i = 0; i < byteCount; i++) {
            int v = bytes[i] & 0xFF;
            hex[i * 2] = alphabet[v >>> 4];
            hex[i * 2 + 1] = alphabet[v & 0x0F];
        }
        return new String(hex);
    }

    private static KeyStore openAndroidKeyStore()
            throws KeyStoreException, CertificateException, IOException, NoSuchAlgorithmException {
        KeyStore store = KeyStore.getInstance(AndroidKeystoreCredentialKeyResolver.ANDROID_KEYSTORE);
        store.load(null);
        return store;
    }

    private static byte[] toyInitialBytes() {
        return TOY_INITIAL_VALUE.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] toyUpdatedBytes() {
        return TOY_UPDATED_VALUE.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] createSyntacticallyValidEnvelope() {
        byte[] iv = new byte[CredentialEnvelope.IV_LENGTH_BYTES];
        byte[] ct = new byte[CredentialEnvelope.AUTH_TAG_LENGTH_BYTES + 1];
        return new CredentialEnvelope(iv, ct).encode();
    }

    private static boolean hasDistinctNonce(byte[] envA, byte[] envB) {
        CredentialEnvelope.ParseResult pA = CredentialEnvelope.parse(envA);
        CredentialEnvelope.ParseResult pB = CredentialEnvelope.parse(envB);
        if (!pA.isSuccess() || !pB.isSuccess()) {
            return false;
        }
        return !Arrays.equals(pA.envelope().iv(), pB.envelope().iv());
    }

    private static boolean isWipedClosed(CredentialOpenResult result) {
        try {
            byte[] leaked = result.plaintext();
            Arrays.fill(leaked, (byte) 0);
            return false;
        } catch (IllegalStateException expected) {
            return true;
        }
    }

    private static boolean isAuthFailedWithoutLeak(CredentialOpenResult result) {
        if (result.isSuccess() || result.failure() != CredentialFailureCode.AUTHENTICATION_FAILED) {
            return false;
        }
        boolean plaintextBlocked;
        try {
            byte[] leaked = result.plaintext();
            Arrays.fill(leaked, (byte) 0);
            plaintextBlocked = false;
        } catch (IllegalStateException expected) {
            plaintextBlocked = true;
        }
        String rendered = result.toString();
        boolean noLeak = rendered != null
                && !rendered.contains(TOY_INITIAL_VALUE)
                && !rendered.contains(TOY_UPDATED_VALUE)
                && !rendered.contains("synthetic-");
        return plaintextBlocked && noLeak;
    }

    private static boolean containsToken(String[] values, String expected) {
        if (values == null) {
            return false;
        }
        for (String value : values) {
            if (expected.equals(value)) {
                return true;
            }
        }
        return false;
    }

    private static String formatSecurityLevel(int level) {
        switch (level) {
            case KeyProperties.SECURITY_LEVEL_TRUSTED_ENVIRONMENT:
                return "TRUSTED_ENVIRONMENT";
            case KeyProperties.SECURITY_LEVEL_STRONGBOX:
                return "STRONGBOX";
            case KeyProperties.SECURITY_LEVEL_SOFTWARE:
                return "SOFTWARE";
            case KeyProperties.SECURITY_LEVEL_UNKNOWN_SECURE:
                return "UNKNOWN_SECURE";
            case KeyProperties.SECURITY_LEVEL_UNKNOWN:
            default:
                return "UNKNOWN";
        }
    }

    private static String codeName(CredentialFailureCode code) {
        return code == null ? "NONE" : code.name();
    }
}
