package org.zfin.datatransfer.ensembl;

import org.junit.Test;
import org.zfin.datatransfer.ensembl.UniprotConflictRule.Definition;
import org.zfin.datatransfer.ensembl.UniprotConflictRule.MatcherState;

import java.util.*;

import static org.junit.Assert.assertEquals;

/** The three UniProt conflict definitions against the wiki's seven cases (A is the candidate gene, B another ZFIN gene). */
public class UniprotConflictRuleTest {

    /** zfin: gene to its accessions; ensembl: the accessions Ensembl lists for the ENSDARG. */
    private static MatcherState eval(Definition d, Map<String, Set<String>> zfin, Set<String> ensembl) {
        Set<String> genes = new TreeSet<>();
        zfin.forEach((g, accs) -> {
            if (!Collections.disjoint(accs, ensembl)) {
                genes.add(g);
            }
        });
        return UniprotConflictRule.evaluate(d, "A", ensembl, zfin.getOrDefault("A", Set.of()), genes);
    }

    private void check(String name, Map<String, Set<String>> zfin, Set<String> ensembl,
                       MatcherState narrow, MatcherState middle, MatcherState original) {
        assertEquals(name + " NARROW", narrow, eval(Definition.NARROW, zfin, ensembl));
        assertEquals(name + " MIDDLE", middle, eval(Definition.MIDDLE, zfin, ensembl));
        assertEquals(name + " ORIGINAL", original, eval(Definition.ORIGINAL, zfin, ensembl));
    }

    @Test
    public void case1ParalogMixUp() {
        check("case 1", Map.of("A", Set.of("P999"), "B", Set.of("Q111")), Set.of("Q111"),
                MatcherState.CONFLICT, MatcherState.CONFLICT, MatcherState.CONFLICT);
    }

    @Test
    public void case2SeveralNoOverlap() {
        check("case 2", Map.of("A", Set.of("P999", "P888"), "B", Set.of("Q222")), Set.of("Q111", "Q222"),
                MatcherState.CONFLICT, MatcherState.CONFLICT, MatcherState.CONFLICT);
    }

    @Test
    public void case3PartialAgreement() {
        check("case 3", Map.of("A", Set.of("Q111"), "B", Set.of("Q222")), Set.of("Q111", "Q222"),
                MatcherState.AGREE, MatcherState.CONFLICT, MatcherState.AGREE);
    }

    @Test
    public void case4SharedAccession() {
        check("case 4", Map.of("A", Set.of("Q111"), "B", Set.of("Q111")), Set.of("Q111"),
                MatcherState.AGREE, MatcherState.CONFLICT, MatcherState.AGREE);
    }

    @Test
    public void case5CandidateHasNone() {
        check("case 5", Map.of("B", Set.of("Q111")), Set.of("Q111"),
                MatcherState.NONE, MatcherState.NONE, MatcherState.CONFLICT);
    }

    @Test
    public void case6PointsNowhere() {
        check("case 6", Map.of("A", Set.of("P999")), Set.of("Q111"),
                MatcherState.NONE, MatcherState.NONE, MatcherState.NONE);
    }

    @Test
    public void case7EnsemblListsNone() {
        check("case 7", Map.of("A", Set.of("P999"), "B", Set.of("Q111")), Set.of(),
                MatcherState.NONE, MatcherState.NONE, MatcherState.NONE);
    }

    @Test
    public void agreeWhenOnlyTheCandidateCarriesEnsemblsAccession() {
        check("agree", Map.of("A", Set.of("Q111")), Set.of("Q111"),
                MatcherState.AGREE, MatcherState.AGREE, MatcherState.AGREE);
    }

    @Test
    public void middleIsInForce() {
        assertEquals(Definition.MIDDLE, UniprotConflictRule.IN_FORCE);
    }
}
