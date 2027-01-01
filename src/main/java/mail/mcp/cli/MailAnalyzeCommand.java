package mail.mcp.cli;

import mail.mcp.index.MailAnalyzers;
import org.apache.lucene.analysis.LowerCaseFilter;
import org.apache.lucene.analysis.standard.StandardTokenizer;
import org.apache.lucene.analysis.tokenattributes.CharTermAttribute;

import java.io.IOException;
import java.io.PrintStream;
import java.io.StringReader;
import java.util.List;

/** Offline analysis diagnostics; needs neither connections nor a local mail store. */
public final class MailAnalyzeCommand {
    public static final String MODE = "mail-analyze";
    private MailAnalyzeCommand() { }

    public static void main(String[] args) { System.exit(run(args)); }

    public static int run(String[] args) {
        return run(args, System.out);
    }

    static int run(String[] args, PrintStream out) {
        if (args.length == 0 || (args.length == 1 && List.of("--help", "-h").contains(args[0]))) {
            out.println("Usage: java -jar mail-mcp-server.jar mail-analyze <word>...");
            out.println("Offline; shows Russian analysis with Snowball.");
            return args.length == 1 ? 0 : 2;
        }
        try {
            var analyzer = MailAnalyzers.analyzer();
            for (String argument : args) {
                var tokenizer = new StandardTokenizer();
                tokenizer.setReader(new StringReader(argument));
                try (var tokens = new LowerCaseFilter(tokenizer)) {
                    var token = tokens.addAttribute(CharTermAttribute.class);
                    tokens.reset();
                    while (tokens.incrementToken()) {
                        String word = token.toString();
                        try (var stems = analyzer.tokenStream("body", word)) {
                            var stem = stems.addAttribute(CharTermAttribute.class);
                            stems.reset();
                            if (!stems.incrementToken()) { out.println(word + " -> stop word"); }
                            else { out.println(word + " -> " + stem + " (Snowball)"); }
                            stems.end();
                        }
                    }
                    tokens.end();
                }
            }
        } catch (IllegalArgumentException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 2;
        } catch (IOException e) {
            out.println("RESULT: FAILED (analysis error; details withheld)");
            return 2;
        }
        out.println("RESULT: OK");
        return 0;
    }
}
