package org.leafreader.android.core.model;

/**
 * Safe error codes exposed across the Leaf bridge. Mirrors the shared contract.
 */
public enum SafeErrorCode {
    INVALID_REQUEST,
    UNAUTHORIZED,
    NOT_FOUND,
    SOURCE_CHANGED,
    SOURCE_UNREADABLE,
    INVALID_EPUB,
    UNSUPPORTED_EPUB,
    QUOTA_EXCEEDED,
    CANCELLED,
    TIMEOUT,
    HELPER_FAILED,
    SERVICE_UNAVAILABLE
}
