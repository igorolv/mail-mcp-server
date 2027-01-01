package mail.mcp.model;

import java.util.List;

/** A scored card with optional source-local passage coordinates. */
public record SearchHit(MessageCard card, float score, String snippet, Integer snippetChunk, String breadcrumb,
                        String snippetAttachmentFile, String snippetAttachmentName, List<MessageCopy> copies) { }
