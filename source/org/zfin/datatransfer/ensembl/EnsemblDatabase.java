package org.zfin.datatransfer.ensembl;

import org.zfin.datatransfer.ensembl.EnsemblGeneMatcher.ExistingLink;
import org.zfin.datatransfer.ensembl.EnsemblGeneMatcher.ZfinGene;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * JDBC reads of the ZFIN side of the Ensembl load, and the small lookups the loaders share. Reference databases are
 * found by name, never by ZDB ID: the {@code foreign_db_contains} IDs differ between database copies.
 */
final class EnsemblDatabase {

    static final String LOAD_NAME = "Ensembl";

    private EnsemblDatabase() {
    }

    /** What the load needs to know about one assembly in this database. */
    record Assembly(long id, String name, String code, String gcfIdentifier, String geneFdbcont) {
    }

    /** The configuration in {@code load_publication}: the managed set, and the publication new links are attributed to. */
    record Publications(Set<String> managed, String attribution) {
    }

    static List<String[]> query(Connection c, String sql, Object... params) throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (PreparedStatement st = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                st.setObject(i + 1, params[i]);
            }
            try (ResultSet rs = st.executeQuery()) {
                int columns = rs.getMetaData().getColumnCount();
                while (rs.next()) {
                    String[] row = new String[columns];
                    for (int i = 0; i < columns; i++) {
                        row[i] = rs.getString(i + 1);
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    static String single(Connection c, String what, String sql, Object... params) throws SQLException {
        List<String[]> rows = query(c, sql, params);
        if (rows.size() != 1) {
            throw new IllegalStateException("Expected exactly one " + what + " but found " + rows.size());
        }
        return rows.get(0)[0];
    }

    /** {@code GRCz12ab} to {@code z12ab}: the name the frozen files and the reports use. */
    static String code(String assemblyName) {
        return assemblyName.startsWith("GRC") ? assemblyName.substring(3) : assemblyName;
    }

    /** The current assemblies ZFIN loads Ensembl data for: current, with a GenBank identifier and an Ensembl(name) database. */
    static List<Assembly> trackedAssemblies(Connection c) throws SQLException {
        List<Assembly> out = new ArrayList<>();
        for (String[] r : query(c, """
                select a_pk_id, a_name, a_gcf_identifier, fdbcont_zdb_id
                  from assembly
                  join foreign_db on fdb_db_name = 'Ensembl(' || a_name || ')'
                  join foreign_db_contains on fdbcont_fdb_db_id = fdb_db_pk_id and fdbcont_organism_common_name = 'Zebrafish'
                 where a_is_current and a_gcf_identifier is not null
                 order by a_name""")) {
            out.add(new Assembly(Long.parseLong(r[0]), r[1], code(r[1]), r[2], r[3]));
        }
        return out;
    }

    /** The load's publications: every {@code lp_load_managed} row, and the precedence 1 one is where new links go. */
    static Publications publications(Connection c) throws SQLException {
        Set<String> managed = new TreeSet<>();
        String attribution = null;
        for (String[] r : query(c, """
                select lp_pub_zdb_id, lp_precedence from load_publication join load on lp_ld_id = ld_id
                 where ld_name = ? and lp_load_managed order by lp_precedence nulls last, lp_pub_zdb_id""", LOAD_NAME)) {
            managed.add(r[0]);
            if ("1".equals(r[1])) {
                attribution = r[0];
            }
        }
        if (managed.isEmpty()) {
            throw new IllegalStateException("The '" + LOAD_NAME + "' load has no managed publication in load_publication. "
                    + "Add one row (lp_load_managed = true, lp_precedence = 1) for the publication new links are attributed to.");
        }
        if (attribution == null) {
            throw new IllegalStateException("None of the '" + LOAD_NAME + "' load's managed publications has lp_precedence = 1; "
                    + "that one is where new links and transcripts are attributed. Managed: " + managed);
        }
        return new Publications(managed, attribution);
    }

    /** The last Ensembl release processed for an assembly (from the load_file_log of its files), or null. */
    static String lastRelease(Connection c, String accession) throws SQLException {
        String folder = EnsemblDatabase.folderPattern(accession);
        List<String[]> rows = query(c, """
                select max(lfl_release_number) from load_file_log
                 where lfl_load_name = ? and lfl_processed_date is not null and lfl_source like ?""", LOAD_NAME, folder);
        return rows.isEmpty() ? null : rows.get(0)[0];
    }

    /** {@code GCA_052040795.1} to a LIKE pattern for its folder: {@code %/GCA/052/040/795/1/ensembl/%}. */
    static String folderPattern(String accession) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("GCA_(\\d{3})(\\d{3})(\\d{3})\\.(\\d+)").matcher(accession);
        if (!m.matches()) {
            throw new IllegalArgumentException("Not a GenBank assembly accession: " + accession);
        }
        return "%/GCA/" + m.group(1) + "/" + m.group(2) + "/" + m.group(3) + "/" + m.group(4) + "/ensembl/%";
    }

    private static String fdbcont(Connection c, String what, String sql, Object... params) throws SQLException {
        return single(c, what, sql, params);
    }

    /** Reads everything the matcher needs from ZFIN for one assembly, into an {@link EnsemblGeneMatcher.Input}. */
    static EnsemblGeneMatcher.Input matcherInput(Connection c, Assembly assembly, Publications pubs,
                                                 Map<String, String> geneBiotypes, EnsemblXrefFile xref,
                                                 NcbiEnsemblEvidence ncbi, Z11Z12Mapping mapping) throws SQLException {
        String ncbiFdbcont = fdbcont(c, "Zebrafish NCBI Gene reference database", """
                select fdbcont_zdb_id from foreign_db_contains join foreign_db on fdbcont_fdb_db_id = fdb_db_pk_id
                 where fdb_db_name = 'Gene' and fdbcont_organism_common_name = 'Zebrafish'""");
        String uniprotFdbcont = fdbcont(c, "Zebrafish UniProtKB polypeptide reference database", """
                select fdbcont_zdb_id from foreign_db_contains join foreign_db on fdbcont_fdb_db_id = fdb_db_pk_id
                  join foreign_db_data_type on fdbcont_fdbdt_id = fdbdt_pk_id
                 where fdb_db_name = 'UniProtKB' and fdbcont_organism_common_name = 'Zebrafish' and fdbdt_data_type = 'Polypeptide'""");
        String z11Fdbcont = fdbcont(c, "Zebrafish Ensembl(GRCz11) reference database", """
                select fdbcont_zdb_id from foreign_db_contains join foreign_db on fdbcont_fdb_db_id = fdb_db_pk_id
                 where fdb_db_name = 'Ensembl(GRCz11)' and fdbcont_organism_common_name = 'Zebrafish'""");

        Map<String, ZfinGene> genes = new TreeMap<>();
        for (String[] r : query(c, """
                select mrkr_zdb_id, mrkr_abbrev, mrkr_type from marker
                 where mrkr_type in (select mtgrpmem_mrkr_type from marker_type_group_member where mtgrpmem_mrkr_type_group = 'GENEDOM')""")) {
            genes.put(r[0], new ZfinGene(r[0], r[1], r[2]));
        }
        Map<String, String> replaced = new TreeMap<>();
        for (String[] r : query(c, "select zrepld_old_zdb_id, zrepld_new_zdb_id from zdb_replaced_data")) {
            replaced.put(r[0], r[1]);
        }
        Map<String, Set<String>> ncbiIds = byGene(c, ncbiFdbcont);
        Map<String, Set<String>> z11 = byGene(c, z11Fdbcont);
        Map<String, Set<String>> genesByUniprot = new TreeMap<>();
        for (String[] r : query(c, "select dblink_acc_num, dblink_linked_recid from db_link where dblink_fdbcont_zdb_id = ?", uniprotFdbcont)) {
            genesByUniprot.computeIfAbsent(r[0], k -> new TreeSet<>()).add(r[1]);
        }
        List<ExistingLink> links = new ArrayList<>();
        for (Object[] l : existingLinks(c, assembly)) {
            links.add((ExistingLink) l[0]);
        }
        String column = assembly.code();
        return new EnsemblGeneMatcher.Input(assembly.code(), geneBiotypes, xref.zfinIdsByEnsdarg(), xref.uniprotByEnsdarg(), ncbi,
                mapping.evidence(column), mapping.conflicts(column), genes, replaced, ncbiIds, genesByUniprot, z11, links,
                pubs.managed());
    }

    private static Map<String, Set<String>> byGene(Connection c, String fdbcont) throws SQLException {
        Map<String, Set<String>> map = new TreeMap<>();
        for (String[] r : query(c, "select dblink_acc_num, dblink_linked_recid from db_link where dblink_fdbcont_zdb_id = ?", fdbcont)) {
            map.computeIfAbsent(r[1], k -> new TreeSet<>()).add(r[0]);
        }
        return map;
    }

    /** The assembly's Ensembl links: {@code [ExistingLink, dblink ZDB ID]}. */
    static List<Object[]> existingLinks(Connection c, Assembly assembly) throws SQLException {
        List<Object[]> out = new ArrayList<>();
        for (String[] r : query(c, """
                select dblink_acc_num, dblink_linked_recid, dblink_zdb_id,
                       coalesce(string_agg(recattrib_source_zdb_id, '|' order by recattrib_source_zdb_id), '')
                  from db_link left join record_attribution on recattrib_data_zdb_id = dblink_zdb_id
                 where dblink_fdbcont_zdb_id = ?
                 group by dblink_zdb_id, dblink_acc_num, dblink_linked_recid
                 order by dblink_linked_recid, dblink_acc_num""", assembly.geneFdbcont())) {
            Set<String> attributions = new TreeSet<>();
            if (!r[3].isEmpty()) {
                attributions.addAll(List.of(r[3].split("\\|")));
            }
            out.add(new Object[]{new ExistingLink(r[0], r[1], attributions), r[2]});
        }
        return out;
    }
}
