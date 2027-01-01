package mail.mcp.sync;

import jakarta.mail.MessagingException;
import mail.mcp.convert.AttachmentText;
import mail.mcp.convert.MarkdownChunker;
import mail.mcp.convert.Pandoc;
import mail.mcp.convert.PandocException;
import mail.mcp.mime.Containers;
import mail.mcp.mime.MimeReader;
import mail.mcp.model.IndexingOptions;
import mail.mcp.model.MessageMeta;
import mail.mcp.model.MessageState;
import mail.mcp.store.MessageStore;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Consumer;

/** Converts downloaded MIME into original attachments and in-memory passages, then updates metadata. */
public final class MessageProcessor {
    private final MessageStore store;
    private final Pandoc pandoc;
    private final IndexingOptions options;
    private final Consumer<String> warning;

    public MessageProcessor(MessageStore store, Pandoc pandoc, IndexingOptions options) {
        this(store, pandoc, options, org.slf4j.LoggerFactory.getLogger(MessageProcessor.class)::warn);
    }

    public MessageProcessor(MessageStore store, Pandoc pandoc, IndexingOptions options, Consumer<String> warning) {
        this.options = options;
        this.warning = warning;
        this.store = store;
        this.pandoc = pandoc;
    }

    IndexingOptions options() { return options; }

    public Processed process(MessageMeta meta) {
        var directory = store.messageDir(meta.key());
        var attachments = directory.resolve(MessageStore.ATTACHMENTS_DIR);
        try {
            if (Files.exists(attachments)) {
                try (var paths = Files.walk(attachments)) {
                    for (var path : paths.sorted(Comparator.reverseOrder()).toList()) { Files.delete(path); }
                }
            }
        } catch (IOException e) { throw new UncheckedIOException(e); }
        final Processed result;
        try {
            result = convert(state(meta, MessageState.CONVERTED, null), true);
        } catch (MessagingException | IOException e) {
            return failed(meta, "MIME parsing failed (" + e.getClass().getSimpleName() + ")");
        } catch (PandocException e) { return failed(meta, e.getMessage()); }
        store.writeMeta(result.meta());
        return result;
    }

    public Processed load(MessageMeta meta) {
        try { return convert(meta, false); }
        catch (MessagingException | IOException | PandocException e) {
            warning.accept("Message original unavailable or conversion failed (" + e.getClass().getSimpleName() + ")");
            return new Processed(meta, null, List.of());
        }
    }

    private Processed convert(MessageMeta meta, boolean extract) throws MessagingException, IOException {
        var directory = store.messageDir(meta.key());
        var attachments = directory.resolve(MessageStore.ATTACHMENTS_DIR);
        var parsed = MimeReader.read(directory.resolve(MessageStore.MESSAGE_FILE), extract ? attachments : null);
        var message = Containers.expand(parsed.message(), attachments, extract);
        String body = parsed.html() ? pandoc.htmlToMarkdown(parsed.body()) : parsed.body();
        var chunks = new ArrayList<>(MarkdownChunker.split(null, body, options.maxChars()));
        for (var attachment : message.attachments()) {
            var path = attachments.resolve(attachment.file());
            if (!Files.isRegularFile(path)) {
                warning.accept("Attachment original unavailable");
                continue;
            }
            AttachmentText.toMarkdown(path, attachment, pandoc, options)
                    .ifPresent(text -> chunks.addAll(MarkdownChunker.split(attachment.file(), text, options.maxChars())));
        }
        return new Processed(meta, message, List.copyOf(chunks));
    }

    private Processed failed(MessageMeta meta, String error) {
        var failed = state(meta, MessageState.FAILED, error);
        store.writeMeta(failed);
        return new Processed(failed, null, List.of());
    }

    private static MessageMeta state(MessageMeta meta, MessageState state, String error) {
        return new MessageMeta(meta.key(), meta.folderKey(), meta.folder(), meta.ref(), meta.size(),
                meta.sha256(), meta.downloadedAt(), state, error, meta.fingerprint(), meta.read(), meta.flagged(),
                meta.stableId(), meta.labels());
    }
}
