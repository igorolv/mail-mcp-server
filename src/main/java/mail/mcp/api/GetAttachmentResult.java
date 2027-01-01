package mail.mcp.api;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "An attachment and a chunk of its text.")
public record GetAttachmentResult(
        @Schema(description = "Message key.", requiredMode = Schema.RequiredMode.REQUIRED)
        String key,
        @Schema(description = "Attachment file, as requested.", requiredMode = Schema.RequiredMode.REQUIRED)
        String file,
        @Schema(description = "Original file name.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String name,
        @Schema(description = "MIME type, e.g. application/pdf.", requiredMode = Schema.RequiredMode.REQUIRED)
        String contentType,
        @Schema(description = "Size in bytes.", requiredMode = Schema.RequiredMode.REQUIRED)
        long size,
        @Schema(description = "Absolute path of the original file; absent when it is not saved.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String path,
        @Schema(description = "Chunk of the saved extracted text as Markdown; [redacted:<kind>] marks a hidden " +
                "secret. Absent when extracted text is unavailable; the original attachment may still " +
                "have content and be available at path.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String text,
        @Schema(description = "Zero-based source chunk.", requiredMode = Schema.RequiredMode.REQUIRED)
        int chunk,
        @Schema(description = "Number of indexed text chunks, zero if unavailable.", requiredMode = Schema.RequiredMode.REQUIRED)
        int totalChunks,
        @Schema(description = "Pass as chunk to continue, absent at the end.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        Integer nextChunk,
        @Schema(description = "Markdown heading path.", nullable = true, requiredMode = Schema.RequiredMode.NOT_REQUIRED)
        String breadcrumb
) { }
