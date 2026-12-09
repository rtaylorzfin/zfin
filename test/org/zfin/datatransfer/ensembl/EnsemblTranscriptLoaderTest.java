package org.zfin.datatransfer.ensembl;

import org.junit.Test;

import java.util.Set;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** What happens to an ENSDART whose ENSDARG has no gene to load under: a new one is held, an existing one is labelled. */
public class EnsemblTranscriptLoaderTest {

    @Test
    public void newEnsdartOnARejectedGeneIsHeld() {
        EnsemblTranscriptLoader.Held h = EnsemblTranscriptLoader.heldOutcome("ENSDARG1", false, Set.of(), Set.of("ZDB-GENE-1"), null, null);
        assertEquals("GENE_NOT_LOADED", h.outcome());
        assertEquals("ZDB-GENE-1", h.gene());
        assertTrue(h.row());
    }

    @Test
    public void newEnsdartThatNoGeneWasConsideredForIsOnlyCounted() {
        EnsemblTranscriptLoader.Held h = EnsemblTranscriptLoader.heldOutcome("ENSDARG1", false, Set.of(), Set.of(), null, null);
        assertEquals("NO_GENE", h.outcome());
        assertFalse(h.row());
    }

    @Test
    public void existingTranscriptOnAGeneWhoseLinkWasRemovedIsLabelledWithTheReason() {
        EnsemblTranscriptLoader.Held h = EnsemblTranscriptLoader.heldOutcome("ENSDARG1", true, Set.of("ZDB-GENE-1"), Set.of("ZDB-GENE-1"),
                "ZDB-GENE-1 (XREF_CONFLICT)", "ZDB-TSCRIPT-1");
        assertEquals("EXISTING_TRANSCRIPT_GENE_UNLINKED", h.outcome());
        assertEquals("ZDB-GENE-1", h.gene());
        assertTrue(h.detail().contains("XREF_CONFLICT"));
        assertTrue(h.detail().contains("ZDB-TSCRIPT-1"));
        assertTrue(h.row());
    }

    @Test
    public void existingTranscriptWithoutARemovedLinkNamesTheRejection() {
        EnsemblTranscriptLoader.Held h = EnsemblTranscriptLoader.heldOutcome("ENSDARG1", true, Set.of("ZDB-GENE-1"), Set.of("ZDB-GENE-2"), null, "ZDB-TSCRIPT-1");
        assertEquals("EXISTING_TRANSCRIPT_GENE_UNLINKED", h.outcome());
        assertTrue(h.detail().contains("the matcher rejected ZDB-GENE-2"));
    }

    @Test
    public void existingTranscriptWithNoGeneRelationshipIsHeldLikeANewOne() {
        EnsemblTranscriptLoader.Held h = EnsemblTranscriptLoader.heldOutcome("ENSDARG1", true, Set.of(), Set.of("ZDB-GENE-1"), null, "ZDB-TSCRIPT-1");
        assertEquals("GENE_NOT_LOADED", h.outcome());
    }
}
