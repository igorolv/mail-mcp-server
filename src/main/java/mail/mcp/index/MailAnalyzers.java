package mail.mcp.index;

import org.apache.lucene.analysis.Analyzer;
import org.apache.lucene.analysis.CharArraySet;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.TokenStream;
import org.apache.lucene.analysis.core.KeywordTokenizer;
import org.apache.lucene.analysis.en.EnglishAnalyzer;
import org.apache.lucene.analysis.miscellaneous.PerFieldAnalyzerWrapper;
import org.apache.lucene.analysis.pattern.PatternTokenizer;
import org.apache.lucene.analysis.ru.RussianAnalyzer;
import org.apache.lucene.analysis.snowball.SnowballFilter;
import org.tartarus.snowball.ext.RussianStemmer;

import java.util.Map;
import java.util.regex.Pattern;

/** Shared indexing, query and highlighting analysis. */
public final class MailAnalyzers {
    private static final Analyzer ANALYZER = create();

    private MailAnalyzers() { }

    public static Analyzer analyzer() { return ANALYZER; }

    private static Analyzer create() {
        var stops = CharArraySet.copy(EnglishAnalyzer.getDefaultStopSet());
        stops.addAll(RussianAnalyzer.getDefaultStopSet());
        var english = new EnglishAnalyzer(stops);
        var exact = new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                var tokenizer = new KeywordTokenizer();
                return new TokenStreamComponents(tokenizer, new LowerCaseFilter(tokenizer));
            }
        };
        var parts = new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                var tokenizer = new PatternTokenizer(Pattern.compile("[^\\p{L}\\p{N}]+"), -1);
                TokenStream stream = new LowerCaseFilter(tokenizer);
                return new TokenStreamComponents(tokenizer,
                        new SnowballFilter(stream, new RussianStemmer()));
            }
        };
        // Mailbox labels: whole words without stemming, so both Inbox and a multi-word
        // label match by its words (docs/search.md).
        var label = new Analyzer() {
            @Override protected TokenStreamComponents createComponents(String field) {
                var tokenizer = new PatternTokenizer(Pattern.compile("[^\\p{L}\\p{N}]+"), -1);
                return new TokenStreamComponents(tokenizer, new LowerCaseFilter(tokenizer));
            }
        };
        return new PerFieldAnalyzerWrapper(new RussianAnalyzer(), Map.of(
                "breadcrumb_en", english, "subject_en", english, "body_en", english, "attachmentText_en", english,
                "fromAddress", exact, "toAddress", exact, "ccAddress", exact,
                "attachmentFile", exact, "attachmentName", parts, "label", label));
    }
}
