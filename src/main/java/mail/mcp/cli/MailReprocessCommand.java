package mail.mcp.cli;

import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.convert.Pandoc;
import mail.mcp.convert.PandocException;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.ModelUnavailableException;
import mail.mcp.index.IndexLockedException;
import mail.mcp.index.MailIndex;
import mail.mcp.model.IndexingOptions;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectFactory;
import tools.jackson.databind.ObjectMapper;

import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/** User-run offline conversion of local MIME files; never constructs a mailbox connection. */
public record MailReprocessCommand(ObjectFactory<ConnectionRegistry> registry, ObjectMapper mapper,
                                   Supplier<Pandoc> pandocLocator, EmbeddingService embeddings,
                                   IndexingOptions options) implements CliCommand {
    public static final String MODE = "mail-reprocess";
    private static final Logger log = LoggerFactory.getLogger(MailReprocessCommand.class);

    @Override public int run(String[] args, PrintStream out) {
        if (args.length != 1 || List.of("--help", "-h").contains(args[0])) {
            out.println("Usage: java -jar mail-mcp-server.jar mail-reprocess <connection>");
            out.println("Offline; processes only messages already on disk.");
            return args.length == 1 ? 0 : 2;
        }
        out.println("Mail reprocess (offline)");
        var selected = CliCommand.select(registry, args[0], out);
        if (selected == null) { return 2; }
        int count = 0;
        int converted = 0;
        Map<String, Integer> failures = new HashMap<>();
        try {
            final Pandoc pandoc;
            try { pandoc = pandocLocator.get(); }
            catch (PandocException e) {
                out.println("RESULT: FAILED (" + Pandoc.NOT_FOUND + ")");
                return 2;
            }
            String version = embeddings.enabled() ? embeddings.vectorVersion() : null;
            MailIndex.requireCompatible(selected.connectionDir(), version, options.maxChars());
            if (embeddings.enabled()) { embeddings.prepareIndexing(); }
            try (var index = MailIndex.openWriter(selected.connectionDir(), false, version, options.maxChars())) {
                var store = new MessageStore(selected.connectionDir(), mapper);
                var processor = new MessageProcessor(store, pandoc, options);
                var embeddingRun = embeddings.newIndexingRun();
                for (String key : store.keys()) {
                    var meta = store.readMeta(key);
                    if (meta.isEmpty()) { continue; }
                    if (!Files.isRegularFile(store.messageDir(key).resolve(MessageStore.MESSAGE_FILE))) {
                        // Retain metadata-only download failures even when a schema change recreated the index.
                        if (meta.orElseThrow().state() == MessageState.FAILED) {
                            index.put(meta.orElseThrow(), null, java.util.List.of());
                        } else {
                            out.println("Message original unavailable");
                        }
                        continue;
                    }
                    var processed = processor.process(meta.orElseThrow());
                    List<float[]> vectors = embeddings.enabled() && processed.message() != null
                            && !processed.chunks().isEmpty()
                            ? embeddingRun.embedOrEmpty(processed.message(), processed.chunks(),
                            type -> log.warn("Embedding failed for one message ({}); indexed its chunks without vectors", type))
                            : null;
                    index.put(processed.meta(), processed.message(), processed.chunks(), vectors);
                    count++;
                    if (processed.meta().state() == MessageState.CONVERTED) { converted++; }
                    else { failures.merge(processed.meta().error(), 1, Integer::sum); }
                    if (options.commitDue(count)) { index.commit(); }
                    if (count % 1_000 == 0) { out.println("  " + count + " messages processed"); }
                }
                index.commit();
                if (embeddings.enabled()) {
                    var stats = embeddingRun.stats();
                    out.println("  Embedded " + stats.embedded() + " chunks (" + stats.truncated() + " truncated)");
                }
            }
        } catch (ModelUnavailableException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 1;
        } catch (MailIndex.SettingsMismatchException e) {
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
        failures.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()
                .thenComparing(Map.Entry.comparingByKey()))
                .forEach(entry -> out.println("  failed: " + entry.getKey() + ": " + entry.getValue()));
        out.println("RESULT: OK (" + count + " messages, " + converted + " converted, "
                + (count - converted) + " failed)");
        return 0;
    }
}
