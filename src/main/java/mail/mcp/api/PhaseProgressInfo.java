package mail.mcp.api;

import io.swagger.v3.oas.annotations.media.Schema;

@Schema(description = "Progress of the current sync phase.")
public record PhaseProgressInfo(
        @Schema(description = "Units completed so far in the current phase.", requiredMode = Schema.RequiredMode.REQUIRED)
        long completed,
        @Schema(description = "Total units expected in the current phase.", requiredMode = Schema.RequiredMode.REQUIRED)
        long total,
        @Schema(description = "Unit of completed and total: bytes, messages, or folders.", requiredMode = Schema.RequiredMode.REQUIRED)
        String unit
) { }
