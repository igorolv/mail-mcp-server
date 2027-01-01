package mail.mcp.model;

/** Bounded progress counters for the current sync phase. */
public record PhaseProgress(long completed, long total, String unit) { }
