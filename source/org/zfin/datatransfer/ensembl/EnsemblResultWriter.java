package org.zfin.datatransfer.ensembl;

import org.zfin.datatransfer.ensembl.EnsemblGeneMatcher.*;

import org.hibernate.Session;
import org.zfin.framework.HibernateUtil;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Step 7b: fills {@code ensembl_load_gene_result}, what the run decided for each ENSDARG and ZFIN gene, which the
 * per-gene page reads. A committed run replaces the rows of its assembly (a dry run is rolled back with everything
 * else). Rows: every candidate pair; every existing link that was removed or is manual; and every ENSDARG that
 * Ensembl's xref gives a ZFIN gene but that has no candidate and no link ({@code NO_NCBI_CANDIDATE}).
 */
final class EnsemblResultWriter {

    private EnsemblResultWriter() {
    }

    static int write(EnsemblDatabase.AssemblyInfo assembly, EnsemblGeneMatcher.Input input, Result result,
                     EnsemblXrefFile xref) {
        Session session = HibernateUtil.currentSession();
        session.createMutationQuery("delete from EnsemblLoadGeneResult where assembly = :assembly")
                .setParameter("assembly", assembly.code())
                .executeUpdate();
        Map<String, Set<String>> ncbiIds = new TreeMap<>();
        EnsemblGeneMatcher.Resolver ids = new EnsemblGeneMatcher.Resolver(input);
        input.zfinNcbiIds().forEach((g, v) -> ncbiIds.computeIfAbsent(ids.resolve(g), k -> new TreeSet<>()).addAll(v));
        // a JDBC batch, not entities: the key is an identity column, which Hibernate cannot batch (see EnsemblLoadGeneResult)
        int[] rows = {0};
        session.doWork(c -> {
            try {
                rows[0] = insert(c, assembly, input, result, xref, ids, ncbiIds);
            } catch (SQLException e) {
                throw new RuntimeException(e);
            }
        });
        return rows[0];
    }

    private static int insert(Connection c, EnsemblDatabase.AssemblyInfo assembly, EnsemblGeneMatcher.Input input, Result result,
                              EnsemblXrefFile xref, EnsemblGeneMatcher.Resolver ids, Map<String, Set<String>> ncbiIds) throws SQLException {
        int rows = 0;
        Set<String> seenEnsdargs = new HashSet<>();
        try (PreparedStatement ins = c.prepareStatement("""
                insert into ensembl_load_gene_result (elgr_assembly, elgr_ensdarg, elgr_zdb_id, elgr_outcome, elgr_detail,
                    elgr_source, elgr_sorting, elgr_ncbi_gene_ids, elgr_xref_state, elgr_xref_zfin_ids, elgr_uniprot_state,
                    elgr_uniprot_previous_state, elgr_uniprot_accessions, elgr_uniprot_zfin_ids,
                    elgr_uniprot_agrees_ncbi_not_xref, elgr_gene_biotype, elgr_zfin_type, elgr_build55_only)
                values (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""")) {
            for (PairResult p : result.pairs()) {
                seenEnsdargs.add(p.ensdarg());
                String detail = p.blockedBy() == null ? "" : "manual link: " + p.blockedBy();
                row(ins, assembly, p.ensdarg(), p.zdbId(), p.outcome().name(), detail, p.source().name(), p.sorting().name(),
                        String.join("|", ncbiIds.getOrDefault(p.zdbId(), Set.of())), p.xref().name(), String.join("|", p.xrefGenes()),
                        p.uniprot().name(), p.uniprotByDefinition().toString(),
                        String.join("|", input.xrefUniprot().getOrDefault(p.ensdarg(), Set.of())), String.join("|", p.uniprotGenes()),
                        p.uniprotAgreesWithNcbiNotXref(), input.geneBiotypes().get(p.ensdarg()),
                        input.zfinGenes().get(p.zdbId()) == null ? null : input.zfinGenes().get(p.zdbId()).type(), p.build55Only());
                rows++;
            }
            for (LinkResult l : result.links()) {
                seenEnsdargs.add(l.ensdarg());
                if (l.outcome() == LinkOutcome.ALREADY_LOADED || l.outcome() == LinkOutcome.KEPT_Z11_BRIDGE) {
                    continue;
                }
                String outcome = l.outcome() == LinkOutcome.REMOVED ? "REMOVED_" + l.reason() : l.outcome().name();
                String detail = (l.kind() + " link, attributions " + String.join("|", l.attributions())
                        + (l.action() == Action.NONE ? "" : ", action " + l.action())
                        + (l.disagreeing().isEmpty() ? "" : ", disagreeing " + String.join("|", l.disagreeing())));
                ZfinGene g = input.zfinGenes().get(l.zdbId());
                row(ins, assembly, l.ensdarg(), l.zdbId(), outcome, detail, l.source() == null ? null : l.source().name(), null,
                        String.join("|", ncbiIds.getOrDefault(l.zdbId(), Set.of())), null,
                        String.join("|", ids.genes(input.xrefZfinGenes().get(l.ensdarg()))), null, null,
                        String.join("|", input.xrefUniprot().getOrDefault(l.ensdarg(), Set.of())), null, false,
                        input.geneBiotypes().get(l.ensdarg()), g == null ? null : g.type(), l.build55Only());
                rows++;
            }
            for (Map.Entry<String, Set<String>> x : xref.zfinIdsByEnsdarg().entrySet()) {
                if (seenEnsdargs.contains(x.getKey()) || !input.geneBiotypes().containsKey(x.getKey())) {
                    continue;
                }
                Set<String> genes = ids.genes(x.getValue());
                if (genes.isEmpty()) {
                    continue;
                }
                row(ins, assembly, x.getKey(), null, "NO_NCBI_CANDIDATE", "Ensembl's xref names a ZFIN gene, but NCBI and the z11 bridge give this ENSDARG to none",
                        null, null, "", "NONE", String.join("|", genes), null, null,
                        String.join("|", input.xrefUniprot().getOrDefault(x.getKey(), Set.of())), "", false,
                        input.geneBiotypes().get(x.getKey()), null, false);
                rows++;
            }
            ins.executeBatch();
        }
        return rows;
    }

    private static void row(PreparedStatement ins, EnsemblDatabase.AssemblyInfo a, String ensdarg, String zdb, String outcome,
                            String detail, String source, String sorting, String ncbi, String xrefState, String xrefIds,
                            String uniprotState, String strict, String accessions, String uniprotIds, boolean agrees,
                            String biotype, String zfinType, boolean b55) throws SQLException {
        Object[] v = {a.code(), ensdarg, zdb, outcome, detail, source, sorting, ncbi, xrefState, xrefIds, uniprotState, strict,
                accessions, uniprotIds, agrees, biotype, zfinType, b55};
        for (int i = 0; i < v.length; i++) {
            ins.setObject(i + 1, v[i]);
        }
        ins.addBatch();
    }
}
