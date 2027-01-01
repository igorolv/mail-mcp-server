package mail.mcp.convert;

import mail.mcp.model.MailChunk;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Section and length splitting adapted from MarkdownReader, HeadingSplitter and TextParts
 * in lucene-rag-server (C:\\git\\lucene-rag-server, 644ddad). Keep every separator in the text.
 */
public final class MarkdownChunker {
    private static final Pattern MARKER = Pattern.compile("(?m)^ {0,3}(`{3,}|~{3,}|#{1,2}(?=\\h|$))(.*)$");

    private MarkdownChunker() { }

    public static List<MailChunk> split(String file, String text, int maxChars) {
        if (maxChars < 2) { throw new IllegalArgumentException("Need room for a surrogate pair"); }
        if (text == null || text.isBlank()) { return List.of(); }
        if (text.length() <= maxChars) { return List.of(new MailChunk(file, 0, null, text)); }
        var chunks = new ArrayList<MailChunk>();
        var marker = MARKER.matcher(text);
        int start = 0;
        String fence = null;
        String title = null;
        String path = null;
        while (marker.find()) {
            String prefix = marker.group(1);
            if (fence != null) {
                if (prefix.startsWith(fence) && marker.group(2).isBlank()) { fence = null; }
            } else if (!prefix.startsWith("#")) {
                fence = prefix;
            } else {
                parts(chunks, file, text, start, marker.start(), path, maxChars);
                start = marker.start();
                String heading = marker.group(2).replaceFirst("\\h+#+\\h*$", "").strip();
                if (prefix.length() == 1) { title = heading; }
                path = prefix.length() == 2 && title != null ? title + " › " + heading : heading;
            }
        }
        parts(chunks, file, text, start, text.length(), path, maxChars);
        return List.copyOf(chunks);
    }

    private static void parts(List<MailChunk> chunks, String file, String text, int start, int end, String path, int maxChars) {
        while (start < end) {
            int stop = end - start <= maxChars ? end : boundary(text, start, maxChars);
            chunks.add(new MailChunk(file, chunks.size(), path, text.substring(start, stop)));
            start = stop;
        }
    }

    private static int boundary(String text, int start, int maxChars) {
        int limit = start + maxChars;
        int line = 0;
        int space = 0;
        for (int i = limit; i > start; i--) {
            char c = text.charAt(i - 1);
            if (c == '\n' || (c == '\r' && text.charAt(i) != '\n')) {
                int previous = c == '\n' && i > start + 1 && text.charAt(i - 2) == '\r' ? i - 3 : i - 2;
                if (previous >= start && (text.charAt(previous) == '\n' || text.charAt(previous) == '\r')) {
                    return i;
                }
                if (line == 0) { line = i; }
            }
            if (space == 0 && Character.isWhitespace(c) && c != '\r') { space = i; }
        }
        if (line != 0) { return line; }
        if (space != 0) { return space; }
        return Character.isHighSurrogate(text.charAt(limit - 1)) ? limit - 1 : limit;
    }
}
