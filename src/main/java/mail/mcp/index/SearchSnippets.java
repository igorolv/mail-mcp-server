package mail.mcp.index;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.uhighlight.DefaultPassageFormatter;
import org.apache.lucene.search.uhighlight.UnifiedHighlighter;

import java.io.IOException;
import java.util.Set;
import java.util.function.UnaryOperator;

/** Highlights only the selected passage after paging and output filtering. */
final class SearchSnippets {
    static final int MAX_LEXICAL_CHARS = 400;
    private final Query query;
    private final UnaryOperator<String> outputText;
    private final UnifiedHighlighter renderer;

    SearchSnippets(Query query, UnaryOperator<String> outputText, Analyzer analyzer) {
        this.query = query;
        this.outputText = outputText == null ? UnaryOperator.identity() : outputText;
        this.renderer = highlighter(analyzer);
    }

    String render(String field, String raw) throws IOException {
        String text = outputText.apply(raw);
        if (text == null || text.isBlank()) { return null; }
        String highlighted = (String) renderer.highlightWithoutSearcher(field, query, text, 1);
        return highlighted == null ? null : trimHighlighted(highlighted, MAX_LEXICAL_CHARS);
    }

    /** Bounds oversized sentence-less passages (such as bullet lists) around the first highlight. */
    static String trimHighlighted(String text, int maxChars) {
        if (text.length() <= maxChars) { return text; }
        int mark = text.indexOf("**");
        int start = 0;
        if (mark > maxChars / 3) {
            start = Math.max(0, mark - maxChars / 3);
            if (start < text.length() && Character.isLowSurrogate(text.charAt(start))) { start++; }
            int space = nextWhitespace(text, start, mark);
            if (space >= 0 && space + 1 <= mark) { start = space + 1; }
        }
        int end = Math.min(text.length(), start + maxChars);
        int minEnd = start;
        if (mark >= start) {
            int close = text.indexOf("**", mark + 2);
            if (close >= 0) {
                minEnd = close + 2;
                if (minEnd > end) { end = Math.min(text.length(), minEnd); }
            }
        }
        if (end < text.length()) {
            if (end > start && Character.isHighSurrogate(text.charAt(end - 1))) { end--; }
            if (end > start && text.charAt(end - 1) == '*' && text.charAt(end) == '*') { end--; }
            int unclosed = lastUnclosedMark(text, start, end);
            if (unclosed >= minEnd) { end = unclosed; }
            int prevSpace = lastWhitespace(text, minEnd, end);
            if (prevSpace >= minEnd) { end = prevSpace; }
        }
        String slice = text.substring(start, end).strip();
        return (start > 0 ? "…" : "") + slice + (end < text.length() ? "…" : "");
    }

    private static int nextWhitespace(String text, int from, int limit) {
        for (int i = from; i < limit; i++) {
            if (Character.isWhitespace(text.charAt(i))) { return i; }
        }
        return -1;
    }

    private static int lastWhitespace(String text, int from, int to) {
        for (int i = to - 1; i > from; i--) {
            if (Character.isWhitespace(text.charAt(i))) { return i; }
        }
        return -1;
    }

    private static int lastUnclosedMark(String text, int start, int end) {
        boolean open = false;
        int lastOpen = -1;
        for (int i = start; i + 1 < end; i++) {
            if (text.charAt(i) == '*' && text.charAt(i + 1) == '*') {
                open = !open;
                if (open) { lastOpen = i; }
                i++;
            }
        }
        return open ? lastOpen : -1;
    }

    /** Safe context for a semantically found passage, without invented highlights. */
    String context(String raw, int maxChars) throws IOException {
        String text = outputText.apply(raw);
        if (text == null || text.isBlank()) { return null; }
        if (text.length() <= maxChars) { return text; }
        int cut = maxChars;
        if (Character.isHighSurrogate(text.charAt(cut - 1))) { cut--; }
        return text.substring(0, cut) + "…";
    }

    private static UnifiedHighlighter highlighter(Analyzer analyzer) {
        return UnifiedHighlighter.builderWithoutSearcher(analyzer)
                .withFormatter(new DefaultPassageFormatter("**", "**", "… ", false))
                .withMaskedFieldsFunc(field -> switch (field) {
                    case "body" -> Set.of("body_en");
                    case "attachmentText" -> Set.of("attachmentText_en");
                    default -> Set.of();
                })
                .withMaxNoHighlightPassages(1)
                // Highlight eligible clauses even when required terms are in context fields.
                .withWeightMatches(false)
                .withHighlightPhrasesStrictly(true)
                .withMaxLength(Integer.MAX_VALUE - 1)
                .build();
    }
}
