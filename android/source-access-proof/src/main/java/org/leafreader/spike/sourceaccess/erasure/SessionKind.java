package org.leafreader.spike.sourceaccess.erasure;

/**
 * The kind of active session that may hold mutable in-flight work for a library book.
 */
public enum SessionKind {
    READER,
    TRANSLATION
}