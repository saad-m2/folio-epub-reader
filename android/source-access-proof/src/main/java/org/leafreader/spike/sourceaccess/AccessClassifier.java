package org.leafreader.spike.sourceaccess;

import java.util.List;
import java.util.Objects;

/**
 * Host-independent classifier for Android document availability evidence.
 *
 * <p>The public/default classifier trusts no provider to confirm permanent deletion. Only the
 * package-private {@link #forControlledTestProvider()} instance permits deletion confirmation,
 * and it is narrowly pinned to the exact synthetic authority {@link #CONTROLLED_TEST_AUTHORITY}.
 *
 * <p>Safe precedence:
 *
 * <ol>
 *   <li>The query's {@code documentUri} must be an exact stable {@code content://} URI whose
 *       authority matches {@code query.providerAuthority()} with no host normalization, case
 *       folding, trimming, or prefix matching. Misbound queries preserve the record.</li>
 *   <li>Erasure requires every observation to be a current-generation, exact-provider,
 *       exact-document, ownership-confirmed {@link EvidenceKind#AUTHORITATIVE_DELETION} on an
 *       internally trusted authority. Mixed, stale, future-generation, unbound, or unverified
 *       evidence retains.</li>
 *   <li>Otherwise permission loss wins over readable, then unavailable evidence. Contradictions
 *       keep the record and are reported as {@link DecisionReason#CONTRADICTORY_EVIDENCE}.</li>
 *   <li>Stale/future-generation, ownership-ambiguous, unknown, and missing evidence retain.</li>
 * </ol>
 */
public final class AccessClassifier {

    static final String CONTROLLED_TEST_AUTHORITY = "org.leafreader.test.controlled";

    private static final String CONTENT_SCHEME_PREFIX = "content://";

    private final String trustedAuthority;

    /** Creates the default classifier, which trusts no provider for permanent deletion. */
    public AccessClassifier() {
        this(null);
    }

    private AccessClassifier(String trustedAuthority) {
        this.trustedAuthority = trustedAuthority;
    }

    /**
     * Internal test-only classifier pinned narrowly to {@link #CONTROLLED_TEST_AUTHORITY}.
     *
     * <p>Real providers remain unable to confirm deletion even through this instance.
     */
    static AccessClassifier forControlledTestProvider() {
        return new AccessClassifier(CONTROLLED_TEST_AUTHORITY);
    }

    public AccessDecision classify(AccessQuery query) {
        Objects.requireNonNull(query, "query");
        if (!isExactBoundContentUri(query.providerAuthority(), query.documentUri())) {
            return new AccessDecision(
                    AccessState.TEMPORARILY_UNAVAILABLE,
                    DecisionReason.OWNERSHIP_AMBIGUOUS);
        }

        List<AccessObservation> observations = query.observations();
        if (observations.isEmpty()) {
            return new AccessDecision(AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.NO_EVIDENCE);
        }

        boolean allAuthoritativeDeletion = true;
        boolean hasCurrentDeletion = false;
        boolean hasCurrentReadable = false;
        boolean hasCurrentRevoked = false;
        boolean hasCurrentProviderError = false;
        boolean hasCurrentOffline = false;
        boolean hasCurrentMoved = false;
        boolean hasCurrentNullResult = false;
        boolean hasCurrentFileNotFound = false;
        boolean hasCurrentExistsFalse = false;
        boolean hasCurrentMissingRow = false;
        boolean hasCurrentUnknown = false;
        boolean hasStale = false;
        boolean hasUnbound = false;

        for (AccessObservation observation : observations) {
            boolean generationMatches = observation.generation() == query.generation();
            if (!generationMatches) {
                hasStale = true;
            }
            boolean bound = observation.ownershipConfirmed()
                    && query.providerAuthority().equals(observation.providerAuthority())
                    && query.documentUri().equals(observation.documentUri());
            if (!bound) {
                hasUnbound = true;
            }
            boolean currentAndBound = generationMatches && bound;
            if (!currentAndBound || observation.kind() != EvidenceKind.AUTHORITATIVE_DELETION) {
                allAuthoritativeDeletion = false;
            }
            if (!currentAndBound) {
                continue;
            }
            switch (observation.kind()) {
                case AUTHORITATIVE_DELETION -> hasCurrentDeletion = true;
                case READABLE -> hasCurrentReadable = true;
                case REVOKED_GRANT -> hasCurrentRevoked = true;
                case PROVIDER_EXCEPTION -> hasCurrentProviderError = true;
                case OFFLINE -> hasCurrentOffline = true;
                case MOVED -> hasCurrentMoved = true;
                case NULL_RESULT -> hasCurrentNullResult = true;
                case FILE_NOT_FOUND -> hasCurrentFileNotFound = true;
                case EXISTS_FALSE -> hasCurrentExistsFalse = true;
                case MISSING_ROW -> hasCurrentMissingRow = true;
                case UNKNOWN -> hasCurrentUnknown = true;
            }
        }

        if (allAuthoritativeDeletion) {
            if (canEstablishDeletion(query.providerAuthority())) {
                return new AccessDecision(AccessState.CONFIRMED_DELETED, DecisionReason.CONFIRMED_DELETION);
            }
            return new AccessDecision(
                    AccessState.TEMPORARILY_UNAVAILABLE,
                    DecisionReason.ABSENCE_AUTHORITY_UNVERIFIED);
        }

        boolean hasCurrentUnavailable = hasCurrentProviderError
                || hasCurrentOffline
                || hasCurrentMoved
                || hasCurrentNullResult
                || hasCurrentFileNotFound
                || hasCurrentExistsFalse
                || hasCurrentMissingRow;
        int categories = (hasCurrentReadable ? 1 : 0)
                + (hasCurrentRevoked ? 1 : 0)
                + (hasCurrentUnavailable ? 1 : 0)
                + (hasCurrentUnknown ? 1 : 0)
                + (hasCurrentDeletion ? 1 : 0);
        boolean contradictory = categories > 1 || (hasCurrentDeletion && (hasStale || hasUnbound));

        if (hasCurrentRevoked) {
            return result(AccessState.PERMISSION_LOST, contradictory, DecisionReason.PERMISSION_REVOKED);
        }
        if (hasCurrentReadable) {
            return result(AccessState.READABLE, contradictory, DecisionReason.READABLE);
        }
        if (hasCurrentUnavailable) {
            DecisionReason reason = unavailableReason(
                    hasCurrentProviderError,
                    hasCurrentOffline,
                    hasCurrentMoved,
                    hasCurrentNullResult,
                    hasCurrentFileNotFound,
                    hasCurrentExistsFalse);
            return result(AccessState.TEMPORARILY_UNAVAILABLE, contradictory, reason);
        }
        if (hasCurrentUnknown) {
            return result(
                    AccessState.TEMPORARILY_UNAVAILABLE,
                    contradictory,
                    DecisionReason.UNKNOWN_EVIDENCE);
        }
        if (hasStale) {
            return result(AccessState.TEMPORARILY_UNAVAILABLE, contradictory, DecisionReason.STALE_EVIDENCE);
        }
        if (hasUnbound) {
            return result(
                    AccessState.TEMPORARILY_UNAVAILABLE,
                    contradictory,
                    DecisionReason.OWNERSHIP_AMBIGUOUS);
        }
        return new AccessDecision(AccessState.TEMPORARILY_UNAVAILABLE, DecisionReason.UNKNOWN_EVIDENCE);
    }

    private boolean canEstablishDeletion(String providerAuthority) {
        return trustedAuthority != null && trustedAuthority.equals(providerAuthority);
    }

    private static boolean isExactBoundContentUri(String providerAuthority, String documentUri) {
        if (!isExactAuthorityToken(providerAuthority)) {
            return false;
        }
        String uriAuthority = extractExactContentAuthority(documentUri);
        return uriAuthority != null && providerAuthority.equals(uriAuthority);
    }

    private static String extractExactContentAuthority(String uri) {
        if (uri == null || !uri.startsWith(CONTENT_SCHEME_PREFIX) || containsWhitespace(uri)) {
            return null;
        }
        int authorityStart = CONTENT_SCHEME_PREFIX.length();
        int slashIndex = uri.indexOf('/', authorityStart);
        if (slashIndex <= authorityStart || slashIndex == uri.length() - 1) {
            return null;
        }
        String authority = uri.substring(authorityStart, slashIndex);
        return isExactAuthorityToken(authority) ? authority : null;
    }

    private static boolean isExactAuthorityToken(String authority) {
        if (authority == null || authority.isEmpty()) {
            return false;
        }
        for (int i = 0; i < authority.length(); i++) {
            char ch = authority.charAt(i);
            if (Character.isWhitespace(ch) || ch == '/' || ch == '?' || ch == '#' || ch == '@' || ch == ':') {
                return false;
            }
        }
        return true;
    }

    private static boolean containsWhitespace(String value) {
        for (int i = 0; i < value.length(); i++) {
            if (Character.isWhitespace(value.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    private static AccessDecision result(
            AccessState state,
            boolean contradictory,
            DecisionReason reason) {
        return new AccessDecision(
                state,
                contradictory ? DecisionReason.CONTRADICTORY_EVIDENCE : reason);
    }

    private static DecisionReason unavailableReason(
            boolean providerError,
            boolean offline,
            boolean moved,
            boolean nullResult,
            boolean fileNotFound,
            boolean existsFalse) {
        if (providerError) {
            return DecisionReason.PROVIDER_ERROR;
        }
        if (offline) {
            return DecisionReason.OFFLINE;
        }
        if (moved) {
            return DecisionReason.MOVED;
        }
        if (nullResult) {
            return DecisionReason.NULL_RESULT;
        }
        if (fileNotFound) {
            return DecisionReason.FILE_NOT_FOUND;
        }
        if (existsFalse) {
            return DecisionReason.EXISTS_FALSE;
        }
        return DecisionReason.MISSING_ROW;
    }
}
