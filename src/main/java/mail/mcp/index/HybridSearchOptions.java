package mail.mcp.index;

/** Limits on nearest neighbors, grouped ranks and displayed semantic context. */
public record HybridSearchOptions(int vectorCandidates, int branchGroups, int fusedGroups, int rrfK,
                                  int semanticSnippetChars) {
    public HybridSearchOptions {
        if (vectorCandidates < 1 || branchGroups < 1 || fusedGroups < 1 || rrfK < 0 || semanticSnippetChars < 1) {
            throw new IllegalArgumentException("Search limits must be positive and rrf-k must be nonnegative");
        }
    }

    double contribution(int rank) { return 1.0 / ((double) rrfK + rank); }
}
