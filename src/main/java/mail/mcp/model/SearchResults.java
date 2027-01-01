package mail.mcp.model;

import java.util.List;

/** Total, one page of local search hits and the effective mode. */
public record SearchResults(int total, List<SearchHit> hits, String mode, boolean totalIsExact) {
    public SearchResults(int total, List<SearchHit> hits) { this(total, hits, "lexical", true); }
}
