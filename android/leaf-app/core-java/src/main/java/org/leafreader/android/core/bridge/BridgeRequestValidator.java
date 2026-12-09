package org.leafreader.android.core.bridge;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Strict request/origin validator for the Leaf Android bridge.
 */
public final class BridgeRequestValidator {

    private static final Pattern UUID_PATTERN = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern FONT_ID_PATTERN = Pattern.compile("^[A-Za-z0-9_-]{1,100}$");
    private static final Pattern FONT_FAMILY_PATTERN = Pattern.compile("^[A-Za-z0-9 ]{1,100}$");

    private BridgeRequestValidator() {
    }

    public static boolean isTrustedOrigin(String originUrl) {
        if (originUrl == null || originUrl.isEmpty()) {
            return false;
        }
        final URI uri;
        try {
            uri = new URI(originUrl);
        } catch (URISyntaxException e) {
            return false;
        }
        if (!"https".equals(uri.getScheme())) {
            return false;
        }
        if (!"localhost".equals(uri.getHost())) {
            return false;
        }
        // Reject explicit port, userinfo, path, query, fragment, or any spoof.
        if (uri.getPort() != -1) {
            return false;
        }
        if (uri.getRawUserInfo() != null) {
            return false;
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return false;
        }
        if (uri.getRawQuery() != null) {
            return false;
        }
        if (uri.getRawFragment() != null) {
            return false;
        }
        // Canonical exact form only.
        return "https://localhost".equals(originUrl) || "https://localhost/".equals(originUrl);
    }

    public static boolean isValidUuid(String value) {
        if (value == null) {
            return false;
        }
        return UUID_PATTERN.matcher(value).matches();
    }

    public static boolean isValidSha256(String value) {
        if (value == null) {
            return false;
        }
        return SHA256_PATTERN.matcher(value).matches();
    }

    public static boolean containsForbiddenKeyName(String key) {
        if (key == null) {
            return false;
        }
        String normalized = key.toLowerCase(Locale.ROOT);
        return "selectiontext".equals(normalized) || "translationtext".equals(normalized);
    }

    /**
     * Returns true when the JSON text contains a forbidden key (selectionText/translationText)
     * at any nesting level, case-insensitively. Malformed JSON is treated conservatively as
     * forbidden when a forbidden key token appears in object-key position.
     */
    public static boolean containsForbiddenTextKey(String jsonText) {
        if (jsonText == null || jsonText.isEmpty()) {
            return false;
        }
        return new JsonKeyScanner(jsonText).containsForbiddenKey();
    }

    public static boolean validateMode(String mode) {
        return "continuous".equals(mode) || "paginated".equals(mode);
    }

    public static boolean validatePageLayout(String layout) {
        return "single".equals(layout) || "double".equals(layout);
    }

    public static boolean validateProgress(double progress) {
        return !Double.isNaN(progress) && progress >= 0.0 && progress <= 1.0;
    }

    public static boolean isValidFontId(String fontId) {
        if (fontId == null) {
            return false;
        }
        return FONT_ID_PATTERN.matcher(fontId).matches();
    }

    public static boolean isValidFontFamily(String family) {
        if (family == null) {
            return false;
        }
        return FONT_FAMILY_PATTERN.matcher(family).matches();
    }

    public static String requireNonBlank(String value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        return value;
    }

    public static String requireSha256(String value) {
        Objects.requireNonNull(value, "sha256");
        if (!SHA256_PATTERN.matcher(value).matches()) {
            throw new IllegalArgumentException("sha256 must be 64 lowercase hex chars");
        }
        return value;
    }

    public static void requireValidMode(String mode) {
        if (!validateMode(mode)) {
            throw new IllegalArgumentException("mode must be continuous or paginated");
        }
    }

    public static void requireValidPageLayout(String layout) {
        if (!validatePageLayout(layout)) {
            throw new IllegalArgumentException("pageLayout must be single or double");
        }
    }

    public static void requireValidFontId(String fontId) {
        if (!isValidFontId(fontId)) {
            throw new IllegalArgumentException("fontId must match ^[A-Za-z0-9_-]{1,100}$");
        }
    }

    public static void requireValidFontFamily(String family) {
        if (!isValidFontFamily(family)) {
            throw new IllegalArgumentException("familyName must match ^[A-Za-z0-9 ]{1,100}$");
        }
    }

    /**
     * Minimal JSON scanner that detects forbidden object keys at any nesting level.
     */
    private static final class JsonKeyScanner {
        private final String text;
        private final int length;
        private int pos;

        JsonKeyScanner(String text) {
            this.text = text;
            this.length = text.length();
            this.pos = 0;
        }

        boolean containsForbiddenKey() {
            try {
                skipWs();
                scanValue(false);
                // Also scan any trailing content defensively (should not happen for valid JSON).
                while (pos < length) {
                    skipWs();
                    if (pos >= length) {
                        break;
                    }
                    // If another value/object appears, scan it too.
                    scanValue(false);
                }
                return false;
            } catch (ForbiddenKeyFound e) {
                return true;
            } catch (ParseStop e) {
                // Malformed JSON: do a conservative raw scan for object-key-like occurrences.
                return conservativeRawScan();
            }
        }

        private void scanValue(boolean keyPosition) {
            skipWs();
            if (pos >= length) {
                throw new ParseStop();
            }
            char c = text.charAt(pos);
            if (c == '{') {
                scanObject();
            } else if (c == '[') {
                scanArray();
            } else if (c == '"') {
                String s = scanString();
                if (keyPosition && containsForbiddenKeyName(s)) {
                    throw new ForbiddenKeyFound();
                }
            } else if (c == 't' || c == 'f' || c == 'n') {
                scanLiteral();
            } else if (c == '-' || (c >= '0' && c <= '9')) {
                scanNumber();
            } else {
                throw new ParseStop();
            }
        }

        private void scanObject() {
            expect('{');
            skipWs();
            if (pos < length && text.charAt(pos) == '}') {
                pos++;
                return;
            }
            while (true) {
                skipWs();
                if (pos >= length || text.charAt(pos) != '"') {
                    throw new ParseStop();
                }
                String key = scanString();
                if (containsForbiddenKeyName(key)) {
                    throw new ForbiddenKeyFound();
                }
                skipWs();
                expect(':');
                scanValue(false);
                skipWs();
                if (pos >= length) {
                    throw new ParseStop();
                }
                char c = text.charAt(pos);
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c == '}') {
                    pos++;
                    return;
                }
                throw new ParseStop();
            }
        }

        private void scanArray() {
            expect('[');
            skipWs();
            if (pos < length && text.charAt(pos) == ']') {
                pos++;
                return;
            }
            while (true) {
                scanValue(false);
                skipWs();
                if (pos >= length) {
                    throw new ParseStop();
                }
                char c = text.charAt(pos);
                if (c == ',') {
                    pos++;
                    continue;
                }
                if (c == ']') {
                    pos++;
                    return;
                }
                throw new ParseStop();
            }
        }

        private String scanString() {
            expect('"');
            StringBuilder sb = new StringBuilder();
            while (pos < length) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return sb.toString();
                }
                if (c == '\\') {
                    if (pos >= length) {
                        throw new ParseStop();
                    }
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case '"':
                        case '\\':
                        case '/':
                            sb.append(esc);
                            break;
                        case 'b':
                            sb.append('\b');
                            break;
                        case 'f':
                            sb.append('\f');
                            break;
                        case 'n':
                            sb.append('\n');
                            break;
                        case 'r':
                            sb.append('\r');
                            break;
                        case 't':
                            sb.append('\t');
                            break;
                        case 'u':
                            if (pos + 4 > length) {
                                throw new ParseStop();
                            }
                            int code = 0;
                            for (int i = 0; i < 4; i++) {
                                char h = text.charAt(pos + i);
                                int digit = Character.digit(h, 16);
                                if (digit < 0) {
                                    throw new ParseStop();
                                }
                                code = (code << 4) | digit;
                            }
                            pos += 4;
                            sb.append((char) code);
                            break;
                        default:
                            throw new ParseStop();
                    }
                } else if (c < 0x20) {
                    throw new ParseStop();
                } else {
                    sb.append(c);
                }
            }
            throw new ParseStop();
        }

        private void scanLiteral() {
            if (text.startsWith("true", pos)) {
                pos += 4;
                return;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return;
            }
            throw new ParseStop();
        }

        private void scanNumber() {
            if (pos < length && text.charAt(pos) == '-') {
                pos++;
            }
            if (pos >= length) {
                throw new ParseStop();
            }
            if (text.charAt(pos) == '0') {
                pos++;
            } else if (text.charAt(pos) >= '1' && text.charAt(pos) <= '9') {
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            } else {
                throw new ParseStop();
            }
            if (pos < length && text.charAt(pos) == '.') {
                pos++;
                if (pos >= length || text.charAt(pos) < '0' || text.charAt(pos) > '9') {
                    throw new ParseStop();
                }
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            }
            if (pos < length && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
                pos++;
                if (pos < length && (text.charAt(pos) == '+' || text.charAt(pos) == '-')) {
                    pos++;
                }
                if (pos >= length || text.charAt(pos) < '0' || text.charAt(pos) > '9') {
                    throw new ParseStop();
                }
                while (pos < length && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                    pos++;
                }
            }
        }

        private void skipWs() {
            while (pos < length) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\n' || c == '\r' || c == '\t') {
                    pos++;
                } else {
                    return;
                }
            }
        }

        private void expect(char expected) {
            if (pos >= length || text.charAt(pos) != expected) {
                throw new ParseStop();
            }
            pos++;
        }

        private boolean conservativeRawScan() {
            // If parsing failed, conservatively reject when a quoted forbidden key appears.
            String lower = text.toLowerCase(Locale.ROOT);
            return lower.contains("\"selectiontext\"") || lower.contains("\"translationtext\"");
        }
    }

    private static final class ForbiddenKeyFound extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class ParseStop extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }
}
