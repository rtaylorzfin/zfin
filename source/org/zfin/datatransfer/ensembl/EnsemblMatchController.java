package org.zfin.datatransfer.ensembl;

import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.zfin.framework.HibernateUtil;

import java.util.ArrayList;
import java.util.List;

/**
 * Curator page: what the last Ensembl load decided for one ZFIN gene (or one ENSDARG) and why. Reads
 * {@code ensembl_load_gene_result}, written by the load, plus the gene's current Ensembl links. Linked from the
 * load report. Root access (see security.xml).
 */
@Controller
@RequestMapping("/marker")
public class EnsemblMatchController {

    static final String[] COLUMNS = {"elgr_assembly", "elgr_ensdarg", "elgr_zdb_id", "elgr_outcome", "elgr_detail", "elgr_source",
            "elgr_sorting", "elgr_ncbi_gene_ids", "elgr_xref_state", "elgr_xref_zfin_ids", "elgr_uniprot_state",
            "elgr_uniprot_previous_state", "elgr_uniprot_accessions", "elgr_uniprot_zfin_ids", "elgr_uniprot_agrees_ncbi_not_xref",
            "elgr_gene_biotype", "elgr_zfin_type", "elgr_build55_only", "elgr_run_date"};

    @RequestMapping("/ensembl-match/{zdbId}")
    public String forGene(@PathVariable String zdbId, @RequestParam(required = false) String ensdarg, Model model) {
        List<String[]> results = new ArrayList<>();
        List<String[]> links = new ArrayList<>();
        String[] symbol = new String[1];
        boolean byEnsdarg = !zdbId.startsWith("ZDB-");
        String key = byEnsdarg ? zdbId : zdbId;
        HibernateUtil.currentSession().doWork(c -> {
            String where = byEnsdarg ? "elgr_ensdarg = ?" : "elgr_zdb_id = ?" + (ensdarg == null ? "" : " and elgr_ensdarg = ?");
            Object[] params = (byEnsdarg || ensdarg == null) ? new Object[]{key} : new Object[]{key, ensdarg};
            try {
                results.addAll(EnsemblDatabase.query(c, "select " + String.join(",", COLUMNS) + " from ensembl_load_gene_result where "
                        + where + " order by elgr_assembly, elgr_ensdarg", params));
                if (!byEnsdarg) {
                    List<String[]> s = EnsemblDatabase.query(c, "select mrkr_abbrev from marker where mrkr_zdb_id = ?", key);
                    symbol[0] = s.isEmpty() ? null : s.get(0)[0];
                    links.addAll(EnsemblDatabase.query(c, """
                            select fdb_db_name, dblink_acc_num,
                                   coalesce((select string_agg(recattrib_source_zdb_id, ', ' order by recattrib_source_zdb_id)
                                               from record_attribution where recattrib_data_zdb_id = dblink_zdb_id), '')
                              from db_link join foreign_db_contains on fdbcont_zdb_id = dblink_fdbcont_zdb_id
                                           join foreign_db on fdbcont_fdb_db_id = fdb_db_pk_id
                             where dblink_linked_recid = ? and fdb_db_name like 'Ensembl(%'
                             order by 1, 2""", key));
                }
            } catch (java.sql.SQLException e) {
                throw new RuntimeException(e);
            }
        });
        model.addAttribute("key", key);
        model.addAttribute("symbol", symbol[0]);
        model.addAttribute("columns", COLUMNS);
        model.addAttribute("results", results);
        model.addAttribute("links", links);
        return "marker/ensembl-match";
    }
}
