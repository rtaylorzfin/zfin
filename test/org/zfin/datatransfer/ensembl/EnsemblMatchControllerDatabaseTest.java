package org.zfin.datatransfer.ensembl;

import org.junit.Test;
import org.springframework.ui.ExtendedModelMap;
import org.zfin.AbstractDatabaseTest;
import org.zfin.framework.HibernateUtil;

import java.util.List;

import static org.junit.Assert.*;

/**
 * The per-gene page's three queries (results, the gene's Ensembl links, their attributions) against the real schema, by ZFIN
 * gene and by ENSDARG. Needs the database with at least one committed Ensembl load; registered in org.zfin.DbUnitTests,
 * which CI does not run.
 */
public class EnsemblMatchControllerDatabaseTest extends AbstractDatabaseTest {

    @Test
    public void pageQueriesRunByGeneAndByEnsdarg() {
        List<Object[]> any = HibernateUtil.currentSession()
                .createQuery("select r.zdbId, r.ensdarg from EnsemblLoadGeneResult r where r.zdbId is not null", Object[].class)
                .setMaxResults(1).list();
        assertFalse("run the Ensembl load once (DRY_RUN=false) before this test", any.isEmpty());
        String gene = (String) any.get(0)[0];
        String ensdarg = (String) any.get(0)[1];

        ExtendedModelMap byGene = new ExtendedModelMap();
        assertEquals("marker/ensembl-match", new EnsemblMatchController().forGene(gene, null, byGene));
        assertFalse(((List<?>) byGene.get("results")).isEmpty());
        assertNotNull(byGene.get("symbol"));
        assertNotNull(byGene.get("links"));

        ExtendedModelMap byGeneAndEnsdarg = new ExtendedModelMap();
        new EnsemblMatchController().forGene(gene, ensdarg, byGeneAndEnsdarg);
        assertFalse(((List<?>) byGeneAndEnsdarg.get("results")).isEmpty());

        ExtendedModelMap byEnsdarg = new ExtendedModelMap();
        new EnsemblMatchController().forGene(ensdarg, null, byEnsdarg);
        assertFalse(((List<?>) byEnsdarg.get("results")).isEmpty());
    }
}
