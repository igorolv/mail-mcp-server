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
    private static final int SEMANTIC_CONTEXT_CHARS = 300;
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
        return (String) renderer.highlightWithoutSearcher(field, query, text, 1);
    }

    /** Safe context for a semantically found passage, without invented highlights. */
    String context(String raw) throws IOException {
        String text = outputText.apply(raw);
        if (text == null || text.isBlank()) { return null; }
        if (text.length() <= SEMANTIC_CONTEXT_CHARS) { return text; }
        int cut = SEMANTIC_CONTEXT_CHARS;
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
