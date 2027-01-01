package mail.mcp.sync;

import mail.mcp.model.MailChunk;
import mail.mcp.model.MailMessage;
import mail.mcp.model.MessageMeta;

import java.util.List;

/** Conversion result ready for indexing; no message or chunks on failure. */
public record Processed(MessageMeta meta, MailMessage message, List<MailChunk> chunks) { }
