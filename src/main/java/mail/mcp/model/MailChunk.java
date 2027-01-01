package mail.mcp.model;

/** One source-local passage. A null file identifies the message body. */
public record MailChunk(String file, int ordinal, String breadcrumb, String text) { }
