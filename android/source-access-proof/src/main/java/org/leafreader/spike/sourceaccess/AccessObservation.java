package org.leafreader.spike.sourceaccess;

import java.util.Objects;

/**
 * One piece of evidence observed while revalidating a document reference.
 *
 * <p>{@code providerAuthority}, {@code documentUri}, and {@code ownershipConfirmed} bind the
 * observation to the exact provider and stable {@code content://} URI. {@code generation} ties it
 * to a revalidation run; evidence from any non-current generation (past or future) is treated as
 * stale and must not cause erasure.
 */
public record AccessObservation(
        EvidenceKind kind,
        String providerAuthority,
        String documentUri,
        long generation,
        boolean ownershipConfirmed) {

    public AccessObservation {
        Objects.requireNonNull(kind, "kind");
        if (generation < 0) {
            throw new IllegalArgumentException("generation must be >= 0");
        }
        if (ownershipConfirmed && (providerAuthority == null || providerAuthority.isBlank())) {
            throw new IllegalArgumentException(
                    "providerAuthority is required when ownership is confirmed");
        }
        if (ownershipConfirmed && (documentUri == null || documentUri.isBlank())) {
            throw new IllegalArgumentException(
                    "documentUri is required when ownership is confirmed");
        }
    }

    /** A fresh, ownership-confirmed observation bound to exact provider authority and URI. */
    public static AccessObservation of(
            EvidenceKind kind,
            String providerAuthority,
            String documentUri,
            long generation) {
        if (providerAuthority == null || providerAuthority.isBlank()) {
            throw new IllegalArgumentException("providerAuthority must not be blank");
        }
        if (documentUri == null || documentUri.isBlank()) {
            throw new IllegalArgumentException("documentUri must not be blank");
        }
        return new AccessObservation(kind, providerAuthority, documentUri, generation, true);
    }

    /** Evidence whose ownership could not be confirmed. It can never establish deletion. */
    public static AccessObservation unowned(EvidenceKind kind, long generation) {
        return new AccessObservation(kind, null, null, generation, false);
    }
}
