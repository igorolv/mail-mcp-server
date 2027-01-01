package mail.mcp.mime;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Multipart;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.internet.ContentType;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import jakarta.mail.util.SharedFileInputStream;
import mail.mcp.model.Address;
import mail.mcp.model.AttachmentInfo;
import mail.mcp.model.MailMessage;
import mail.mcp.model.MessageFingerprint;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/** Reads a local MIME file; only multipart containers are traversed. */
public final class MimeReader {
    /**
     * Declared labels Java does not know, each naming exactly one Java charset: RFC 1556 directional
     * labels encode bytes as their base charset, and {@code cp-1251} is a misspelled
     * {@code windows-1251}. Mapping a declared label is not charset guessing (docs/mime-agent.md).
     */
    private static final Map<String, String> LABELS = Map.of(
            "iso-8859-6-e", "ISO-8859-6", "iso-8859-6-i", "ISO-8859-6",
            "iso-8859-8-e", "ISO-8859-8", "iso-8859-8-i", "ISO-8859-8",
            "cp-1251", "windows-1251");
    /** One of these labels in an RFC 2047 encoded word, optionally with an RFC 2231 language. */
    private static final Pattern LABEL_WORD = Pattern.compile("=\\?(iso-8859-[68]-[ei]|cp-1251)([*?])", Pattern.CASE_INSENSITIVE);

    private MimeReader() { }

    /** Sets Angus properties before any Jakarta Mail class is used. */
    public static void configureAngus() {
        System.setProperty("mail.mime.decodefilename", "true");
        System.setProperty("mail.mime.parameters.strict", "false");
        System.setProperty("mail.mime.base64.ignoreerrors", "true");
        System.setProperty("mail.mime.contentdisposition.strict", "false");
    }

    /** Parses MIME, saving decoded attachments only when attachmentsDir is non-null. */
    public static ParsedMessage read(Path eml, Path attachmentsDir) throws MessagingException, IOException {
        return read(eml, attachmentsDir, 1);
    }

    /** Parses MIME with stored attachment numbering starting at firstNumber. */
    public static ParsedMessage read(Path eml, Path attachmentsDir, int firstNumber) throws MessagingException, IOException {
        try (var input = open(eml)) {
            var mime = new MimeMessage(Session.getInstance(new Properties()), input);
            decodableHeaders(mime);
            var walk = new Walk(attachmentsDir, firstNumber);
            walk.visit(mime);
            Part selected = walk.plain != null ? walk.plain : walk.html;
            String body = selected == null ? null : text(selected);
            var date = mime.getSentDate();
            String references = mime.getHeader("References", " ");
            var message = new MailMessage(mime.getSubject(), addresses(mime, null),
                    addresses(mime, Message.RecipientType.TO), addresses(mime, Message.RecipientType.CC),
                    date == null ? null : date.toInstant(), mime.getMessageID(),
                    firstHeader(mime, "In-Reply-To"),
                    references == null || references.isBlank() ? List.of()
                            : Arrays.stream(references.trim().split("[\\s,]+"))
                                    .filter(s -> !s.isEmpty()).toList(), walk.attachments);
            return new ParsedMessage(message, body,
                    walk.plain == null && walk.html != null);
        }
    }

    /**
     * Identity evidence of a saved original, built like the IMAP ENVELOPE fingerprint: Message-ID,
     * file size (equal to RFC822.SIZE for an IMAP download), sent date, a single non-group From
     * address and the decoded subject. Only headers are parsed. Used for move detection of messages
     * without a stored fingerprint (docs/decisions.md, Д29); a mismatch only prevents reuse.
     */
    public static MessageFingerprint fingerprint(Path eml) throws MessagingException, IOException {
        try (var input = open(eml)) {
            var mime = new MimeMessage(Session.getInstance(new Properties()), input);
            String from = null;
            try {
                var senders = mime.getFrom();
                if (senders != null && senders.length == 1 && senders[0] instanceof InternetAddress address
                        && !address.isGroup()) {
                    from = address.getAddress();
                }
            } catch (MessagingException e) { /* unparsable From: no identity */ }
            var date = mime.getSentDate();
            return new MessageFingerprint(mime.getMessageID(), Files.size(eml),
                    date == null ? null : date.toInstant(), from, mime.getSubject());
        }
    }

    /** Lists completed nested-message attachments, retaining them on error; returns whether a limit stopped the walk. */
    static boolean readAttachments(Path eml, Path attachmentsDir, int firstNumber,
                                   int fileLimit, long byteLimit, List<AttachmentInfo> entries)
            throws MessagingException, IOException {
        try (var input = open(eml)) {
            var walk = new Walk(attachmentsDir, firstNumber, entries, fileLimit, byteLimit);
            walk.visit(new MimeMessage(Session.getInstance(new Properties()), input));
            return walk.stopped;
        }
    }

    /** The Java charset of a declared charset name, accepting the labels above. */
    public static Charset charset(String declared) {
        String base = LABELS.get(declared.trim().toLowerCase(Locale.ROOT));
        return Charset.forName(base == null ? declared : base);
    }

    /** Body text as Angus decodes it; a label above that Angus cannot map decodes with its Java charset. */
    private static String text(Part part) throws MessagingException, IOException {
        try {
            return (String) part.getContent();
        } catch (UnsupportedEncodingException e) {
            String declared = new ContentType(part.getContentType()).getParameter("charset");
            if (declared == null || !LABELS.containsKey(declared.trim().toLowerCase(Locale.ROOT))) { throw e; }
            try (var input = part.getInputStream()) { return new String(input.readAllBytes(), charset(declared)); }
        }
    }

    /**
     * Rewrites the labels above in encoded words of the message headers to their Java charset, so
     * the Jakarta Mail getters decode the subject and names instead of returning the encoded words.
     * Only the in-memory message changes; fingerprint() keeps the raw behavior of IMAP ENVELOPE.
     */
    private static void decodableHeaders(MimeMessage mime) throws MessagingException {
        var names = new LinkedHashSet<String>();
        for (var headers = mime.getAllHeaders(); headers.hasMoreElements(); ) {
            var header = headers.nextElement();
            if (header.getValue() != null && LABEL_WORD.matcher(header.getValue()).find()) { names.add(header.getName()); }
        }
        for (String name : names) {
            String[] values = mime.getHeader(name);
            mime.removeHeader(name);
            for (String value : values) { mime.addHeader(name, LABEL_WORD.matcher(value).replaceAll(
                    word -> "=?" + LABELS.get(word.group(1).toLowerCase(Locale.ROOT)) + word.group(2))); }
        }
    }

    private static SharedFileInputStream open(Path eml) throws IOException {
        // Jakarta Mail retains shared views with no public close method on MimeMessage.
        // No view escapes the reader, so close the backing file as well as the root view.
        return new SharedFileInputStream(eml.toFile()) {
            @Override public void close() throws IOException {
                try { if (in != null) { in.close(); } }
                finally { super.close(); }
            }
        };
    }

    private static List<Address> addresses(MimeMessage message, Message.RecipientType type) {
        try {
            var values = type == null ? message.getFrom() : message.getRecipients(type);
            if (values == null) { return List.of(); }
            return Arrays.stream(values).map(value -> (InternetAddress) value)
                    .map(value -> new Address(value.getPersonal(), value.getAddress())).toList();
        } catch (MessagingException e) { return List.of(); }
    }

    private static String firstHeader(Part part, String name) throws MessagingException {
        String[] values = part.getHeader(name);
        return values == null || values.length == 0 ? null : values[0];
    }

    static String safeName(String name) {
        String safe = name.replaceAll("[<>:\"/\\\\|?*\\p{Cc}]", "_");
        safe = safe.substring(0, Math.min(100, safe.length()));
        return java.util.regex.Pattern.compile("[. ]+$").matcher(safe)
                .replaceAll(match -> "_".repeat(match.group().length()));
    }

    private static final class Walk {
        private final Path directory;
        private final int firstNumber;
        private final List<AttachmentInfo> attachments;
        private final int fileLimit;
        private long remainingBytes;
        private boolean stopped;
        private Part plain;
        private Part html;

        private Walk(Path directory, int firstNumber) {
            this(directory, firstNumber, new ArrayList<>(), Integer.MAX_VALUE, Long.MAX_VALUE);
        }

        private Walk(Path directory, int firstNumber, List<AttachmentInfo> attachments,
                     int fileLimit, long byteLimit) {
            this.directory = directory;
            this.firstNumber = firstNumber;
            this.attachments = attachments;
            this.fileLimit = fileLimit;
            this.remainingBytes = byteLimit;
        }

        private void visit(Part part) throws MessagingException, IOException {
            if (stopped || attachments.size() >= fileLimit || remainingBytes == 0) {
                stopped = true;
                return;
            }
            if (part.isMimeType("multipart/*")) {
                var multipart = (Multipart) part.getContent();
                for (int i = 0; i < multipart.getCount() && !stopped; i++) { visit(multipart.getBodyPart(i)); }
                return;
            }
            String type = new ContentType(part.getContentType()).getBaseType().toLowerCase(Locale.ROOT);
            String disposition = part.getDisposition();
            String name = part.getFileName();
            if ((type.equals("text/plain") || type.equals("text/html"))
                    && !Part.ATTACHMENT.equalsIgnoreCase(disposition) && name == null) {
                if (type.equals("text/plain") && plain == null) { plain = part; }
                if (type.equals("text/html") && html == null) { html = part; }
                return;
            }
            String file = (attachments.size() + firstNumber) + "__" + (name == null ? "part" : safeName(name));
            String contentId = firstHeader(part, "Content-ID");
            if (contentId != null && contentId.startsWith("<") && contentId.endsWith(">")) {
                contentId = contentId.substring(1, contentId.length() - 1);
            }
            String charset = new ContentType(part.getContentType()).getParameter("charset");
            if (directory != null) { Files.createDirectories(directory); }
            long size = 0;
            boolean complete = false;
            try {
                try (var input = part.getInputStream();
                     var output = directory == null ? OutputStream.nullOutputStream()
                             : Files.newOutputStream(directory.resolve(file))) {
                    if (remainingBytes == Long.MAX_VALUE) {
                        size = input.transferTo(output);
                    } else {
                        var buffer = new byte[8192];
                        int count;
                        while ((count = input.read(buffer, 0, (int) Math.min(buffer.length, remainingBytes - size + 1))) != -1) {
                            size += count;
                            if (size > remainingBytes) { stopped = true; return; }
                            output.write(buffer, 0, count);
                        }
                    }
                }
                complete = true;
            } finally {
                if (!complete && directory != null) { Files.deleteIfExists(directory.resolve(file)); }
            }
            attachments.add(new AttachmentInfo(file, name, type, size, contentId,
                    Part.INLINE.equalsIgnoreCase(disposition),
                    charset == null ? null : charset.toLowerCase(Locale.ROOT), null));
            if (remainingBytes != Long.MAX_VALUE) { remainingBytes -= size; }
            stopped = attachments.size() >= fileLimit || remainingBytes == 0;
        }
    }
}
