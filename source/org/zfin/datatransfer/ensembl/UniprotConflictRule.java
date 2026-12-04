package org.zfin.datatransfer.ensembl;

import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * What counts as a UniProt conflict. It blocks a match, so the definition is kept in this one class: switching to
 * another one means changing {@link #IN_FORCE}, nothing else. {@link Definition#STRICT} is in force (developer's decision,
 * ZFIN-10629); {@link Definition#CURRENT}, the first draft, is still evaluated so the report can state its count for the record.
 *
 * <ul>
 *   <li>{@link Definition#CURRENT}: Ensembl lists UniProt accessions for the ENSDARG; the ZFIN genes carrying any of
 *   them are the "UniProt genes". If there are any and the candidate is not one of them: conflict. No accession,
 *   or none that a ZFIN gene carries, is no opinion.</li>
 *   <li>{@link Definition#STRICT}: conflict only when the candidate carries at least one UniProt accession in ZFIN,
 *   <b>none</b> of the candidate's accessions is in Ensembl's list, <b>and</b> at least one other ZFIN gene carries an
 *   accession from Ensembl's list. A candidate with no UniProt accession in ZFIN is never in conflict.</li>
 * </ul>
 */
public final class UniprotConflictRule {

    public enum Definition {CURRENT, STRICT}

    /** The definition that blocks matches. */
    public static final Definition IN_FORCE = Definition.STRICT;

    private UniprotConflictRule() {
    }

    /**
     * @param ensemblAccessions    the accessions Ensembl lists for the ENSDARG
     * @param candidateAccessions  the accessions the candidate gene carries in ZFIN
     * @param uniprotGenes         the (resolved, known) ZFIN genes carrying any of {@code ensemblAccessions}
     */
    public static MatcherState evaluate(Definition definition, String candidate, Collection<String> ensemblAccessions,
                                        Collection<String> candidateAccessions, Set<String> uniprotGenes) {
        if (uniprotGenes.isEmpty()) {
            return MatcherState.NONE;
        }
        if (uniprotGenes.contains(candidate)) {
            return MatcherState.AGREE;
        }
        if (definition == Definition.CURRENT) {
            return MatcherState.CONFLICT;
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

    /** The decision that blocks or not: the state under the definition in force. */
    public static MatcherState decide(MatcherState current, MatcherState strict) {
        return IN_FORCE == Definition.CURRENT ? current : strict;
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
