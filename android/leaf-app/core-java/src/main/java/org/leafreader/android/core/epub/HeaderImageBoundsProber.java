package org.leafreader.android.core.epub;

import java.util.Locale;

/**
 * Pure-Java image bounds prober that reads only encoded headers.
 */
public final class HeaderImageBoundsProber implements ImageBoundsProber {

    @Override
    public ImageDimensions probe(byte[] bytes, String mimeType) {
        if (bytes == null || bytes.length == 0 || mimeType == null) {
            return null;
        }
        String normalized = mimeType.toLowerCase(Locale.ROOT).trim();
        if ("image/png".equals(normalized)) {
            return probePng(bytes);
        }
        if ("image/jpeg".equals(normalized) || "image/jpg".equals(normalized)) {
            return probeJpeg(bytes);
        }
        if ("image/webp".equals(normalized)) {
            return probeWebp(bytes);
        }
        return null;
    }

    private static ImageDimensions probePng(byte[] bytes) {
        // PNG signature (8) + length(4) + type(4) + width(4) + height(4)
        if (bytes.length < 24) {
            return null;
        }
        if ((bytes[0] & 0xff) != 0x89 || bytes[1] != 0x50 || bytes[2] != 0x4E || bytes[3] != 0x47
                || bytes[4] != 0x0D || bytes[5] != 0x0A || bytes[6] != 0x1A || bytes[7] != 0x0A) {
            return null;
        }
        if (bytes[12] != 'I' || bytes[13] != 'H' || bytes[14] != 'D' || bytes[15] != 'R') {
            return null;
        }
        int width = readIntBigEndian(bytes, 16);
        int height = readIntBigEndian(bytes, 20);
        if (width <= 0 || height <= 0) {
            return null;
        }
        return new ImageDimensions(width, height);
    }

    private static ImageDimensions probeJpeg(byte[] bytes) {
        if (bytes.length < 4) {
            return null;
        }
        if ((bytes[0] & 0xff) != 0xFF || (bytes[1] & 0xff) != 0xD8) {
            return null;
        }
        int i = 2;
        while (i < bytes.length) {
            if ((bytes[i] & 0xff) != 0xFF) {
                i++;
                continue;
            }
            while (i < bytes.length && (bytes[i] & 0xff) == 0xFF) {
                i++;
            }
            if (i >= bytes.length) {
                return null;
            }
            int marker = bytes[i] & 0xff;
            i++;
            if (marker == 0xD8) {
                continue;
            }
            if (marker == 0xD9 || marker == 0xDA) {
                // End of image or start of entropy-coded scan before any SOF frame header.
                return null;
            }
            if (marker >= 0xD0 && marker <= 0xD7) {
                // Restart marker, no payload.
                continue;
            }
            if (marker == 0x01) {
                continue;
            }
            if (i + 1 >= bytes.length) {
                return null;
            }
            int segmentLength = ((bytes[i] & 0xff) << 8) | (bytes[i + 1] & 0xff);
            if (segmentLength < 2) {
                return null;
            }
            int segmentEnd = i + segmentLength;
            if (segmentEnd > bytes.length) {
                return null;
            }
            if (isSofMarker(marker)) {
                // precision(1) + height(2) + width(2)
                if (i + 7 >= bytes.length) {
                    return null;
                }
                int height = ((bytes[i + 3] & 0xff) << 8) | (bytes[i + 4] & 0xff);
                int width = ((bytes[i + 5] & 0xff) << 8) | (bytes[i + 6] & 0xff);
                if (width <= 0 || height <= 0) {
                    return null;
                }
                return new ImageDimensions(width, height);
            }
            i = segmentEnd;
        }
        return null;
    }

    private static boolean isSofMarker(int marker) {
        switch (marker) {
            case 0xC0:
            case 0xC1:
            case 0xC2:
            case 0xC3:
            case 0xC5:
            case 0xC6:
            case 0xC7:
            case 0xC9:
            case 0xCA:
            case 0xCB:
            case 0xCD:
            case 0xCE:
            case 0xCF:
                return true;
            default:
                return false;
        }
    }

    private static ImageDimensions probeWebp(byte[] bytes) {
        if (bytes.length < 16) {
            return null;
        }
        if (bytes[0] != 'R' || bytes[1] != 'I' || bytes[2] != 'F' || bytes[3] != 'F') {
            return null;
        }
        if (bytes[8] != 'W' || bytes[9] != 'E' || bytes[10] != 'B' || bytes[11] != 'P') {
            return null;
        }
        int pos = 12;
        while (pos + 8 <= bytes.length) {
            byte c0 = bytes[pos];
            byte c1 = bytes[pos + 1];
            byte c2 = bytes[pos + 2];
            byte c3 = bytes[pos + 3];
            long chunkSize = readUInt32LittleEndian(bytes, pos + 4);
            if (chunkSize < 0L) {
                return null;
            }
            int dataStart = pos + 8;
            long dataEndLong = (long) dataStart + chunkSize;
            if (dataEndLong > (long) bytes.length) {
                return null;
            }
            int dataEnd = (int) dataEndLong;
            if (c0 == 'V' && c1 == 'P' && c2 == '8' && c3 == ' ') {
                return probeVp8(bytes, dataStart, dataEnd);
            }
            if (c0 == 'V' && c1 == 'P' && c2 == '8' && c3 == 'L') {
                return probeVp8l(bytes, dataStart, dataEnd);
            }
            if (c0 == 'V' && c1 == 'P' && c2 == '8' && c3 == 'X') {
                return probeVp8x(bytes, dataStart, dataEnd);
            }
            long next = dataEndLong + (chunkSize % 2L == 0L ? 0L : 1L);
            if (next > (long) Integer.MAX_VALUE) {
                return null;
            }
            pos = (int) next;
        }
        return null;
    }

    private static ImageDimensions probeVp8(byte[] bytes, int dataStart, int dataEnd) {
        // Key frame starts with 3-byte frame tag then 3-byte start code 0x9d 0x01 0x2a then width/height (14 bits each, LE-ish)
        int available = dataEnd - dataStart;
        if (available < 10) {
            return null;
        }
        int i = dataStart;
        if ((bytes[i + 3] & 0xff) != 0x9D || (bytes[i + 4] & 0xff) != 0x01 || (bytes[i + 5] & 0xff) != 0x2A) {
            return null;
        }
        int width = ((bytes[i + 6] & 0xff) | ((bytes[i + 7] & 0xff) << 8)) & 0x3FFF;
        int height = ((bytes[i + 8] & 0xff) | ((bytes[i + 9] & 0xff) << 8)) & 0x3FFF;
        if (width <= 0 || height <= 0) {
            return null;
        }
        return new ImageDimensions(width, height);
    }

    private static ImageDimensions probeVp8l(byte[] bytes, int dataStart, int dataEnd) {
        int available = dataEnd - dataStart;
        if (available < 5) {
            return null;
        }
        if ((bytes[dataStart] & 0xff) != 0x2F) {
            return null;
        }
        int b1 = bytes[dataStart + 1] & 0xff;
        int b2 = bytes[dataStart + 2] & 0xff;
        int b3 = bytes[dataStart + 3] & 0xff;
        int b4 = bytes[dataStart + 4] & 0xff;
        int bits = b1 | (b2 << 8) | (b3 << 16) | (b4 << 24);
        int width = (bits & 0x3FFF) + 1;
        int height = ((bits >>> 14) & 0x3FFF) + 1;
        if (width <= 0 || height <= 0) {
            return null;
        }
        return new ImageDimensions(width, height);
    }

    private static ImageDimensions probeVp8x(byte[] bytes, int dataStart, int dataEnd) {
        // flags(4) + widthMinusOne(24 bits) + heightMinusOne(24 bits)
        int available = dataEnd - dataStart;
        if (available < 10) {
            return null;
        }
        int width = 1 + (bytes[dataStart + 4] & 0xff)
                + ((bytes[dataStart + 5] & 0xff) << 8)
                + ((bytes[dataStart + 6] & 0xff) << 16);
        int height = 1 + (bytes[dataStart + 7] & 0xff)
                + ((bytes[dataStart + 8] & 0xff) << 8)
                + ((bytes[dataStart + 9] & 0xff) << 16);
        if (width <= 0 || height <= 0) {
            return null;
        }
        return new ImageDimensions(width, height);
    }

    private static int readIntBigEndian(byte[] bytes, int offset) {
        return ((bytes[offset] & 0xff) << 24)
                | ((bytes[offset + 1] & 0xff) << 16)
                | ((bytes[offset + 2] & 0xff) << 8)
                | (bytes[offset + 3] & 0xff);
    }

    private static long readUInt32LittleEndian(byte[] bytes, int offset) {
        return ((long) (bytes[offset] & 0xff))
                | (((long) (bytes[offset + 1] & 0xff)) << 8)
                | (((long) (bytes[offset + 2] & 0xff)) << 16)
                | (((long) (bytes[offset + 3] & 0xff)) << 24);
    }
}
