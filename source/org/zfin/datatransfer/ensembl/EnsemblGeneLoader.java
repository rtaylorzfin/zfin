package org.zfin.datatransfer.ensembl;

import org.zfin.datatransfer.ensembl.EnsemblGeneMatcher.*;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * Step 5 of the Ensembl load: applies a {@link EnsemblGeneMatcher.Result} to the assembly's {@code db_link}s. Adds the
 * new links (with their {@code db_link_assembly} row and the attribution), removes the links the load owns that are
 * no longer supported, takes only the load's attribution off a link that also carries a manual one, and adds the
 * load's attribution to a manual link that everything confirms. It never removes a manual link. The caller checks the
 * removal cap first and owns the transaction.
 */
final class EnsemblGeneLoader {

    /** What was done, for the summary; each is a count of links. */
    record Counts(int added, int removed, int attributionRemoved, int attributionAdded, int assemblyRowsAdded) {
    }

    private EnsemblGeneLoader() {
    }

    static Counts apply(Connection c, EnsemblDatabase.Assembly assembly, EnsemblDatabase.Publications pubs,
                        EnsemblGeneMatcher.Result result) throws SQLException {
        Map<String, String> dblinkByPair = new HashMap<>();
        for (Object[] l : EnsemblDatabase.existingLinks(c, assembly)) {
            ExistingLink link = (ExistingLink) l[0];
            dblinkByPair.put(link.ensdarg() + "|" + link.zdbId(), (String) l[1]);
        }
        Set<String> assemblyLinks = new HashSet<>();
        for (String[] r : EnsemblDatabase.query(c, "select dbla_dblink_zdb_id from db_link_assembly where dbla_a_pk_id = ?", assembly.id())) {
            assemblyLinks.add(r[0]);
        }
        Set<String> attributed = new HashSet<>();
        for (String[] r : EnsemblDatabase.query(c, "select recattrib_data_zdb_id from record_attribution where recattrib_source_zdb_id = ? and recattrib_source_type = 'standard'", pubs.attribution())) {
            attributed.add(r[0]);
        }
        int added = 0, removed = 0, attributionRemoved = 0, attributionAdded = 0, assemblyRows = 0;
        try (PreparedStatement newId = c.prepareStatement("select get_id_and_insert_active_data('DBLINK')");
             PreparedStatement insLink = c.prepareStatement("""
                     insert into db_link (dblink_linked_recid, dblink_acc_num, dblink_zdb_id, dblink_fdbcont_zdb_id)
                     values (?, ?, ?, ?)""");
             PreparedStatement insAssembly = c.prepareStatement("insert into db_link_assembly (dbla_dblink_zdb_id, dbla_a_pk_id) values (?, ?)");
             PreparedStatement insAttribution = c.prepareStatement("insert into record_attribution (recattrib_data_zdb_id, recattrib_source_zdb_id) values (?, ?)");
             PreparedStatement delLink = c.prepareStatement("delete from zdb_active_data where zactvd_zdb_id = ?");
             PreparedStatement delAttribution = c.prepareStatement("delete from record_attribution where recattrib_data_zdb_id = ? and recattrib_source_zdb_id = any (?)")) {

            for (LinkResult l : result.links()) {
                String id = dblinkByPair.get(l.ensdarg() + "|" + l.zdbId());
                switch (l.action()) {
                    case REMOVE_LINK -> {
                        delLink.setString(1, id);
                        delLink.executeUpdate();
                        removed++;
                    }
                    case REMOVE_LOAD_ATTRIBUTION -> {
                        delAttribution.setString(1, id);
                        delAttribution.setArray(2, c.createArrayOf("text", pubs.managed().toArray()));
                        delAttribution.executeUpdate();
                        attributionRemoved++;
                    }
                    case ADD_LOAD_ATTRIBUTION -> {
                        if (attributed.add(id)) {
                            insAttribution.setString(1, id);
                            insAttribution.setString(2, pubs.attribution());
                            insAttribution.executeUpdate();
                            attributionAdded++;
                        }
                    }
                    default -> {
                    }
                }
                // a kept or confirmed link must be tied to the assembly
                boolean keeps = l.action() == Action.NONE || l.action() == Action.ADD_LOAD_ATTRIBUTION;
                boolean supported = l.outcome() == LinkOutcome.ALREADY_LOADED || l.outcome() == LinkOutcome.KEPT_Z11_BRIDGE
                        || l.outcome() == LinkOutcome.MANUAL_LINK_CONFIRMED;
                if (keeps && supported && assemblyLinks.add(id)) {
                    insAssembly.setString(1, id);
                    insAssembly.setLong(2, assembly.id());
                    insAssembly.executeUpdate();
                    assemblyRows++;
                }
            }
            for (PairResult p : result.additions()) {
                String id;
                newId.execute();
                try (ResultSet rs = newId.getResultSet()) {
                    rs.next();
                    id = rs.getString(1);
                }
                insLink.setString(1, p.zdbId());
                insLink.setString(2, p.ensdarg());
                insLink.setString(3, id);
                insLink.setString(4, assembly.geneFdbcont());
                insLink.executeUpdate();
                insAssembly.setString(1, id);
                insAssembly.setLong(2, assembly.id());
                insAssembly.executeUpdate();
                insAttribution.setString(1, id);
                insAttribution.setString(2, pubs.attribution());
                insAttribution.executeUpdate();
                added++;
            }
        }
        return new Counts(added, removed, attributionRemoved, attributionAdded, assemblyRows);
    }
}
