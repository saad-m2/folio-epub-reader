package org.leafreader.spike.sourceaccess;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Executable, dependency-free JVM tests for {@link AccessClassifier}.
 *
 * <p>Run with {@code scripts/test.ps1} or the direct commands in the module README. The process
 * exits non-zero when any case fails.
 */
public final class AccessClassifierTest {

    private static final String REAL_AUTHORITY = "com.android.externalstorage.documents";
    private static final String REAL_DOCUMENT = "content://" + REAL_AUTHORITY + "/document/book-1";

    private static final String TEST_AUTHORITY = AccessClassifier.CONTROLLED_TEST_AUTHORITY;
    private static final String TEST_DOCUMENT = "content://" + TEST_AUTHORITY + "/document/book-1";
    private static final String OTHER_TEST_DOCUMENT = "content://" + TEST_AUTHORITY + "/document/book-2";
    private static final String PREFIX_TEST_DOCUMENT = "content://" + TEST_AUTHORITY + "/document/book-10";
    private static final long GENERATION = 7L;

    private static final AccessClassifier DEFAULT_CLASSIFIER = new AccessClassifier();
    private static final AccessClassifier TEST_CLASSIFIER =
            AccessClassifier.forControlledTestProvider();

    private static int passed;
    private static int failed;

    private AccessClassifierTest() {
    }

    public static void main(String[] args) {
        run("readable on real provider", AccessClassifierTest::readableOnRealProvider);
        run("default classifier trusts no provider including synthetic authority",
                AccessClassifierTest::defaultClassifierTrustsNoProvider);
        run("authoritative deletion on controlled test authority erases",
                AccessClassifierTest::deletionOnControlledTestAuthorityErases);
        run("real provider cannot confirm deletion on default or test classifier",
                AccessClassifierTest::realProviderCannotConfirmDeletion);
        run("unrecognized synthetic authority cannot confirm deletion",
                AccessClassifierTest::unrecognizedSyntheticAuthorityCannotConfirmDeletion);
        run("FileNotFoundException retains", AccessClassifierTest::fileNotFoundRetains);
        run("exists=false retains", AccessClassifierTest::existsFalseRetains);
        run("missing row retains", AccessClassifierTest::missingRowRetains);
        run("null query or open descriptor result retains",
                AccessClassifierTest::nullResultRetains);
        run("provider exception retains", AccessClassifierTest::providerExceptionRetains);
        run("offline retains", AccessClassifierTest::offlineRetains);
        run("moved retains", AccessClassifierTest::movedRetains);
        run("revoked grant retains", AccessClassifierTest::revokedGrantRetains);
        run("unknown evidence retains", AccessClassifierTest::unknownEvidenceRetains);
        run("stale readable retains", AccessClassifierTest::staleReadableRetains);
        run("stale deletion retains", AccessClassifierTest::staleDeletionRetains);
        run("future generation readable retains", AccessClassifierTest::futureReadableRetains);
        run("future generation deletion retains", AccessClassifierTest::futureDeletionRetains);
        run("generation 0 readable, deletion, and future rejection",
                AccessClassifierTest::generationZeroBehavior);
        run("deletion bound to another document retains",
                AccessClassifierTest::deletionForOtherDocumentRetains);
        run("deletion bound to another provider authority retains",
                AccessClassifierTest::deletionForOtherAuthorityRetains);
        run("deletion without confirmed ownership retains",
                AccessClassifierTest::deletionWithUnconfirmedOwnershipRetains);
        run("deletion with matching uri but unconfirmed ownership retains",
                AccessClassifierTest::deletionWithMatchingUriButUnconfirmedOwnershipRetains);
        run("misbound query authority retains", AccessClassifierTest::misboundQueryAuthorityRetains);
        run("non-content scheme and missing path retain",
                AccessClassifierTest::nonContentSchemeAndMissingPathRetain);
        run("authority userinfo and port spoofing retain",
                AccessClassifierTest::authorityUserinfoAndPortSpoofingRetain);
        run("case mismatches in authority, scheme, and document path retain",
                AccessClassifierTest::caseMismatchesRetain);
        run("space mismatches in authority and document uri retain",
                AccessClassifierTest::spaceMismatchesRetain);
        run("prefix mismatches in authority and document uri retain",
                AccessClassifierTest::prefixMismatchesRetain);
        run("contradictory readable and revoked grant resolves safely to permission lost",
                AccessClassifierTest::readableAndRevokedResolvesSafely);
        run("readable plus revoked plus deletion resolves safely to permission lost",
                AccessClassifierTest::readableRevokedDeletionResolvesSafely);
        run("readable beats deletion", AccessClassifierTest::readableBeatsDeletion);
        run("revoked grant beats deletion", AccessClassifierTest::revokedGrantBeatsDeletion);
        run("offline beats deletion", AccessClassifierTest::offlineBeatsDeletion);
        run("ambiguous and positive mixtures all retain",
                AccessClassifierTest::ambiguousAndPositiveMixturesRetain);
        run("stale readable beats deletion", AccessClassifierTest::staleReadableBeatsDeletion);
        run("empty evidence retains", AccessClassifierTest::emptyEvidenceRetains);
        run("multiple deletion signals erase", AccessClassifierTest::multipleDeletionSignalsErase);
        run("mixed deletion bindings retain", AccessClassifierTest::mixedDeletionBindingsRetain);
        run("readable plus offline is contradictory",
                AccessClassifierTest::readableAndOfflineIsContradictory);
        run("revoked plus offline is contradictory",
                AccessClassifierTest::revokedAndOfflineIsContradictory);
        run("provider error wins within unavailable evidence",
                AccessClassifierTest::providerErrorWinsWithinUnavailable);
        run("unowned readable retains", AccessClassifierTest::unownedReadableRetains);
        run("stale offline does not override readable",
                AccessClassifierTest::staleOfflineDoesNotOverrideReadable);
        run("stale revoked does not override current readable",
                AccessClassifierTest::staleRevokedDoesNotOverrideReadable);
        run("real deletion plus revoked grant retains",
                AccessClassifierTest::realDeletionWithRevokedGrantRetains);
        run("deletion plus unknown evidence retains",
                AccessClassifierTest::deletionWithUnknownRetains);
        run("deletion plus stale or future deletion retains",
                AccessClassifierTest::deletionWithNonCurrentDeletionRetains);
        run("deletion plus unowned readable retains",
                AccessClassifierTest::deletionWithUnownedReadableRetains);
        run("stale and unowned evidence retains",
                AccessClassifierTest::staleAndUnownedEvidenceRetains);
        run("readable with other-document evidence stays readable",
                AccessClassifierTest::readableWithOtherDocumentEvidenceStaysReadable);
        run("classification is order-independent",
                AccessClassifierTest::classificationIsOrderIndependent);
        run("invalid and null inputs are rejected",
                AccessClassifierTest::invalidAndNullInputsRejected);
        run("query defensively copies observations",
                AccessClassifierTest::queryDefensivelyCopiesObservations);

        System.out.println();
        System.out.printf("%d passed, %d failed%n", passed, failed);
        if (failed > 0) {
            System.exit(1);
        }
    }

    private static void readableOnRealProvider() {
        expect(classifyReal(DEFAULT_CLASSIFIER, currentReal(EvidenceKind.READABLE)),
                AccessState.READABLE, DecisionReason.READABLE);
    }

    private static void defaultClassifierTrustsNoProvider() {
        expect(classifyTest(DEFAULT_CLASSIFIER, currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);
    }

    private static void deletionOnControlledTestAuthorityErases() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.CONFIRMED_DELETED, DecisionReason.CONFIRMED_DELETION);
    }

    private static void realProviderCannotConfirmDeletion() {
        expect(classifyReal(DEFAULT_CLASSIFIER, currentReal(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);
        expect(classifyReal(TEST_CLASSIFIER, currentReal(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);
    }

    private static void unrecognizedSyntheticAuthorityCannotConfirmDeletion() {
        String otherAuthority = "org.leafreader.test.other";
        String otherUri = "content://" + otherAuthority + "/document/book-1";
        AccessDecision decision = TEST_CLASSIFIER.classify(new AccessQuery(
                otherAuthority,
                otherUri,
                GENERATION,
                List.of(AccessObservation.of(
                        EvidenceKind.AUTHORITATIVE_DELETION, otherAuthority, otherUri, GENERATION))));
        expect(decision,
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);
    }

    private static void fileNotFoundRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.FILE_NOT_FOUND)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.FILE_NOT_FOUND);
    }

    private static void existsFalseRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.EXISTS_FALSE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.EXISTS_FALSE);
    }

    private static void missingRowRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.MISSING_ROW)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.MISSING_ROW);
    }

    private static void nullResultRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.NULL_RESULT)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.NULL_RESULT);
    }

    private static void providerExceptionRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.PROVIDER_EXCEPTION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.PROVIDER_ERROR);
    }

    private static void offlineRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.OFFLINE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OFFLINE);
    }

    private static void movedRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.MOVED)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.MOVED);
    }

    private static void revokedGrantRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.REVOKED_GRANT)),
                AccessState.PERMISSION_LOST, DecisionReason.PERMISSION_REVOKED);
    }

    private static void unknownEvidenceRetains() {
        expect(classifyTest(TEST_CLASSIFIER, currentTest(EvidenceKind.UNKNOWN)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.UNKNOWN_EVIDENCE);
    }

    private static void staleReadableRetains() {
        expect(classifyTest(TEST_CLASSIFIER, staleTest(EvidenceKind.READABLE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void staleDeletionRetains() {
        expect(classifyTest(TEST_CLASSIFIER, staleTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void futureReadableRetains() {
        expect(classifyTest(TEST_CLASSIFIER, futureTest(EvidenceKind.READABLE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void futureDeletionRetains() {
        expect(classifyTest(TEST_CLASSIFIER, futureTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void generationZeroBehavior() {
        AccessObservation readableAtZero = AccessObservation.of(
                EvidenceKind.READABLE, TEST_AUTHORITY, TEST_DOCUMENT, 0L);
        AccessObservation deletionAtZero = AccessObservation.of(
                EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_DOCUMENT, 0L);
        AccessObservation deletionAtOne = AccessObservation.of(
                EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_DOCUMENT, 1L);

        expect(DEFAULT_CLASSIFIER.classify(
                        new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, 0L, List.of(readableAtZero))),
                AccessState.READABLE, DecisionReason.READABLE);
        expect(TEST_CLASSIFIER.classify(
                        new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, 0L, List.of(deletionAtZero))),
                AccessState.CONFIRMED_DELETED, DecisionReason.CONFIRMED_DELETION);
        expect(TEST_CLASSIFIER.classify(
                        new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, 0L, List.of(deletionAtOne))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void deletionForOtherDocumentRetains() {
        expect(classifyTest(TEST_CLASSIFIER, otherDocumentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void deletionForOtherAuthorityRetains() {
        AccessObservation wrongAuthority = AccessObservation.of(
                EvidenceKind.AUTHORITATIVE_DELETION, REAL_AUTHORITY, TEST_DOCUMENT, GENERATION);
        expect(classifyTest(TEST_CLASSIFIER, wrongAuthority),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void deletionWithUnconfirmedOwnershipRetains() {
        expect(classifyTest(TEST_CLASSIFIER, unowned(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void deletionWithMatchingUriButUnconfirmedOwnershipRetains() {
        AccessObservation unconfirmed = new AccessObservation(
                EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, false);
        expect(classifyTest(TEST_CLASSIFIER, unconfirmed),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void misboundQueryAuthorityRetains() {
        AccessObservation matchingObs = AccessObservation.of(
                EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, REAL_DOCUMENT, GENERATION);
        AccessDecision decision = TEST_CLASSIFIER.classify(new AccessQuery(
                TEST_AUTHORITY, REAL_DOCUMENT, GENERATION, List.of(matchingObs)));
        expect(decision, AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void nonContentSchemeAndMissingPathRetain() {
        String[] badUris = {
                "file:///storage/emulated/0/book-1.epub",
                "http://" + TEST_AUTHORITY + "/document/book-1",
                "content://" + TEST_AUTHORITY,
                "content://" + TEST_AUTHORITY + "/"
        };
        for (String uri : badUris) {
            AccessObservation obs = AccessObservation.of(
                    EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, uri, GENERATION);
            expect(TEST_CLASSIFIER.classify(
                            new AccessQuery(TEST_AUTHORITY, uri, GENERATION, List.of(obs))),
                    AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
        }
    }

    private static void authorityUserinfoAndPortSpoofingRetain() {
        String[] spoofedUris = {
                "content://" + TEST_AUTHORITY + "@evil.example/document/book-1",
                "content://evil@" + TEST_AUTHORITY + "/document/book-1",
                "content://" + TEST_AUTHORITY + ":443/document/book-1",
                "content://" + TEST_AUTHORITY + "?x=/document/book-1"
        };
        for (String uri : spoofedUris) {
            AccessObservation obs = AccessObservation.of(
                    EvidenceKind.AUTHORITATIVE_DELETION, TEST_AUTHORITY, uri, GENERATION);
            expect(TEST_CLASSIFIER.classify(
                            new AccessQuery(TEST_AUTHORITY, uri, GENERATION, List.of(obs))),
                    AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
        }
    }

    private static void caseMismatchesRetain() {
        String upperAuthority = TEST_AUTHORITY.toUpperCase(java.util.Locale.ROOT);
        String upperAuthorityUri = "content://" + upperAuthority + "/document/book-1";
        expect(TEST_CLASSIFIER.classify(new AccessQuery(
                        upperAuthority,
                        upperAuthorityUri,
                        GENERATION,
                        List.of(AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                upperAuthority,
                                upperAuthorityUri,
                                GENERATION)))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);

        expect(TEST_CLASSIFIER.classify(new AccessQuery(
                        TEST_AUTHORITY,
                        upperAuthorityUri,
                        GENERATION,
                        List.of(AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                TEST_AUTHORITY,
                                upperAuthorityUri,
                                GENERATION)))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);

        String upperSchemeUri = "CONTENT://" + TEST_AUTHORITY + "/document/book-1";
        expect(TEST_CLASSIFIER.classify(new AccessQuery(
                        TEST_AUTHORITY,
                        upperSchemeUri,
                        GENERATION,
                        List.of(AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                TEST_AUTHORITY,
                                upperSchemeUri,
                                GENERATION)))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);

        String upperPathUri = "content://" + TEST_AUTHORITY + "/document/BOOK-1";
        expect(classifyTest(TEST_CLASSIFIER,
                        AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                TEST_AUTHORITY,
                                upperPathUri,
                                GENERATION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void spaceMismatchesRetain() {
        String paddedAuthority = " " + TEST_AUTHORITY + " ";
        expect(TEST_CLASSIFIER.classify(new AccessQuery(
                        paddedAuthority,
                        TEST_DOCUMENT,
                        GENERATION,
                        List.of(AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                paddedAuthority,
                                TEST_DOCUMENT,
                                GENERATION)))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);

        String[] spacedUris = {
                " " + TEST_DOCUMENT,
                TEST_DOCUMENT + " ",
                "content://" + TEST_AUTHORITY + " /document/book-1",
                "content://" + TEST_AUTHORITY + "/document/book 1"
        };
        for (String uri : spacedUris) {
            expect(TEST_CLASSIFIER.classify(new AccessQuery(
                            TEST_AUTHORITY,
                            uri,
                            GENERATION,
                            List.of(AccessObservation.of(
                                    EvidenceKind.AUTHORITATIVE_DELETION,
                                    TEST_AUTHORITY,
                                    uri,
                                    GENERATION)))),
                    AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
        }
    }

    private static void prefixMismatchesRetain() {
        String prefixAuthority = TEST_AUTHORITY + ".extra";
        String prefixAuthorityUri = "content://" + prefixAuthority + "/document/book-1";
        expect(TEST_CLASSIFIER.classify(new AccessQuery(
                        prefixAuthority,
                        prefixAuthorityUri,
                        GENERATION,
                        List.of(AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                prefixAuthority,
                                prefixAuthorityUri,
                                GENERATION)))),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);

        expect(classifyTest(TEST_CLASSIFIER,
                        AccessObservation.of(
                                EvidenceKind.AUTHORITATIVE_DELETION,
                                TEST_AUTHORITY,
                                PREFIX_TEST_DOCUMENT,
                                GENERATION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void readableAndRevokedResolvesSafely() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        currentTest(EvidenceKind.REVOKED_GRANT)),
                AccessState.PERMISSION_LOST, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void readableRevokedDeletionResolvesSafely() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        currentTest(EvidenceKind.REVOKED_GRANT),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.PERMISSION_LOST, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void readableBeatsDeletion() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.READABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void revokedGrantBeatsDeletion() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.REVOKED_GRANT),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.PERMISSION_LOST, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void offlineBeatsDeletion() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.OFFLINE),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void ambiguousAndPositiveMixturesRetain() {
        EvidenceKind[] ambiguousKinds = {
                EvidenceKind.NULL_RESULT,
                EvidenceKind.FILE_NOT_FOUND,
                EvidenceKind.EXISTS_FALSE,
                EvidenceKind.MISSING_ROW,
                EvidenceKind.PROVIDER_EXCEPTION,
                EvidenceKind.MOVED,
                EvidenceKind.UNKNOWN
        };
        for (EvidenceKind ambiguous : ambiguousKinds) {
            expect(classifyTest(TEST_CLASSIFIER,
                            currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                            currentTest(ambiguous)),
                    AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
        }
        AccessObservation misboundAuthority = AccessObservation.of(
                EvidenceKind.AUTHORITATIVE_DELETION, REAL_AUTHORITY, TEST_DOCUMENT, GENERATION);
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        misboundAuthority),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void staleReadableBeatsDeletion() {
        expect(classifyTest(TEST_CLASSIFIER,
                        staleTest(EvidenceKind.READABLE),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void emptyEvidenceRetains() {
        AccessDecision decision = TEST_CLASSIFIER.classify(
                new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, List.of()));
        expect(decision, AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.NO_EVIDENCE);
    }

    private static void multipleDeletionSignalsErase() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.CONFIRMED_DELETED, DecisionReason.CONFIRMED_DELETION);
    }

    private static void mixedDeletionBindingsRetain() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        otherDocumentTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void readableAndOfflineIsContradictory() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        currentTest(EvidenceKind.OFFLINE)),
                AccessState.READABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void revokedAndOfflineIsContradictory() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.REVOKED_GRANT),
                        currentTest(EvidenceKind.OFFLINE)),
                AccessState.PERMISSION_LOST, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void providerErrorWinsWithinUnavailable() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.PROVIDER_EXCEPTION),
                        currentTest(EvidenceKind.OFFLINE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.PROVIDER_ERROR);
    }

    private static void unownedReadableRetains() {
        expect(classifyTest(TEST_CLASSIFIER, unowned(EvidenceKind.READABLE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.OWNERSHIP_AMBIGUOUS);
    }

    private static void staleOfflineDoesNotOverrideReadable() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        staleTest(EvidenceKind.OFFLINE)),
                AccessState.READABLE, DecisionReason.READABLE);
    }

    private static void staleRevokedDoesNotOverrideReadable() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        staleTest(EvidenceKind.REVOKED_GRANT)),
                AccessState.READABLE, DecisionReason.READABLE);
    }

    private static void realDeletionWithRevokedGrantRetains() {
        expect(classifyReal(DEFAULT_CLASSIFIER,
                        currentReal(EvidenceKind.AUTHORITATIVE_DELETION),
                        currentReal(EvidenceKind.REVOKED_GRANT)),
                AccessState.PERMISSION_LOST, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void deletionWithUnknownRetains() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        currentTest(EvidenceKind.UNKNOWN)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void deletionWithNonCurrentDeletionRetains() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        staleTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        futureTest(EvidenceKind.AUTHORITATIVE_DELETION)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void deletionWithUnownedReadableRetains() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                        unowned(EvidenceKind.READABLE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.CONTRADICTORY_EVIDENCE);
    }

    private static void staleAndUnownedEvidenceRetains() {
        expect(classifyTest(TEST_CLASSIFIER,
                        staleTest(EvidenceKind.READABLE),
                        unowned(EvidenceKind.OFFLINE)),
                AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.STALE_EVIDENCE);
    }

    private static void readableWithOtherDocumentEvidenceStaysReadable() {
        expect(classifyTest(TEST_CLASSIFIER,
                        currentTest(EvidenceKind.READABLE),
                        otherDocumentTest(EvidenceKind.OFFLINE)),
                AccessState.READABLE, DecisionReason.READABLE);
    }

    private static void classificationIsOrderIndependent() {
        assertOrderIndependent(
                currentTest(EvidenceKind.READABLE),
                currentTest(EvidenceKind.REVOKED_GRANT));
        assertOrderIndependent(
                currentTest(EvidenceKind.READABLE),
                currentTest(EvidenceKind.AUTHORITATIVE_DELETION));
        assertOrderIndependent(
                currentTest(EvidenceKind.NULL_RESULT),
                currentTest(EvidenceKind.AUTHORITATIVE_DELETION));
        assertOrderIndependent(
                currentTest(EvidenceKind.PROVIDER_EXCEPTION),
                currentTest(EvidenceKind.OFFLINE));
        assertOrderIndependent(
                currentTest(EvidenceKind.NULL_RESULT),
                currentTest(EvidenceKind.FILE_NOT_FOUND));
        assertOrderIndependent(
                currentTest(EvidenceKind.AUTHORITATIVE_DELETION),
                staleTest(EvidenceKind.AUTHORITATIVE_DELETION));
    }

    private static void assertOrderIndependent(AccessObservation first, AccessObservation second) {
        AccessDecision forward = classifyTest(TEST_CLASSIFIER, first, second);
        AccessDecision reversed = classifyTest(TEST_CLASSIFIER, second, first);
        assertEquals(forward, reversed, "order-independent decision");
    }

    private static void invalidAndNullInputsRejected() {
        expectThrows(NullPointerException.class, () -> DEFAULT_CLASSIFIER.classify(null));

        expectThrows(IllegalArgumentException.class,
                () -> new AccessQuery(null, TEST_DOCUMENT, GENERATION, List.of()));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessQuery("   ", TEST_DOCUMENT, GENERATION, List.of()));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessQuery(TEST_AUTHORITY, null, GENERATION, List.of()));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessQuery(TEST_AUTHORITY, "   ", GENERATION, List.of()));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, -1L, List.of()));
        expectThrows(NullPointerException.class,
                () -> new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, null));

        List<AccessObservation> listWithNull = new ArrayList<>();
        listWithNull.add(null);
        expectThrows(NullPointerException.class,
                () -> new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, listWithNull));

        expectThrows(NullPointerException.class,
                () -> new AccessObservation(null, TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, true));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessObservation(
                        EvidenceKind.READABLE, TEST_AUTHORITY, TEST_DOCUMENT, -1L, true));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessObservation(
                        EvidenceKind.READABLE, null, TEST_DOCUMENT, GENERATION, true));
        expectThrows(IllegalArgumentException.class,
                () -> new AccessObservation(
                        EvidenceKind.READABLE, TEST_AUTHORITY, " ", GENERATION, true));
        expectThrows(IllegalArgumentException.class,
                () -> AccessObservation.of(EvidenceKind.READABLE, " ", TEST_DOCUMENT, GENERATION));
        expectThrows(IllegalArgumentException.class,
                () -> AccessObservation.of(EvidenceKind.READABLE, TEST_AUTHORITY, null, GENERATION));

        expectThrows(NullPointerException.class,
                () -> new AccessDecision(null, DecisionReason.READABLE));
        expectThrows(NullPointerException.class,
                () -> new AccessDecision(AccessState.READABLE, null));
    }

    private static void queryDefensivelyCopiesObservations() {
        List<AccessObservation> mutable = new ArrayList<>();
        mutable.add(currentTest(EvidenceKind.READABLE));
        AccessQuery query = new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, mutable);

        mutable.clear();
        mutable.add(currentTest(EvidenceKind.AUTHORITATIVE_DELETION));

        assertEquals(1, query.observations().size(), "copied observation count");
        assertEquals(EvidenceKind.READABLE, query.observations().get(0).kind(), "copied observation");
        expect(TEST_CLASSIFIER.classify(query), AccessState.READABLE, DecisionReason.READABLE);
        expectThrows(UnsupportedOperationException.class,
                () -> query.observations().add(currentTest(EvidenceKind.OFFLINE)));
    }

    private static AccessDecision classifyReal(
            AccessClassifier classifier,
            AccessObservation... observations) {
        return classifier.classify(
                new AccessQuery(REAL_AUTHORITY, REAL_DOCUMENT, GENERATION, List.of(observations)));
    }

    private static AccessDecision classifyTest(
            AccessClassifier classifier,
            AccessObservation... observations) {
        return classifier.classify(
                new AccessQuery(TEST_AUTHORITY, TEST_DOCUMENT, GENERATION, List.of(observations)));
    }

    private static AccessObservation currentReal(EvidenceKind kind) {
        return AccessObservation.of(kind, REAL_AUTHORITY, REAL_DOCUMENT, GENERATION);
    }

    private static AccessObservation currentTest(EvidenceKind kind) {
        return AccessObservation.of(kind, TEST_AUTHORITY, TEST_DOCUMENT, GENERATION);
    }

    private static AccessObservation staleTest(EvidenceKind kind) {
        return AccessObservation.of(kind, TEST_AUTHORITY, TEST_DOCUMENT, GENERATION - 1);
    }

    private static AccessObservation futureTest(EvidenceKind kind) {
        return AccessObservation.of(kind, TEST_AUTHORITY, TEST_DOCUMENT, GENERATION + 1);
    }

    private static AccessObservation otherDocumentTest(EvidenceKind kind) {
        return AccessObservation.of(kind, TEST_AUTHORITY, OTHER_TEST_DOCUMENT, GENERATION);
    }

    private static AccessObservation unowned(EvidenceKind kind) {
        return AccessObservation.unowned(kind, GENERATION);
    }

    private static void expect(
            AccessDecision decision,
            AccessState state,
            DecisionReason reason) {
        assertEquals(state, decision.state(), "state");
        assertEquals(reason, decision.reason(), "reason");
        assertEquals(state == AccessState.CONFIRMED_DELETED,
                decision.eraseRecordAndProgress(), "eraseRecordAndProgress");
        assertEquals(state != AccessState.CONFIRMED_DELETED,
                decision.preserveRecord(), "preserveRecord");
        assertEquals(state == AccessState.READABLE, decision.canOpen(), "canOpen");
        assertEquals(state == AccessState.PERMISSION_LOST,
                decision.requiresUserReauthorization(), "requiresUserReauthorization");
    }

    private static void expectThrows(Class<? extends Throwable> expectedType, Runnable action) {
        try {
            action.run();
        } catch (Throwable thrown) {
            if (expectedType.isInstance(thrown)) {
                return;
            }
            throw new AssertionError(
                    "expected " + expectedType.getSimpleName() + " but caught " + thrown, thrown);
        }
        throw new AssertionError("expected " + expectedType.getSimpleName() + " but nothing was thrown");
    }

    private static void assertEquals(Object expected, Object actual, String label) {
        if (!Objects.equals(expected, actual)) {
            throw new AssertionError(label + ": expected " + expected + " but was " + actual);
        }
    }

    private static void run(String name, Runnable test) {
        try {
            test.run();
            passed++;
            System.out.println("PASS " + name);
        } catch (AssertionError error) {
            failed++;
            System.out.println("FAIL " + name + " - " + error.getMessage());
        } catch (RuntimeException error) {
            failed++;
            System.out.println("ERROR " + name + " - " + error);
        }
    }
}
