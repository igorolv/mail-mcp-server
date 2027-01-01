package mail.mcp.cli;

import mail.mcp.connections.ConnectionRegistry;
import mail.mcp.connections.SecretUnavailableException;
import mail.mcp.convert.Pandoc;
import mail.mcp.convert.PandocException;
import mail.mcp.embedding.EmbeddingService;
import mail.mcp.embedding.EmbeddingStats;
import mail.mcp.embedding.ModelUnavailableException;
import mail.mcp.index.IndexLockedException;
import mail.mcp.index.MailIndex;
import mail.mcp.model.FolderProgress;
import mail.mcp.model.IndexingOptions;
import mail.mcp.source.ews.EwsAuthenticationException;
import mail.mcp.source.ews.EwsException;
import mail.mcp.source.imap.ImapException;
import mail.mcp.source.oauth.OAuthException;
import mail.mcp.store.MessageStore;
import mail.mcp.sync.MessageProcessor;
import mail.mcp.sync.SyncErrors;
import mail.mcp.sync.SyncListener;
import mail.mcp.sync.SyncRunner;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectFactory;
import tools.jackson.databind.ObjectMapper;

import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/** User-run only: synchronize one connection into local message directories and the catalog. */
public record MailSyncCommand(ObjectFactory<ConnectionRegistry> registry, ObjectMapper mapper,
                              Supplier<Pandoc> pandocLocator, EmbeddingService embeddings,
                              IndexingOptions options) implements CliCommand {
    public static final String MODE = "mail-sync";

    /**
     * Local and unexpected failures print only their class on stdout; the stack trace goes to
     * stderr so a user can send it. The logger is looked up here, after the CLI configuration is set.
     */
    private static void logFailure(RuntimeException e) {
        LoggerFactory.getLogger(MailSyncCommand.class).warn("Sync failed", e);
    }

    @Override public int run(String[] args, PrintStream out) {
        if (args.length != 1 || List.of("--help", "-h").contains(args[0])) {
            out.println("Usage: java -jar mail-mcp-server.jar mail-sync <connection>");
            out.println("Run by the user only; signs in to a real mailbox.");
            return args.length == 1 ? 0 : 2;
        }
        out.println("Mail sync (read-only; one sign-in attempt)");
        var selected = CliCommand.select(registry, args[0], out);
        if (selected == null) { return 2; }
        out.println("Connection: " + selected.name() + " (" + selected.type().id() + ", "
                + selected.auth().id() + "; address and credentials hidden)");
        List<FolderProgress> done = new ArrayList<>();
        final Pandoc pandoc;
        try { pandoc = pandocLocator.get(); }
        catch (PandocException e) {
            out.println("RESULT: FAILED (" + Pandoc.NOT_FOUND + ")");
            return 2;
        }
        try {
            String expectedVersion = embeddings.enabled() ? embeddings.vectorVersion() : null;
            MailIndex.requireCompatible(selected.connectionDir(), expectedVersion, options.maxChars());
            if (embeddings.enabled()) {
                out.println("  Preparing embedding model");
                embeddings.prepareIndexing();
            }
            var connection = registry.getObject().resolve(selected.name());
            try (MailIndex index = MailIndex.openWriter(selected.connectionDir(), false, expectedVersion, options.maxChars());
                 var source = connection.openSource()) {
                var store = new MessageStore(selected.connectionDir(), mapper);
                new SyncRunner(store, index, source, new MessageProcessor(store, pandoc, options), embeddings)
                        .run(new SyncListener() {
                    @Override public void checkingLocal(boolean full) {
                        out.println(full ? "  Checking every saved message against the index (last run not recorded as completed)"
                                : "  Checking saved messages against the index");
                    }
                    @Override public void checked(int count) {
                        if (count % 10_000 == 0) { out.println("  " + count + " saved messages checked"); }
                    }
                    @Override public void restored(int count) {
                        if (count % 1_000 == 0) { out.println("  " + count + " messages indexed"); }
                    }
                    @Override public void signingIn() { out.println("  Signing in and listing folders"); }
                    @Override public void checkingFolders(int folders) {
                        out.println("  Checking changes: " + folders + " folders");
                    }
                    @Override public void changes(String path, int added, int removed) {
                        out.println("  " + path + ": " + added + " new, " + removed + " gone");
                    }
                    @Override public void applyingChanges() { out.println("  Applying moves and flag changes"); }
                    @Override public void progress(FolderProgress progress) {
                        out.println("  " + progress.path() + ": " + progress.downloaded() + " downloaded, "
                                + progress.failed() + " failed, " + progress.removed() + " removed"
                                + (progress.reset() ? ", folder reset" : "")
                                + (progress.gone() ? ", gone from the server during the run" : "")
                                + (progress.done() ? "" : " (in progress)"));
                        if (progress.done()) { done.add(progress); }
                    }
                    @Override public void embeddingSummary(EmbeddingStats stats) {
                        if (embeddings.enabled()) {
                            out.println("  Embedded " + stats.embedded() + " chunks (" + stats.truncated() + " truncated)");
                        }
                    }
                });
            }
        } catch (ModelUnavailableException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 1;
        } catch (MailIndex.SettingsMismatchException e) {
            out.println("RESULT: FAILED (" + e.getMessage() + ")");
            return 1;
        } catch (IndexLockedException e) {
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 5;
        } catch (OAuthException | SecretUnavailableException e) {
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 2;
        } catch (ImapException e) {
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return e.kind() == ImapException.Kind.AUTHENTICATION ? 3 : 4;
        } catch (EwsAuthenticationException e) {
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 3;
        } catch (EwsException e) {
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 4;
        } catch (UncheckedIOException e) {
            logFailure(e);
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 4;
        } catch (RuntimeException e) {
            logFailure(e);
            out.println("RESULT: FAILED (" + SyncErrors.describe(e) + ")");
            return 1;
        }
        out.println("RESULT: OK (" + done.size() + " folders, "
                + done.stream().mapToInt(FolderProgress::downloaded).sum() + " downloaded, "
                + done.stream().mapToInt(FolderProgress::failed).sum() + " failed, "
                + done.stream().mapToInt(FolderProgress::removed).sum() + " removed)");
        return 0;
    }
}
