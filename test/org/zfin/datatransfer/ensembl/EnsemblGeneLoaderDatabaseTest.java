package org.zfin.datatransfer.ensembl;

import org.junit.Test;
import org.zfin.AbstractDatabaseTest;
import org.zfin.datatransfer.ensembl.EnsemblGeneMatcher.*;
import org.zfin.framework.HibernateUtil;

import java.sql.Connection;
import java.util.*;

import static org.junit.Assert.*;

/**
 * The gene-link writer against the real schema (needs the database; everything is rolled back by the base class).
 * Uses real genes and made-up ENSDARGs on GRCz12ab. Registered in org.zfin.DbUnitTests, which CI does not run:
 * {@code gradle test -Psuite=DbUnitTests}.
 */
public class EnsemblGeneLoaderDatabaseTest extends AbstractDatabaseTest {

    private static final String CURATION = "ZDB-PUB-020723-5";
    private static final String OWNED_ENSDARG = "ENSDARG00000990001";
    private static final String MANUAL_ENSDARG = "ENSDARG00000990002";
    private static final String MIXED_ENSDARG = "ENSDARG00000990003";
    private static final String NEW_ENSDARG = "ENSDARG00000990004";

    private interface Work {
        void run(Connection c) throws Exception;
    }

    private static void work(Work w) {
        HibernateUtil.currentSession().doWork(c -> {
            try {
                w.run(c);
            } catch (RuntimeException | java.sql.SQLException e) {
                throw new RuntimeException(e);
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    private static EnsemblDatabase.AssemblyInfo z12ab(Connection c) throws Exception {
        return EnsemblDatabase.trackedAssemblies().stream().filter(a -> a.code().equals("z12ab")).findFirst().orElseThrow();
    }

    private static String insertLink(Connection c, EnsemblDatabase.AssemblyInfo a, String gene, String ensdarg, String... pubs) throws Exception {
        String id = single(c, "id", "select get_id_and_insert_active_data('DBLINK')");
        try (var s = c.prepareStatement("insert into db_link (dblink_linked_recid, dblink_acc_num, dblink_zdb_id, dblink_fdbcont_zdb_id) values (?,?,?,?)")) {
            s.setString(1, gene);
            s.setString(2, ensdarg);
            s.setString(3, id);
            s.setString(4, a.geneFdbcont());
            s.executeUpdate();
        }
        try (var s = c.prepareStatement("insert into db_link_assembly (dbla_dblink_zdb_id, dbla_a_pk_id) values (?,?)")) {
            s.setString(1, id);
            s.setLong(2, a.id());
            s.executeUpdate();
        }
        for (String pub : pubs) {
            try (var s = c.prepareStatement("insert into record_attribution (recattrib_data_zdb_id, recattrib_source_zdb_id) values (?,?)")) {
                s.setString(1, id);
                s.setString(2, pub);
                s.executeUpdate();
            }
        }
        return id;
    }

    private static List<String[]> query(Connection c, String sql, Object... params) throws Exception {
        List<String[]> rows = new ArrayList<>();
        try (var st = c.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                st.setObject(i + 1, params[i]);
            }
            try (var rs = st.executeQuery()) {
                while (rs.next()) {
                    String[] row = new String[rs.getMetaData().getColumnCount()];
                    for (int i = 0; i < row.length; i++) {
                        row[i] = rs.getString(i + 1);
                    }
                    rows.add(row);
                }
            }
        }
        return rows;
    }

    private static String single(Connection c, String what, String sql, Object... params) throws Exception {
        List<String[]> rows = query(c, sql, params);
        assertEquals(what, 1, rows.size());
        return rows.get(0)[0];
    }

    private static int count(Connection c, String sql, Object... params) throws Exception {
        return Integer.parseInt(single(c, "count", sql, params));
    }

    /** Four real genes with no GRCz12ab link. */
    private static List<String> freeGenes(Connection c, EnsemblDatabase.AssemblyInfo a) throws Exception {
        List<String> genes = new ArrayList<>();
        for (String[] r : query(c, """
                select mrkr_zdb_id from marker where mrkr_type = 'GENE'
                   and not exists (select 1 from db_link where dblink_linked_recid = mrkr_zdb_id and dblink_fdbcont_zdb_id = ?)
                 order by mrkr_zdb_id limit 4""", a.geneFdbcont())) {
            genes.add(r[0]);
        }
        assertEquals(4, genes.size());
        return genes;
    }

    /** Matcher input where the four test genes are the only ones: gene 4 has a clean NCBI pair, the other three nothing. */
    private static Input input(EnsemblDatabase.Publications pubs, List<String> genes, List<ExistingLink> links) {
        Map<String, ZfinGene> zfin = new TreeMap<>();
        genes.forEach(g -> zfin.put(g, new ZfinGene(g, g, "GENE")));
        Map<String, String> biotypes = new TreeMap<>();
        for (ExistingLink l : links) {
            biotypes.put(l.ensdarg(), "protein_coding");
        }
        biotypes.put(NEW_ENSDARG, "protein_coding");
        return new Input("z12ab", biotypes, Map.of(), Map.of(),
                new NcbiEnsemblEvidence(Map.of("990004", Set.of(NEW_ENSDARG)), Set.of(), "test"),
                Map.of(), Map.of(), zfin, Map.of(), Map.of(genes.get(3), Set.of("990004")), Map.of(), Map.of(),
                links, pubs.managed());
    }

    @Test
    public void addsRemovesAndKeepsAsTheRuleSays() {
        work(c -> {
            EnsemblDatabase.AssemblyInfo a = z12ab(c);
            EnsemblDatabase.Publications pubs = EnsemblDatabase.publications();
            String owned = pubs.attribution();
            List<String> g = freeGenes(c, a);
            String ownedId = insertLink(c, a, g.get(0), OWNED_ENSDARG, owned);
            String manualId = insertLink(c, a, g.get(1), MANUAL_ENSDARG, CURATION);
            String mixedId = insertLink(c, a, g.get(2), MIXED_ENSDARG, owned, CURATION);
            List<ExistingLink> links = List.of(
                    new ExistingLink(OWNED_ENSDARG, g.get(0), Set.of(owned)),
                    new ExistingLink(MANUAL_ENSDARG, g.get(1), Set.of(CURATION)),
                    new ExistingLink(MIXED_ENSDARG, g.get(2), new TreeSet<>(Set.of(owned, CURATION))));

            Result result = EnsemblGeneMatcher.match(input(pubs, g, links));
            assertEquals("the owned link and the managed half of the mixed link", 2, result.removals().size());
            assertEquals(2, result.ownedLinks());
            assertEquals(1, result.additions().size());

            EnsemblGeneLoader.Counts counts = EnsemblGeneLoader.apply(a, pubs, result);
            assertEquals(1, counts.added());
            assertEquals(1, counts.removed());
            assertEquals(1, counts.attributionRemoved());

            assertEquals("owned link is gone", 0, count(c, "select count(*) from db_link where dblink_zdb_id = ?", ownedId));
            assertEquals("manual link survives", 1, count(c, "select count(*) from db_link where dblink_zdb_id = ?", manualId));
            assertEquals("manual link keeps its attribution", 1, count(c,
                    "select count(*) from record_attribution where recattrib_data_zdb_id = ? and recattrib_source_zdb_id = ?", manualId, CURATION));
            assertEquals("mixed link survives", 1, count(c, "select count(*) from db_link where dblink_zdb_id = ?", mixedId));
            assertEquals("mixed link loses only the managed attribution", 0, count(c,
                    "select count(*) from record_attribution where recattrib_data_zdb_id = ? and recattrib_source_zdb_id = ?", mixedId, owned));
            assertEquals("mixed link keeps the manual attribution", 1, count(c,
                    "select count(*) from record_attribution where recattrib_data_zdb_id = ? and recattrib_source_zdb_id = ?", mixedId, CURATION));
            assertEquals("new link, attributed and tied to the assembly", 1, count(c, """
                    select count(*) from db_link join db_link_assembly on dbla_dblink_zdb_id = dblink_zdb_id
                      join record_attribution on recattrib_data_zdb_id = dblink_zdb_id
                     where dblink_acc_num = ? and dblink_linked_recid = ? and dbla_a_pk_id = ? and recattrib_source_zdb_id = ?""",
                    NEW_ENSDARG, g.get(3), a.id(), owned));
        });
    }

    @Test
    public void ownedLinkIsRemovedWhenAManualLinkIsAddedOnAnotherGene() {
        work(c -> {
            EnsemblDatabase.AssemblyInfo a = z12ab(c);
            EnsemblDatabase.Publications pubs = EnsemblDatabase.publications();
            String owned = pubs.attribution();
            List<String> g = freeGenes(c, a);
            // the load owns (ENSDARG 1, gene 0); a curator then links the same ENSDARG to gene 1
            String ownedId = insertLink(c, a, g.get(0), OWNED_ENSDARG, owned);
            String manualId = insertLink(c, a, g.get(1), OWNED_ENSDARG, CURATION);
            List<ExistingLink> links = List.of(new ExistingLink(OWNED_ENSDARG, g.get(0), Set.of(owned)),
                    new ExistingLink(OWNED_ENSDARG, g.get(1), Set.of(CURATION)));
            Map<String, ZfinGene> zfin = new TreeMap<>();
            g.forEach(x -> zfin.put(x, new ZfinGene(x, x, "GENE")));
            Input in = new Input("z12ab", Map.of(OWNED_ENSDARG, "protein_coding"), Map.of(), Map.of(),
                    new NcbiEnsemblEvidence(Map.of("990010", Set.of(OWNED_ENSDARG)), Set.of(), "test"),
                    Map.of(), Map.of(), zfin, Map.of(), Map.of(g.get(0), Set.of("990010")), Map.of(), Map.of(),
                    links, pubs.managed());
            Result result = EnsemblGeneMatcher.match(in);
            assertEquals(PairOutcome.BLOCKED_BY_MANUAL_LINK, result.pairs().stream()
                    .filter(p -> p.zdbId().equals(g.get(0))).findFirst().orElseThrow().outcome());
            assertTrue("the manual link's transcripts load", result.transcriptPairs().contains(OWNED_ENSDARG + "|" + g.get(1)));
            assertFalse(result.transcriptPairs().contains(OWNED_ENSDARG + "|" + g.get(0)));

            EnsemblGeneLoader.Counts counts = EnsemblGeneLoader.apply(a, pubs, result);
            assertEquals(1, counts.removed());
            assertEquals("owned link is gone", 0, count(c, "select count(*) from db_link where dblink_zdb_id = ?", ownedId));
            assertEquals("manual link stays", 1, count(c, "select count(*) from db_link where dblink_zdb_id = ?", manualId));
        });
    }

    @Test
    public void rerunAddsAndRemovesNothing() {
        work(c -> {
            EnsemblDatabase.AssemblyInfo a = z12ab(c);
            EnsemblDatabase.Publications pubs = EnsemblDatabase.publications();
            List<String> g = freeGenes(c, a);
            Result first = EnsemblGeneMatcher.match(input(pubs, g, List.of()));
            assertEquals(1, EnsemblGeneLoader.apply(a, pubs, first).added());
            List<ExistingLink> now = new ArrayList<>();
            for (EnsemblDatabase.ExistingLinkRow l : EnsemblDatabase.existingLinks(a)) {
                ExistingLink link = l.link();
                if (link.ensdarg().equals(NEW_ENSDARG)) {
                    now.add(link);
                }
            }
            assertEquals(1, now.size());
            Result second = EnsemblGeneMatcher.match(input(pubs, g, now));
            EnsemblGeneLoader.Counts counts = EnsemblGeneLoader.apply(a, pubs, second);
            assertEquals(0, counts.added());
            assertEquals(0, counts.removed());
            assertEquals(0, counts.attributionRemoved());
            assertEquals(0, second.removals().size());
        });
    }

    @Test
    public void capGuardStopsAtTheLimit() {
        work(c -> {
            EnsemblDatabase.AssemblyInfo a = z12ab(c);
            EnsemblDatabase.Publications pubs = EnsemblDatabase.publications();
            List<String> g = freeGenes(c, a);
            String owned = pubs.attribution();
            // 2 owned links, both unsupported: 100% removals
            List<ExistingLink> links = List.of(new ExistingLink(OWNED_ENSDARG, g.get(0), Set.of(owned)),
                    new ExistingLink(MIXED_ENSDARG, g.get(1), Set.of(owned)));
            Result r = EnsemblGeneMatcher.match(input(pubs, g, links));
            assertTrue(r.exceedsRemovalCap(10));
            assertTrue(r.exceedsRemovalCap(100));
            // one of 20 is exactly 5%: at the cap aborts, below it does not
            Result none = EnsemblGeneMatcher.match(input(pubs, g, List.of()));
            assertFalse("no removals never aborts", none.exceedsRemovalCap(0));
        });
    }

    @Test
    public void startupFailsWithoutTheOldPublicationOrTheLoadRow() {
        work(c -> {
            try (var st = c.createStatement()) {
                st.executeUpdate("delete from load_publication where lp_pub_zdb_id = 'ZDB-PUB-261020-6'");
            }
            try {
                EnsemblDatabase.publications();
                fail("the old mapping load's publication is not managed");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("ZDB-PUB-261020-6"));
            }
            try (var st = c.createStatement()) {
                st.executeUpdate("update load set ld_name = 'Ensembl (renamed by the test)' where ld_name = 'Ensembl'");
            }
            try {
                EnsemblDatabase.publications();
                fail("there is no Ensembl load row");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("load table"));
            }
        });
    }

    @Test
    public void releaseAndPublicationConfigurationAreReadFromTheDatabase() {
        work(c -> {
            assertFalse(EnsemblDatabase.trackedAssemblies().isEmpty());
            EnsemblDatabase.Publications pubs = EnsemblDatabase.publications();
            assertTrue(pubs.managed().contains(pubs.attribution()));
        });
    }
}
