package org.zfin.datatransfer.ensembl;

import org.zfin.marker.TranscriptType;
import org.zfin.sequence.load.EnsemblTranscriptFastaReadProcess;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Step 6 of the Ensembl load: the transcripts (ENSDARTs) of the genes that carry an ENSDARG after the gene load, as
 * ZDB-TSCRIPT markers, as the 10613 transcript load did: a marker/transcript named by the lower-cased ENSDART, a
 * "gene produces transcript" relationship, an {@code Ensembl_Trans} link with length tied to the assembly, and the
 * attribution. Nothing is ever deleted. A transcript whose ENSDARG is on a gene the matcher rejected is held
 * ({@code GENE_NOT_LOADED}); one whose type does not fit its gene is listed as {@code TYPE_NOTICE} or
 * {@code TYPE_WARNING} (it loads either way, see {@link EnsemblTypeRules}).
 */
final class EnsemblTranscriptLoader {

    static final String OWNER_ZDB_ID = "ZDB-PERS-060413-1";
    static final String ANNOTATION_METHOD = "Ensembl";
    static final String TU_GENOTYPE = "ZDB-GENO-990623-3";
    static final String AB_GENOTYPE = "ZDB-GENO-960809-7";

    private EnsemblTranscriptLoader() {
    }

    /**
     * @param genesByEnsdarg ENSDARG to the genes whose transcripts load (after the gene load)
     * @param heldGenes      ENSDARG to the genes the matcher considered and rejected
     * @param geneTypes      ZFIN marker type by gene ZDB ID
     * @param symbols        gene symbol by ZDB ID
     * @param counts         outcome counts (all transcripts, including the ones not listed as rows)
     */
    static void load(Connection c, EnsemblDatabase.Assembly assembly, String attributionPub,
                     EnsemblTranscriptFastaFile fasta, Map<String, Set<String>> genesByEnsdarg,
                     Map<String, Set<String>> heldGenes, Map<String, String> geneTypes, Map<String, String> symbols,
                     Map<String, String> biotypeOverrides, List<EnsemblReportRow> report, Map<String, Integer> counts,
                     Map<String, Integer> unmappedBiotypes) throws SQLException {
        String asm = assembly.code();
        Map<String, String> typeNameById = new HashMap<>();
        Map<String, Long> typeIds = new HashMap<>();
        for (String[] r : EnsemblDatabase.query(c, "select tscriptt_pk_id, tscriptt_type from transcript_type")) {
            typeNameById.put(r[0], r[1]);
            typeIds.put(r[1], Long.parseLong(r[0]));
        }
        Map<String, Long> biotypeTypeIds = new HashMap<>();
        EnsemblTranscriptFastaReadProcess.BIOTYPE_TO_ZFIN_TYPE.forEach((biotype, type) -> {
            Long id = typeIds.get(type.toString());
            if (id != null) {
                biotypeTypeIds.put(biotype, id);
            }
        });
        biotypeOverrides.forEach((biotype, typeName) -> {
            Long id = typeIds.get(typeName);
            if (id == null) {
                throw new IllegalArgumentException("BIOTYPE_OVERRIDES: no transcript type named '" + typeName
                        + "'. Types: " + new TreeSet<>(typeIds.keySet()));
            }
            biotypeTypeIds.put(biotype, id);
        });
        String transcriptFdbcont = EnsemblDatabase.single(c, "Zebrafish Ensembl_Trans RNA reference database", """
                select fdbcont_zdb_id from foreign_db_contains
                  join foreign_db on fdbcont_fdb_db_id = fdb_db_pk_id
                  join foreign_db_data_type on fdbcont_fdbdt_id = fdbdt_pk_id
                 where fdb_db_name = 'Ensembl_Trans' and fdbdt_data_type = 'RNA' and fdbcont_organism_common_name = 'Zebrafish'""");
        String genotype = assembly.name().endsWith("tu") ? TU_GENOTYPE : assembly.name().endsWith("ab") ? AB_GENOTYPE : null;
        if (genotype == null) {
            throw new IllegalStateException("Cannot tell the strain of assembly " + assembly.name() + ": its name ends in neither tu nor ab");
        }
        String vocabTerm = EnsemblDatabase.single(c, "transcript annotation method '" + ANNOTATION_METHOD + "'", """
                select vt_id from vocabulary_term join vocabulary on vt_v_id = v_id
                 where v_name = 'transcript annotation method' and vt_name = ?""", ANNOTATION_METHOD);

        Map<String, String> transcriptByEnsdart = new HashMap<>();
        for (String[] r : EnsemblDatabase.query(c, "select tscript_ensdart_id, tscript_mrkr_zdb_id from transcript where tscript_ensdart_id is not null")) {
            transcriptByEnsdart.put(r[0], r[1]);
        }
        Map<String, String> dblinkByTranscript = new HashMap<>();
        for (String[] r : EnsemblDatabase.query(c, "select dblink_linked_recid, dblink_zdb_id from db_link where dblink_fdbcont_zdb_id = ?", transcriptFdbcont)) {
            dblinkByTranscript.putIfAbsent(r[0], r[1]);
        }
        Set<String> assemblyLinks = new HashSet<>();
        for (String[] r : EnsemblDatabase.query(c, "select dbla_dblink_zdb_id from db_link_assembly where dbla_a_pk_id = ?", assembly.id())) {
            assemblyLinks.add(r[0]);
        }
        Set<String> attributed = new HashSet<>();
        for (String[] r : EnsemblDatabase.query(c, "select recattrib_data_zdb_id from record_attribution where recattrib_source_zdb_id = ? and recattrib_source_type = 'standard'", attributionPub)) {
            attributed.add(r[0]);
        }
        Map<String, String> typeNameByTranscript = new HashMap<>();
        for (String[] r : EnsemblDatabase.query(c, "select tscript_mrkr_zdb_id, tscriptt_type from transcript join transcript_type on tscript_type_id = tscriptt_pk_id")) {
            typeNameByTranscript.put(r[0], r[1]);
        }
        Map<String, String> onAssembly = new TreeMap<>();
        for (String[] r : EnsemblDatabase.query(c, """
                select tscript_ensdart_id, tscript_mrkr_zdb_id
                  from transcript
                  join db_link on dblink_linked_recid = tscript_mrkr_zdb_id and dblink_fdbcont_zdb_id = ?
                  join db_link_assembly on dbla_dblink_zdb_id = dblink_zdb_id and dbla_a_pk_id = ?
                 where tscript_ensdart_id is not null""", transcriptFdbcont, assembly.id())) {
            onAssembly.put(r[0], r[1]);
        }
        Set<String> takenNames = new HashSet<>();
        for (String[] r : EnsemblDatabase.query(c, "select mrkr_name from marker where mrkr_name like 'ensdart%'")) {
            takenNames.add(r[0]);
        }

        try (PreparedStatement newId = c.prepareStatement("select get_id_and_insert_active_data(?)");
             PreparedStatement insMarker = c.prepareStatement("""
                     insert into marker (mrkr_zdb_id, mrkr_name, mrkr_abbrev, mrkr_type, mrkr_owner)
                     values (?, ?, ?, 'TSCRIPT', ?)""");
             PreparedStatement insTranscript = c.prepareStatement("""
                     insert into transcript (tscript_mrkr_zdb_id, tscript_type_id, tscript_load_id, tscript_ensdart_id,
                                             tscript_genotype_zdb_id, tscript_vocab_id)
                     values (?, ?, ?, ?, ?, ?)""");
             PreparedStatement insRelationship = c.prepareStatement("""
                     insert into marker_relationship (mrel_zdb_id, mrel_type, mrel_mrkr_1_zdb_id, mrel_mrkr_2_zdb_id)
                     values (?, 'gene produces transcript', ?, ?)""");
             PreparedStatement insDbLink = c.prepareStatement("""
                     insert into db_link (dblink_linked_recid, dblink_acc_num, dblink_zdb_id, dblink_fdbcont_zdb_id,
                                          dblink_length, dblink_info)
                     values (?, ?, ?, ?, ?, ?)""");
             PreparedStatement insAssembly = c.prepareStatement("insert into db_link_assembly (dbla_dblink_zdb_id, dbla_a_pk_id) values (?, ?)");
             PreparedStatement insAttribution = c.prepareStatement("insert into record_attribution (recattrib_data_zdb_id, recattrib_source_zdb_id) values (?, ?)")) {

            for (EnsemblTranscriptFastaFile.Entry e : fasta.entries()) {
                Set<String> genes = genesByEnsdarg.getOrDefault(e.ensdarg(), Set.of());
                if (genes.isEmpty()) {
                    Set<String> held = heldGenes.getOrDefault(e.ensdarg(), Set.of());
                    if (held.isEmpty()) {
                        count(counts, "NO_GENE");
                    } else {
                        count(counts, "GENE_NOT_LOADED");
                        String gene = String.join(" ", held);
                        report.add(new EnsemblReportRow(asm, "transcript", "GENE_NOT_LOADED", gene, symbols.getOrDefault(held.iterator().next(), ""),
                                e.ensdarg(), e.ensdart(), "the matcher did not match " + e.ensdarg() + " to a gene, so its transcript is held"));
                    }
                    continue;
                }
                if (genes.size() > 1) {
                    count(counts, "AMBIGUOUS_GENE");
                    report.add(new EnsemblReportRow(asm, "transcript", "AMBIGUOUS_GENE", String.join(" ", genes), "", e.ensdarg(), e.ensdart(),
                            e.ensdarg() + " is on " + genes.size() + " genes"));
                    continue;
                }
                String gene = genes.iterator().next();
                Long typeId = biotypeTypeIds.get(e.biotype());
                if (typeId == null) {
                    unmappedBiotypes.merge(asm + " " + e.biotype(), 1, Integer::sum);
                    count(counts, "UNMAPPED_BIOTYPE");
                    report.add(new EnsemblReportRow(asm, "transcript", "UNMAPPED_BIOTYPE", gene, symbols.getOrDefault(gene, ""), e.ensdarg(), e.ensdart(),
                            "biotype " + e.biotype() + " has no ZFIN transcript type"));
                    continue;
                }
                String name = e.ensdart().toLowerCase();
                String transcript = transcriptByEnsdart.get(e.ensdart());
                boolean created = transcript == null;
                boolean changed = false;
                if (created) {
                    if (takenNames.contains(name)) {
                        count(counts, "NAME_TAKEN");
                        report.add(new EnsemblReportRow(asm, "transcript", "NAME_TAKEN", gene, symbols.getOrDefault(gene, ""), e.ensdarg(), e.ensdart(),
                                "a marker named " + name + " exists that is not this ENSDART's transcript"));
                        continue;
                    }
                    transcript = newId(newId, "TSCRIPT");
                    String relationship = newId(newId, "MREL");
                    insMarker.setString(1, transcript);
                    insMarker.setString(2, name);
                    insMarker.setString(3, name);
                    insMarker.setString(4, OWNER_ZDB_ID);
                    insMarker.executeUpdate();
                    insTranscript.setString(1, transcript);
                    insTranscript.setLong(2, typeId);
                    insTranscript.setString(3, transcript);
                    insTranscript.setString(4, e.ensdart());
                    insTranscript.setString(5, genotype);
                    insTranscript.setInt(6, Integer.parseInt(vocabTerm));
                    insTranscript.executeUpdate();
                    insRelationship.setString(1, relationship);
                    insRelationship.setString(2, gene);
                    insRelationship.setString(3, transcript);
                    insRelationship.executeUpdate();
                    attribute(insAttribution, attributed, relationship, attributionPub);
                    takenNames.add(name);
                    transcriptByEnsdart.put(e.ensdart(), transcript);
                    typeNameByTranscript.put(transcript, typeNameById.get(String.valueOf(typeId)));
                }
                String dblink = dblinkByTranscript.get(transcript);
                if (dblink == null) {
                    dblink = newId(newId, "DBLINK");
                    insDbLink.setString(1, transcript);
                    insDbLink.setString(2, e.ensdart());
                    insDbLink.setString(3, dblink);
                    insDbLink.setString(4, transcriptFdbcont);
                    insDbLink.setInt(5, e.length());
                    insDbLink.setString(6, "Ensembl Load, " + assembly.name());
                    insDbLink.executeUpdate();
                    dblinkByTranscript.put(transcript, dblink);
                    changed = true;
                }
                if (assemblyLinks.add(dblink)) {
                    insAssembly.setString(1, dblink);
                    insAssembly.setLong(2, assembly.id());
                    insAssembly.executeUpdate();
                    changed = true;
                }
                if (attribute(insAttribution, attributed, transcript, attributionPub)) {
                    changed = true;
                }
                String outcome = created ? "TRANSCRIPT_ADDED" : changed ? "TRANSCRIPT_ASSEMBLY_OR_ATTRIBUTION_ADDED" : "TRANSCRIPT_ALREADY_LOADED";
                count(counts, outcome);
                if (!outcome.equals("TRANSCRIPT_ALREADY_LOADED")) {
                    report.add(new EnsemblReportRow(asm, "transcript", outcome, gene, symbols.getOrDefault(gene, ""), e.ensdarg(), e.ensdart(), transcript));
                }
                String transcriptType = typeNameByTranscript.getOrDefault(transcript, "");
                TranscriptType.Type type = TranscriptType.Type.getTranscriptType(transcriptType);
                String geneType = geneTypes.getOrDefault(gene, "");
                EnsemblTypeRules.Level level = EnsemblTypeRules.transcriptLevel(geneType, type);
                if (level != EnsemblTypeRules.Level.NONE) {
                    String o = level == EnsemblTypeRules.Level.WARNING ? "TYPE_WARNING" : "TYPE_NOTICE";
                    count(counts, o);
                    report.add(new EnsemblReportRow(asm, "transcript", o, gene, symbols.getOrDefault(gene, ""), e.ensdarg(), e.ensdart(),
                            "transcript type " + transcriptType + " (Ensembl " + e.biotype() + ") under gene type " + geneType));
                }
            }
        }
        Set<String> inFile = new HashSet<>();
        fasta.entries().forEach(e -> inFile.add(e.ensdart()));
        onAssembly.forEach((ensdart, transcript) -> {
            if (!inFile.contains(ensdart)) {
                count(counts, "NOT_IN_FILE");
                report.add(new EnsemblReportRow(asm, "transcript", "NOT_IN_FILE", "", "", "", ensdart,
                        transcript + " is on " + asm + " in ZFIN but this release has no " + ensdart));
            }
        });
    }

    private static void count(Map<String, Integer> counts, String key) {
        counts.merge(key, 1, Integer::sum);
    }

    private static String newId(PreparedStatement st, String type) throws SQLException {
        st.setString(1, type);
        try (ResultSet rs = st.executeQuery()) {
            rs.next();
            return rs.getString(1);
        }
    }

    private static boolean attribute(PreparedStatement insert, Set<String> attributed, String dataId, String pubId) throws SQLException {
        if (!attributed.add(dataId)) {
            return false;
        }
        insert.setString(1, dataId);
        insert.setString(2, pubId);
        insert.executeUpdate();
        return true;
    }
}
