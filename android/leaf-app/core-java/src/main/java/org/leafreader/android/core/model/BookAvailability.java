package org.leafreader.android.core.model;

/**
 * Availability state for a library book record.
 */
public enum BookAvailability {
    READABLE,
    PERMISSION_LOST,
    TEMPORARILY_UNAVAILABLE,
    RESTORED_NEEDS_RELINK
}
