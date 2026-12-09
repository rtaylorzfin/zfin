package org.zfin.datatransfer.ensembl;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What counts as a UniProt conflict. It blocks a match, so the definition is kept in this one class: switching to
 * another one means changing {@link #IN_FORCE}, nothing else. {@link Definition#MIDDLE} is in force (developer's decision,
 * ZFIN-10629); the other two are still evaluated so the report can state how many matches they would block.
 *
 * <p>Wiki cases (A is the candidate gene, B another ZFIN gene): 1 paralog mix-up (A: P999; B: Q111; Ensembl: Q111);
 * 2 several, no overlap (A: P999, P888; B: Q222; Ensembl: Q111, Q222); 3 partial agreement (A: Q111; B: Q222; Ensembl:
 * Q111, Q222); 4 shared accession (A and B both Q111; Ensembl: Q111); 5 A has none (B: Q111; Ensembl: Q111);
 * 6 points nowhere (A: P999; Ensembl: Q111, on no gene); 7 Ensembl lists none.
 *
 * <ul>
 *   <li>{@link Definition#NARROW} (fewest conflicts; cases 1-2): conflict only when the candidate carries at least one
 *   UniProt accession in ZFIN, <b>none</b> of them is in Ensembl's list, <b>and</b> another ZFIN gene carries an
 *   accession from Ensembl's list.</li>
 *   <li>{@link Definition#MIDDLE} (in force; cases 1-4): conflict when the candidate carries at least one UniProt
 *   accession in ZFIN <b>and</b> at least one of Ensembl's accessions is on another ZFIN gene. Whether the candidate also
 *   has one of Ensembl's accessions does not matter.</li>
 *   <li>{@link Definition#ORIGINAL} (the first draft, formerly CURRENT; cases 1, 2 and 5; not a superset of MIDDLE): the ZFIN genes carrying any of
 *   Ensembl's accessions are the "UniProt genes". If there are any and the candidate is not one of them: conflict,
 *   also when the candidate has no UniProt accession.</li>
 * </ul>
 */
public final class UniprotConflictRule {

    public enum Definition {NARROW, MIDDLE, ORIGINAL}

    /** The definition that blocks matches. */
    public static final Definition IN_FORCE = Definition.MIDDLE;

    private UniprotConflictRule() {
    }

    /**
     * @param ensemblAccessions    the accessions Ensembl lists for the ENSDARG
     * @param candidateAccessions  the accessions the candidate gene carries in ZFIN
     * @param uniprotGenes         the (resolved, known) ZFIN genes carrying any of {@code ensemblAccessions}
     */
    public static MatcherState evaluate(Definition definition, String candidate, Collection<String> ensemblAccessions,
                                        Collection<String> candidateAccessions, Set<String> uniprotGenes) {
        if (ensemblAccessions.isEmpty()) {
            return MatcherState.NONE;
        }
        switch (definition) {
            case MIDDLE -> {
                if (candidateAccessions.isEmpty()) {
                    return MatcherState.NONE;
                }
                for (String g : uniprotGenes) {
                    if (!g.equals(candidate)) {
                        return MatcherState.CONFLICT;
                    }
                }
                return uniprotGenes.contains(candidate) ? MatcherState.AGREE : MatcherState.NONE;
            }
            case ORIGINAL -> {
                if (uniprotGenes.isEmpty()) {
                    return MatcherState.NONE;
                }
                return uniprotGenes.contains(candidate) ? MatcherState.AGREE : MatcherState.CONFLICT;
            }
            default -> {
                if (uniprotGenes.isEmpty()) {
                    return MatcherState.NONE;
                }
                if (uniprotGenes.contains(candidate)) {
                    return MatcherState.AGREE;
                }
                if (candidateAccessions.isEmpty()) {
                    return MatcherState.NONE;
                }
                Set<String> theirs = new TreeSet<>(ensemblAccessions);
                for (String a : candidateAccessions) {
                    if (theirs.contains(a)) {
                        return MatcherState.AGREE;
                    }
                }
                return MatcherState.CONFLICT;
            }
        }
    }

    /** The state under every definition, for the report and the per-gene page. */
    public static Map<Definition, MatcherState> evaluateAll(String candidate, Collection<String> ensemblAccessions,
                                                            Collection<String> candidateAccessions, Set<String> uniprotGenes) {
        Map<Definition, MatcherState> out = new java.util.EnumMap<>(Definition.class);
        for (Definition d : Definition.values()) {
            out.put(d, evaluate(d, candidate, ensemblAccessions, candidateAccessions, uniprotGenes));
        }
        return out;
    }

    /** Mirrors {@code EnsemblGeneMatcher.State}; kept separate so this class has no dependency on the matcher. */
    public enum MatcherState {AGREE, NONE, CONFLICT}

    /** The ZFIN UniProt accessions per gene, from accession to genes. */
    static Map<String, Set<String>> invert(Map<String, Set<String>> genesByAccession) {
        Map<String, Set<String>> out = new java.util.TreeMap<>();
        genesByAccession.forEach((acc, genes) -> genes.forEach(g -> out.computeIfAbsent(g, k -> new TreeSet<>()).add(acc)));
        return out;
    }
}
