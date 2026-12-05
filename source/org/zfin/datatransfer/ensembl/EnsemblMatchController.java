package org.zfin.datatransfer.ensembl;

import org.hibernate.Session;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.zfin.framework.HibernateUtil;
import org.zfin.marker.Marker;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static org.zfin.repository.RepositoryFactory.getMarkerRepository;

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
        Session session = HibernateUtil.currentSession();
        boolean byEnsdarg = !zdbId.startsWith("ZDB-");
        String key = zdbId;
        String where = byEnsdarg ? "r.ensdarg = :key" : "r.zdbId = :key" + (ensdarg == null ? "" : " and r.ensdarg = :ensdarg");
        var query = session.createQuery("""
                select r.assembly, r.ensdarg, r.zdbId, r.outcome, r.detail, r.source, r.sorting, r.ncbiGeneIds, r.xrefState, r.xrefZfinIds,
                       r.uniprotState, r.uniprotPreviousState, r.uniprotAccessions, r.uniprotZfinIds, r.uniprotAgreesNcbiNotXref,
                       r.geneBiotype, r.zfinType, r.build55Only, r.runDate
                  from EnsemblLoadGeneResult r""" + " where " + where + " order by r.assembly, r.ensdarg", Object[].class)
                .setParameter("key", key);
        if (!byEnsdarg && ensdarg != null) {
            query.setParameter("ensdarg", ensdarg);
        }
        List<String[]> results = new ArrayList<>();
        for (Object[] row : query.list()) {
            String[] values = new String[row.length];
            for (int i = 0; i < row.length; i++) {
                values[i] = row[i] == null ? null : row[i].toString();
            }
            results.add(values);
        }
        String symbol = null;
        List<String[]> links = new ArrayList<>();
        if (!byEnsdarg) {
            Marker marker = getMarkerRepository().getMarkerByID(key);
            symbol = marker == null ? null : marker.getAbbreviation();
            // the gene's Ensembl(...) links, with the publications each is attributed to
            Map<String, Set<String>> sources = new java.util.HashMap<>();
            for (Object[] a : session.createQuery("""
                    select a.dataZdbID, a.sourceZdbID from RecordAttribution a
                     where a.dataZdbID in (select l.zdbID from DBLink l where l.dataZdbID = :key)""", Object[].class)
                    .setParameter("key", key).list()) {
                sources.computeIfAbsent((String) a[0], k -> new TreeSet<>()).add((String) a[1]);
            }
            for (Object[] l : session.createQuery("""
                    select l.referenceDatabase.foreignDB.dbName, l.accessionNumber, l.zdbID
                      from DBLink l where l.dataZdbID = :key and l.referenceDatabase.foreignDB.dbName like 'Ensembl(%'
                     order by 1, 2""", Object[].class)
                    .setParameter("key", key).list()) {
                links.add(new String[]{l[0].toString(), (String) l[1], String.join(", ", sources.getOrDefault((String) l[2], Set.of()))});
            }
        }
        model.addAttribute("key", key);
        model.addAttribute("symbol", symbol);
        model.addAttribute("columns", COLUMNS);
        model.addAttribute("results", results);
        model.addAttribute("links", links);
        return "marker/ensembl-match";
    }
}
