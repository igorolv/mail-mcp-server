package mail.mcp.cli;

import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.convert.Pandoc;
import mail.mcp.convert.PandocException;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelUnavailableException;
import mail.mcp.index.IndexLockedException;
import mail.mcp.index.MailIndex;
import mail.mcp.model.IndexingOptions;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import mail.mcp.sync.SyncRunner;
import org.springframework.beans.factory.ObjectFactory;
import tools.jackson.databind.ObjectMapper;

import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.function.Supplier;

/** User-run offline index rebuild; never constructs a mailbox connection. */
public record MailReindexCommand(ObjectFactory<ConnectionRegistry> registry, ObjectMapper mapper,
                                 Supplier<Pandoc> pandocLocator, EmbeddingService embeddings,
                                 IndexingOptions options) implements CliCommand {
    public static final String MODE = "mail-reindex";

    @Override public int run(String[] args, PrintStream out) {
        if (args.length != 1 || List.of("--help", "-h").contains(args[0])) {
            out.println("Usage: java -jar mail-mcp-server.jar mail-reindex <connection>");
            out.println("Offline; rebuilds the index from messages already on disk.");
            return args.length == 1 ? 0 : 2;
        }
        out.println("Mail reindex (offline)");
        var selected = CliCommand.select(registry, args[0], out);
        if (selected == null) { return 2; }
        int[] count = { 0 };
        try {
            final Pandoc pandoc;
            try { pandoc = pandocLocator.get(); }
            catch (PandocException e) {
                out.println("RESULT: FAILED (" + Pandoc.NOT_FOUND + ")");
                return 2;
            }
            if (embeddings.enabled()) { embeddings.prepareIndexing(); }
            String version = embeddings.enabled() ? embeddings.vectorVersion() : null;
            try (var index = MailIndex.openWriter(selected.connectionDir(), true, version, options.maxChars())) {
                var store = new MessageStore(selected.connectionDir(), mapper);
                var stats = SyncRunner.restore(store, index,
                        new MessageProcessor(store, pandoc, options, out::println), embeddings, indexed -> {
                            count[0] = indexed;
                            if (indexed % 1_000 == 0) { out.println("  " + indexed + " messages indexed"); }
                        });
                if (embeddings.enabled()) {
                    out.println("  Embedded " + stats.embedded() + " chunks (" + stats.truncated() + " truncated)");
                }
            }
        } catch (ModelUnavailableException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 1;
        } catch (IndexLockedException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 5;
        } catch (UncheckedIOException e) {
            out.println("RESULT: FAILED (local storage error; details withheld)");
            return 4;
        } catch (RuntimeException e) {
            out.println("RESULT: FAILED (unexpected local error; details withheld)");
            return 1;
        }
        out.println("RESULT: OK (" + count[0] + " messages indexed)");
        return 0;
    }
}
