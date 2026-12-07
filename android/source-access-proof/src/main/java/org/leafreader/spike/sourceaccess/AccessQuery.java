package org.leafreader.spike.sourceaccess;

import java.util.List;
import java.util.Objects;

/**
 * A revalidation request for one stored document reference.
 *
 * <p>Callers supply only the expected provider authority, the exact stable {@code content://}
 * document URI, the current generation, and collected observations. Deletion trust is never
 * supplied by the caller.
 *
 * @param providerAuthority expected exact provider authority
 * @param documentUri       exact stable {@code content://} URI the stored reference resolves to
 * @param generation        current revalidation generation; non-current observations are rejected
 * @param observations      evidence collected for this generation (defensively copied)
 */
public record AccessQuery(
        String providerAuthority,
        String documentUri,
        long generation,
        List<AccessObservation> observations) {

    public AccessQuery {
        if (providerAuthority == null || providerAuthority.isBlank()) {
            throw new IllegalArgumentException("providerAuthority must not be blank");
        }
        if (documentUri == null || documentUri.isBlank()) {
            throw new IllegalArgumentException("documentUri must not be blank");
        }
        if (generation < 0) {
            throw new IllegalArgumentException("generation must be >= 0");
        }
        observations = List.copyOf(Objects.requireNonNull(observations, "observations"));
    }
}
