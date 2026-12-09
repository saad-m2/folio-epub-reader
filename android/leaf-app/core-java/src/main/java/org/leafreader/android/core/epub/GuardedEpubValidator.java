package org.leafreader.android.core.epub;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilder;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.leafreader.android.core.model.SafeErrorCode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.EntityResolver;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

/**
 * Guarded EPUB validator. Opens the source in up to three bounded passes (archive/container, OPF,
 * optional cover) and never trusts ZIP metadata sizes.
 */
public final class GuardedEpubValidator {

    private static final String CONTAINER_PATH = "META-INF/container.xml";
    private static final String ENCRYPTION_PATH = "META-INF/encryption.xml";
    private static final int MAX_TITLE_AUTHOR_CHARS = 500;
    private static final Pattern DOCTYPE_OR_ENTITY_PATTERN =
            Pattern.compile("<!\\s*(?:doctype|entity)\\b", Pattern.CASE_INSENSITIVE);

    private final EpubBudgetLimits limits;
    private final ImageBoundsProber imageBoundsProber;

    public GuardedEpubValidator(EpubBudgetLimits limits, ImageBoundsProber imageBoundsProber) {
        this.limits = Objects.requireNonNull(limits, "limits");
        this.imageBoundsProber = Objects.requireNonNull(imageBoundsProber, "imageBoundsProber");
    }

    public EpubValidationResult validate(BoundedInputSupplier supplier) {
        Objects.requireNonNull(supplier, "supplier");
        Pass1Result pass1;
        try {
            pass1 = runPass1(supplier);
        } catch (BudgetExceededException e) {
            return EpubValidationResult.failure(SafeErrorCode.QUOTA_EXCEEDED, friendlyQuotaMessage());
        } catch (InvalidEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, e.getMessage());
        } catch (UnsupportedEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.UNSUPPORTED_EPUB, e.getMessage());
        } catch (IOException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file could not be read as an EPUB.");
        } catch (RuntimeException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file is not a valid EPUB.");
        }

        if (pass1.containerBytes == null) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The EPUB is missing META-INF/container.xml.");
        }

        ContainerInfo containerInfo;
        try {
            containerInfo = parseContainer(pass1.containerBytes);
        } catch (UnsupportedEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.UNSUPPORTED_EPUB, e.getMessage());
        } catch (InvalidEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, e.getMessage());
        }

        String packagePath = containerInfo.packagePath;
        if (!pass1.entryNames.contains(packagePath)) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The EPUB package document is missing.");
        }

        Pass2Result pass2;
        try {
            pass2 = runPass2(supplier, packagePath);
        } catch (BudgetExceededException e) {
            return EpubValidationResult.failure(SafeErrorCode.QUOTA_EXCEEDED, friendlyQuotaMessage());
        } catch (InvalidEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, e.getMessage());
        } catch (UnsupportedEpubException e) {
            return EpubValidationResult.failure(SafeErrorCode.UNSUPPORTED_EPUB, e.getMessage());
        } catch (IOException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file could not be read as an EPUB.");
        } catch (RuntimeException e) {
            return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file is not a valid EPUB.");
        }

        String coverMime = null;
        byte[] coverBytes = null;
        if (pass2.coverHref != null && pass2.coverMime != null) {
            String coverEntry = resolveRelativePath(packagePath, pass2.coverHref);
            if (coverEntry != null && pass1.entryNames.contains(coverEntry)) {
                try {
                    coverBytes = readCoverBytes(supplier, coverEntry, pass2.coverMime);
                    coverMime = pass2.coverMime;
                } catch (BudgetExceededException e) {
                    return EpubValidationResult.failure(SafeErrorCode.QUOTA_EXCEEDED, friendlyQuotaMessage());
                } catch (InvalidEpubException e) {
                    // A corrupt/unreadable declared cover is treated as invalid EPUB content.
                    return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, e.getMessage());
                } catch (IOException e) {
                    return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file could not be read as an EPUB.");
                } catch (RuntimeException e) {
                    return EpubValidationResult.failure(SafeErrorCode.INVALID_EPUB, "The selected file is not a valid EPUB.");
                }
            }
        }

        ValidatedEpub value = new ValidatedEpub(
                pass2.title,
                pass2.author,
                pass2.packageIdHint,
                pass1.sha256Hex,
                pass1.byteLength,
                coverMime,
                coverBytes);
        return EpubValidationResult.success(value);
    }

    private Pass1Result runPass1(BoundedInputSupplier supplier) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
        try (InputStream raw = supplier.open()) {
            if (raw == null) {
                throw new InvalidEpubException("The selected file could not be opened.");
            }
            CountingInputStream counting = new CountingInputStream(raw, limits.maxArchiveBytes());
            DigestInputStream digesting = new DigestInputStream(counting, digest);
            ZipInputStream zip = new ZipInputStream(digesting);
            Set<String> entryNames = new HashSet<String>();
            byte[] containerBytes = null;
            int entryCount = 0;
            long totalExpanded = 0L;
            byte[] buffer = new byte[8192];
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > limits.maxEntries()) {
                    throw new BudgetExceededException();
                }
                String name = entry.getName();
                if (name == null || !isSafeEntryName(name)) {
                    throw new InvalidEpubException("The EPUB contains an unsafe file path.");
                }
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                entryNames.add(name);
                if (ENCRYPTION_PATH.equals(name)) {
                    throw new UnsupportedEpubException("This EPUB uses DRM or encryption, which Leaf cannot open.");
                }
                boolean captureContainer = CONTAINER_PATH.equals(name);
                long entryExpanded = 0L;
                ByteArrayOutputStream capture = captureContainer ? new ByteArrayOutputStream() : null;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entryExpanded += (long) read;
                    totalExpanded += (long) read;
                    if (entryExpanded > limits.maxEntryExpandedBytes() || totalExpanded > limits.maxTotalExpandedBytes()) {
                        throw new BudgetExceededException();
                    }
                    if (capture != null) {
                        if (entryExpanded > limits.maxXmlEntryBytes()) {
                            throw new BudgetExceededException();
                        }
                        capture.write(buffer, 0, read);
                    }
                }
                if (capture != null) {
                    containerBytes = capture.toByteArray();
                }
                zip.closeEntry();
            }
            // Drain any trailing bytes so archive size/SHA-256 are exact.
            while (digesting.read(buffer) != -1) {
                // counting enforces maxArchiveBytes
            }
            String sha256Hex = toHex(digest.digest());
            return new Pass1Result(entryNames, containerBytes, sha256Hex, counting.count());
        }
    }

    private ContainerInfo parseContainer(byte[] containerBytes) {
        rejectDoctypeOrEntity(containerBytes, "container.xml");
        Document doc = parseXml(containerBytes, "container.xml");
        NodeList rootfiles = doc.getElementsByTagNameNS("*", "rootfile");
        if (rootfiles.getLength() < 1) {
            throw new InvalidEpubException("The EPUB container is missing a package document reference.");
        }
        for (int i = 0; i < rootfiles.getLength(); i++) {
            Node node = rootfiles.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            Element el = (Element) node;
            String fullPath = el.getAttribute("full-path");
            if (fullPath == null) {
                continue;
            }
            String trimmed = fullPath.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (!isSafeEntryName(trimmed)) {
                throw new InvalidEpubException("The EPUB container points to an unsafe package path.");
            }
            return new ContainerInfo(trimmed);
        }
        throw new InvalidEpubException("The EPUB container is missing a package document reference.");
    }

    private Pass2Result runPass2(BoundedInputSupplier supplier, String packagePath) throws IOException {
        try (InputStream raw = supplier.open()) {
            if (raw == null) {
                throw new InvalidEpubException("The selected file could not be opened.");
            }
            CountingInputStream counting = new CountingInputStream(raw, limits.maxArchiveBytes());
            ZipInputStream zip = new ZipInputStream(counting);
            byte[] buffer = new byte[8192];
            ZipEntry entry;
            byte[] opfBytes = null;
            int entryCount = 0;
            long totalExpanded = 0L;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > limits.maxEntries()) {
                    throw new BudgetExceededException();
                }
                String name = entry.getName();
                if (name == null || !isSafeEntryName(name)) {
                    throw new InvalidEpubException("The EPUB contains an unsafe file path.");
                }
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                boolean captureOpf = packagePath.equals(name);
                long entryExpanded = 0L;
                ByteArrayOutputStream capture = captureOpf ? new ByteArrayOutputStream() : null;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entryExpanded += (long) read;
                    totalExpanded += (long) read;
                    if (entryExpanded > limits.maxEntryExpandedBytes() || totalExpanded > limits.maxTotalExpandedBytes()) {
                        throw new BudgetExceededException();
                    }
                    if (capture != null) {
                        if (entryExpanded > limits.maxXmlEntryBytes()) {
                            throw new BudgetExceededException();
                        }
                        capture.write(buffer, 0, read);
                    }
                }
                if (capture != null) {
                    opfBytes = capture.toByteArray();
                    break;
                }
                zip.closeEntry();
            }
            if (opfBytes == null) {
                throw new InvalidEpubException("The EPUB package document is missing.");
            }
            return parseOpf(opfBytes);
        }
    }

    private Pass2Result parseOpf(byte[] opfBytes) {
        rejectDoctypeOrEntity(opfBytes, "package document");
        Document doc = parseXml(opfBytes, "package document");
        Element root = doc.getDocumentElement();
        if (root == null) {
            throw new InvalidEpubException("The EPUB package document is invalid.");
        }

        // Fixed-layout / scripted / media-overlay detection.
        rejectUnsupportedOpfFeatures(root);

        String uniqueIdRef = trimToNull(root.getAttribute("unique-identifier"));
        String packageIdHint = null;
        String title = null;
        String author = null;

        NodeList metadataNodes = root.getElementsByTagNameNS("*", "metadata");
        Element metadata = metadataNodes.getLength() > 0 && metadataNodes.item(0) instanceof Element
                ? (Element) metadataNodes.item(0)
                : null;
        if (metadata != null) {
            title = firstNonBlankText(metadata, "title");
            author = firstNonBlankText(metadata, "creator");
            if (author == null) {
                author = firstNonBlankText(metadata, "author");
            }
            if (uniqueIdRef != null) {
                NodeList identifiers = metadata.getElementsByTagNameNS("*", "identifier");
                for (int i = 0; i < identifiers.getLength(); i++) {
                    Node node = identifiers.item(i);
                    if (!(node instanceof Element)) {
                        continue;
                    }
                    Element idEl = (Element) node;
                    String idAttr = trimToNull(idEl.getAttribute("id"));
                    if (uniqueIdRef.equals(idAttr)) {
                        packageIdHint = trimToNull(idEl.getTextContent());
                        break;
                    }
                }
                if (packageIdHint == null) {
                    // Fall back to first identifier when unique-identifier is missing/misaligned.
                    for (int i = 0; i < identifiers.getLength(); i++) {
                        Node node = identifiers.item(i);
                        if (!(node instanceof Element)) {
                            continue;
                        }
                        String value = trimToNull(((Element) node).getTextContent());
                        if (value != null) {
                            packageIdHint = value;
                            break;
                        }
                    }
                }
            }
        }

        String normalizedTitle = normalizeTitle(title);
        String normalizedAuthor = normalizeAuthor(author);
        String normalizedHint = normalizeOptionalHint(packageIdHint);

        String coverHref = null;
        String coverMime = null;
        CoverRef coverRef = extractCoverRef(root);
        if (coverRef != null) {
            coverHref = coverRef.href;
            coverMime = coverRef.mime;
        }

        return new Pass2Result(normalizedTitle, normalizedAuthor, normalizedHint, coverHref, coverMime);
    }

    private static void rejectUnsupportedOpfFeatures(Element root) {
        NodeList metas = root.getElementsByTagNameNS("*", "meta");
        for (int i = 0; i < metas.getLength(); i++) {
            Node node = metas.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            Element meta = (Element) node;
            String property = trimToNull(meta.getAttribute("property"));
            String name = trimToNull(meta.getAttribute("name"));
            String content = trimToNull(meta.getAttribute("content"));
            String text = trimToNull(meta.getTextContent());

            String propLower = property == null ? null : property.toLowerCase(Locale.ROOT);
            String nameLower = name == null ? null : name.toLowerCase(Locale.ROOT);
            String contentLower = content == null ? null : content.toLowerCase(Locale.ROOT);
            String textLower = text == null ? null : text.toLowerCase(Locale.ROOT);

            if ("rendition:layout".equals(propLower)) {
                if ("pre-paginated".equals(textLower)) {
                    throw new UnsupportedEpubException("This EPUB uses fixed-layout formatting, which Leaf cannot open yet.");
                }
            }
            if ("rendition:layout".equals(nameLower)) {
                if ("pre-paginated".equals(contentLower)) {
                    throw new UnsupportedEpubException("This EPUB uses fixed-layout formatting, which Leaf cannot open yet.");
                }
            }
            if (propLower != null && propLower.startsWith("rendition:layout-pre-paginated")) {
                throw new UnsupportedEpubException("This EPUB uses fixed-layout formatting, which Leaf cannot open yet.");
            }
            if ("media:duration".equals(propLower) || "media:duration".equals(nameLower)) {
                throw new UnsupportedEpubException("This EPUB uses media overlays, which Leaf cannot open.");
            }
        }

        NodeList items = root.getElementsByTagNameNS("*", "item");
        for (int i = 0; i < items.getLength(); i++) {
            Node node = items.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            Element item = (Element) node;
            String mediaType = trimToNull(item.getAttribute("media-type"));
            String properties = trimToNull(item.getAttribute("properties"));
            String mediaOverlayAttr = trimToNull(item.getAttribute("media-overlay"));
            if ("application/smil+xml".equalsIgnoreCase(mediaType) || mediaOverlayAttr != null) {
                throw new UnsupportedEpubException("This EPUB uses media overlays, which Leaf cannot open.");
            }
            if (properties != null) {
                String[] tokens = properties.toLowerCase(Locale.ROOT).split("\\s+");
                for (int t = 0; t < tokens.length; t++) {
                    String token = tokens[t].trim();
                    if ("scripted".equals(token)) {
                        throw new UnsupportedEpubException("This EPUB contains scripted content, which Leaf cannot open.");
                    }
                    if ("media-overlay".equals(token) || "remote-resources".equals(token)) {
                        if ("media-overlay".equals(token)) {
                            throw new UnsupportedEpubException("This EPUB uses media overlays, which Leaf cannot open.");
                        }
                        // remote-resources is treated as unsupported for local-only safety.
                        throw new UnsupportedEpubException("This EPUB uses unsupported remote resources.");
                    }
                }
            }
        }

        NodeList smil = root.getElementsByTagNameNS("*", "smil");
        if (smil.getLength() > 0) {
            throw new UnsupportedEpubException("This EPUB uses media overlays, which Leaf cannot open.");
        }
    }

    private static CoverRef extractCoverRef(Element root) {
        NodeList manifestNodes = root.getElementsByTagNameNS("*", "manifest");
        Element manifest = manifestNodes.getLength() > 0 && manifestNodes.item(0) instanceof Element
                ? (Element) manifestNodes.item(0)
                : null;
        if (manifest == null) {
            return null;
        }

        String coverItemId = null;
        NodeList metas = root.getElementsByTagNameNS("*", "meta");
        for (int i = 0; i < metas.getLength(); i++) {
            Node node = metas.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            Element meta = (Element) node;
            String name = trimToNull(meta.getAttribute("name"));
            if ("cover".equalsIgnoreCase(name)) {
                coverItemId = trimToNull(meta.getAttribute("content"));
                if (coverItemId != null) {
                    break;
                }
            }
        }

        NodeList items = manifest.getElementsByTagNameNS("*", "item");
        Element coverItem = null;
        if (coverItemId != null) {
            for (int i = 0; i < items.getLength(); i++) {
                Node node = items.item(i);
                if (!(node instanceof Element)) {
                    continue;
                }
                Element item = (Element) node;
                if (coverItemId.equals(trimToNull(item.getAttribute("id")))) {
                    coverItem = item;
                    break;
                }
            }
        }
        if (coverItem == null) {
            for (int i = 0; i < items.getLength(); i++) {
                Node node = items.item(i);
                if (!(node instanceof Element)) {
                    continue;
                }
                Element item = (Element) node;
                String properties = trimToNull(item.getAttribute("properties"));
                if (properties == null) {
                    continue;
                }
                String[] tokens = properties.toLowerCase(Locale.ROOT).split("\\s+");
                boolean hasCoverImage = false;
                for (int t = 0; t < tokens.length; t++) {
                    if ("cover-image".equals(tokens[t].trim())) {
                        hasCoverImage = true;
                        break;
                    }
                }
                if (hasCoverImage) {
                    coverItem = item;
                    break;
                }
            }
        }
        if (coverItem == null) {
            return null;
        }
        String href = trimToNull(coverItem.getAttribute("href"));
        String mediaType = trimToNull(coverItem.getAttribute("media-type"));
        if (href == null || mediaType == null) {
            return null;
        }
        String normalizedMime = mediaType.toLowerCase(Locale.ROOT);
        if (!isSupportedCoverMime(normalizedMime)) {
            return null;
        }
        if (!isSafeRelativeHref(href)) {
            return null;
        }
        return new CoverRef(href, normalizedMime);
    }

    private byte[] readCoverBytes(BoundedInputSupplier supplier, String coverEntry, String coverMime) throws IOException {
        try (InputStream raw = supplier.open()) {
            if (raw == null) {
                throw new InvalidEpubException("The selected file could not be opened.");
            }
            CountingInputStream counting = new CountingInputStream(raw, limits.maxArchiveBytes());
            ZipInputStream zip = new ZipInputStream(counting);
            byte[] buffer = new byte[8192];
            ZipEntry entry;
            int entryCount = 0;
            long totalExpanded = 0L;
            while ((entry = zip.getNextEntry()) != null) {
                entryCount++;
                if (entryCount > limits.maxEntries()) {
                    throw new BudgetExceededException();
                }
                String name = entry.getName();
                if (name == null || !isSafeEntryName(name)) {
                    throw new InvalidEpubException("The EPUB contains an unsafe file path.");
                }
                if (entry.isDirectory()) {
                    zip.closeEntry();
                    continue;
                }
                boolean target = coverEntry.equals(name);
                long entryExpanded = 0L;
                ByteArrayOutputStream capture = target ? new ByteArrayOutputStream() : null;
                int read;
                while ((read = zip.read(buffer)) != -1) {
                    entryExpanded += (long) read;
                    totalExpanded += (long) read;
                    if (entryExpanded > limits.maxEntryExpandedBytes() || totalExpanded > limits.maxTotalExpandedBytes()) {
                        throw new BudgetExceededException();
                    }
                    if (capture != null) {
                        if (entryExpanded > limits.maxCoverBytes()) {
                            throw new BudgetExceededException();
                        }
                        capture.write(buffer, 0, read);
                    }
                }
                if (capture != null) {
                    byte[] bytes = capture.toByteArray();
                    ImageBoundsProber.ImageDimensions dims = imageBoundsProber.probe(bytes, coverMime);
                    if (dims == null) {
                        throw new InvalidEpubException("The EPUB cover image is invalid.");
                    }
                    if (dims.width() <= 0 || dims.height() <= 0
                            || dims.width() > limits.maxCoverWidthPx()
                            || dims.height() > limits.maxCoverHeightPx()
                            || ((long) dims.width()) * ((long) dims.height()) > limits.maxCoverPixels()) {
                        throw new BudgetExceededException();
                    }
                    return bytes;
                }
                zip.closeEntry();
            }
        }
        throw new InvalidEpubException("The EPUB cover image is missing.");
    }

    private static void rejectDoctypeOrEntity(byte[] xmlBytes, String label) {
        String text = new String(xmlBytes, java.nio.charset.StandardCharsets.UTF_8);
        if (DOCTYPE_OR_ENTITY_PATTERN.matcher(text).find()) {
            throw new UnsupportedEpubException("The EPUB " + label + " uses unsupported XML declarations.");
        }
    }

    private static Document parseXml(byte[] xmlBytes, String label) {
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setNamespaceAware(true);
            factory.setValidating(false);
            trySetXIncludeAware(factory, false);
            factory.setExpandEntityReferences(false);
            // Xerces features are enabled when supported (JVM) and tolerated when absent
            // (Android Harmony XML), backed by pre-parse DOCTYPE/ENTITY rejection, a fail-closed
            // EntityResolver, and post-parse getDoctype() verification.
            trySetFeature(factory, XMLConstants.FEATURE_SECURE_PROCESSING, true);
            trySetFeature(factory, "http://apache.org/xml/features/disallow-doctype-decl", true);
            trySetFeature(factory, "http://xml.org/sax/features/external-general-entities", false);
            trySetFeature(factory, "http://xml.org/sax/features/external-parameter-entities", false);
            trySetFeature(factory, "http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            trySetAttribute(factory, "http://javax.xml.XMLConstants/property/accessExternalDTD", "");
            trySetAttribute(factory, "http://javax.xml.XMLConstants/property/accessExternalSchema", "");
            DocumentBuilder builder = factory.newDocumentBuilder();
            builder.setEntityResolver(new EntityResolver() {
                @Override
                public InputSource resolveEntity(String publicId, String systemId) throws SAXException {
                    throw new SAXException("External XML entities are disabled.");
                }
            });
            Document doc = builder.parse(new ByteArrayInputStream(xmlBytes));
            if (doc.getDoctype() != null) {
                throw new UnsupportedEpubException("The EPUB " + label + " uses unsupported XML declarations.");
            }
            doc.getDocumentElement();
            return doc;
        } catch (UnsupportedEpubException e) {
            throw e;
        } catch (Exception e) {
            throw new InvalidEpubException("The EPUB " + label + " is invalid.");
        }
    }

    private static void trySetXIncludeAware(DocumentBuilderFactory factory, boolean value) {
        try {
            factory.setXIncludeAware(value);
        } catch (UnsupportedOperationException ignored) {
            // AOSP DocumentBuilderFactory throws UnsupportedOperationException even for false.
        }
    }

    private static void trySetFeature(DocumentBuilderFactory factory, String name, boolean value) {
        try {
            factory.setFeature(name, value);
        } catch (ParserConfigurationException | UnsupportedOperationException ignored) {
            // Not supported by this parser implementation (e.g., Android Harmony XML).
        }
    }

    private static String normalizeTitle(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            value = "Untitled book";
        }
        if (value.length() > MAX_TITLE_AUTHOR_CHARS) {
            value = value.substring(0, MAX_TITLE_AUTHOR_CHARS).trim();
        }
        if (value.isEmpty()) {
            value = "Untitled book";
        }
        return value;
    }

    private static String normalizeAuthor(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            value = "Unknown author";
        }
        if (value.length() > MAX_TITLE_AUTHOR_CHARS) {
            value = value.substring(0, MAX_TITLE_AUTHOR_CHARS).trim();
        }
        if (value.isEmpty()) {
            value = "Unknown author";
        }
        return value;
    }

    private static String normalizeOptionalHint(String raw) {
        String value = trimToNull(raw);
        if (value == null) {
            return null;
        }
        if (value.length() > MAX_TITLE_AUTHOR_CHARS) {
            return value.substring(0, MAX_TITLE_AUTHOR_CHARS).trim();
        }
        return value;
    }

    private static String firstNonBlankText(Element parent, String localName) {
        NodeList nodes = parent.getElementsByTagNameNS("*", localName);
        for (int i = 0; i < nodes.getLength(); i++) {
            Node node = nodes.item(i);
            if (!(node instanceof Element)) {
                continue;
            }
            String value = trimToNull(node.getTextContent());
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        return trimmed;
    }

    private static boolean isSafeEntryName(String name) {
        if (name.isEmpty()) {
            return false;
        }
        if (name.startsWith("/") || name.startsWith("\\")) {
            return false;
        }
        if (name.indexOf('\\') >= 0 || name.indexOf('\0') >= 0) {
            return false;
        }
        if (name.indexOf(':') >= 0) {
            // Reject drive/URI-like schemes inside zip entries.
            return false;
        }
        String[] parts = name.split("/");
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) {
                if ("..".equals(part)) {
                    return false;
                }
                // empty or '.' segments are suspicious in EPUB paths
                if (part.isEmpty()) {
                    // allow trailing slash was already excluded by isDirectory check usage, but be safe
                    return false;
                }
                return false;
            }
        }
        return true;
    }

    private static boolean isSafeRelativeHref(String href) {
        if (href.indexOf('\\') >= 0 || href.indexOf('\0') >= 0) {
            return false;
        }
        String lower = href.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http:") || lower.startsWith("https:") || lower.startsWith("data:")
                || lower.startsWith("file:") || lower.startsWith("content:") || lower.startsWith("jar:")) {
            return false;
        }
        if (href.startsWith("/") || href.startsWith("//")) {
            return false;
        }
        // fragment-only / query handling is done by caller through resolve
        return true;
    }

    private static String resolveRelativePath(String packagePath, String href) {
        String noFragment = href;
        int hash = noFragment.indexOf('#');
        if (hash >= 0) {
            noFragment = noFragment.substring(0, hash);
        }
        int q = noFragment.indexOf('?');
        if (q >= 0) {
            noFragment = noFragment.substring(0, q);
        }
        String trimmed = trimToNull(noFragment);
        if (trimmed == null) {
            return null;
        }
        if (!isSafeRelativeHref(trimmed)) {
            return null;
        }
        String decoded = percentDecodeUtf8(trimmed);
        String baseDir = "";
        int slash = packagePath.lastIndexOf('/');
        if (slash >= 0) {
            baseDir = packagePath.substring(0, slash + 1);
        }
        String combined = baseDir + decoded;
        String normalized = normalizeZipPath(combined);
        if (normalized == null || !isSafeEntryName(normalized)) {
            return null;
        }
        return normalized;
    }

    private static String normalizeZipPath(String path) {
        String[] parts = path.split("/");
        java.util.ArrayList<String> stack = new java.util.ArrayList<String>();
        for (int i = 0; i < parts.length; i++) {
            String part = parts[i];
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (stack.isEmpty()) {
                    return null;
                }
                stack.remove(stack.size() - 1);
                continue;
            }
            if (part.indexOf('\\') >= 0 || part.indexOf('\0') >= 0) {
                return null;
            }
            stack.add(part);
        }
        if (stack.isEmpty()) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < stack.size(); i++) {
            if (i > 0) {
                sb.append('/');
            }
            sb.append(stack.get(i));
        }
        return sb.toString();
    }

    private static String percentDecodeUtf8(String value) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '%' && i + 2 < value.length()) {
                int hi = Character.digit(value.charAt(i + 1), 16);
                int lo = Character.digit(value.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    bytes.reset();
                    while (i + 2 < value.length() && value.charAt(i) == '%') {
                        int h = Character.digit(value.charAt(i + 1), 16);
                        int l = Character.digit(value.charAt(i + 2), 16);
                        if (h < 0 || l < 0) {
                            break;
                        }
                        bytes.write((h << 4) | l);
                        i += 3;
                    }
                    out.append(new String(bytes.toByteArray(), java.nio.charset.StandardCharsets.UTF_8));
                    i--;
                    continue;
                }
            }
            out.append(c);
        }
        return out.toString();
    }

    private static boolean isSupportedCoverMime(String mime) {
        return "image/jpeg".equals(mime) || "image/png".equals(mime) || "image/webp".equals(mime);
    }

    private static void trySetAttribute(DocumentBuilderFactory factory, String name, Object value) {
        try {
            factory.setAttribute(name, value);
        } catch (IllegalArgumentException | UnsupportedOperationException ignored) {
            // Not supported by this parser implementation.
        }
    }

    private static String toHex(byte[] bytes) {
        char[] chars = new char[bytes.length * 2];
        final char[] hex = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xff;
            chars[i * 2] = hex[v >>> 4];
            chars[i * 2 + 1] = hex[v & 0x0f];
        }
        return new String(chars);
    }

    private static String friendlyQuotaMessage() {
        return "This EPUB is too large or too complex to open safely.";
    }

    private static final class Pass1Result {
        final Set<String> entryNames;
        final byte[] containerBytes;
        final String sha256Hex;
        final long byteLength;

        Pass1Result(Set<String> entryNames, byte[] containerBytes, String sha256Hex, long byteLength) {
            this.entryNames = entryNames;
            this.containerBytes = containerBytes;
            this.sha256Hex = sha256Hex;
            this.byteLength = byteLength;
        }
    }

    private static final class ContainerInfo {
        final String packagePath;

        ContainerInfo(String packagePath) {
            this.packagePath = packagePath;
        }
    }

    private static final class Pass2Result {
        final String title;
        final String author;
        final String packageIdHint;
        final String coverHref;
        final String coverMime;

        Pass2Result(String title, String author, String packageIdHint, String coverHref, String coverMime) {
            this.title = title;
            this.author = author;
            this.packageIdHint = packageIdHint;
            this.coverHref = coverHref;
            this.coverMime = coverMime;
        }
    }

    private static final class CoverRef {
        final String href;
        final String mime;

        CoverRef(String href, String mime) {
            this.href = href;
            this.mime = mime;
        }
    }

    private static final class BudgetExceededException extends RuntimeException {
        private static final long serialVersionUID = 1L;
    }

    private static final class InvalidEpubException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        InvalidEpubException(String message) {
            super(message);
        }
    }

    private static final class UnsupportedEpubException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UnsupportedEpubException(String message) {
            super(message);
        }
    }

    private static final class CountingInputStream extends InputStream {
        private final InputStream delegate;
        private final long maxBytes;
        private long count;

        CountingInputStream(InputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.maxBytes = maxBytes;
            this.count = 0L;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                increment(1L);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = delegate.read(b, off, len);
            if (n > 0) {
                increment((long) n);
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = delegate.skip(n);
            if (skipped > 0L) {
                increment(skipped);
            }
            return skipped;
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        long count() {
            return count;
        }

        private void increment(long delta) {
            count += delta;
            if (count > maxBytes) {
                throw new BudgetExceededException();
            }
        }
    }
}
