package org.zfin.datatransfer.ensembl;

import org.apache.commons.csv.CSVFormat;
import org.apache.commons.csv.CSVParser;
import org.apache.commons.csv.CSVRecord;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * Reads the frozen GRCz11 to GRCz12 ENSDARG mapping ({@code z11_z12_mapping_v3.csv}, columns by header name:
 * {@code z11}, {@code z12tu}, {@code z12ab}, {@code conflict}, {@code conflict_zfin_db_genes},
 * {@code conflict_ncbi_genes}, {@code xref_mismatch_genes}). Rows are used as they are; nothing of the script that
 * wrote the file is reproduced. A row with a non-empty {@code conflict} is not evidence for a match; it is kept
 * only so the load can report it ({@code Z11_BRIDGE_CONFLICT}).
 */
public class Z11Z12Mapping {

    /** One row of the file. */
    public record Row(String z11, String z12tu, String z12ab, String conflict, String conflictZfinDbGenes,
                      String conflictNcbiGenes, String xrefMismatchGenes) {

        /** The row's GRCz12 ENSDARG for {@code z12tu} or {@code z12ab}; empty when it has none. */
        public String target(String assemblyColumn) {
            return switch (assemblyColumn) {
                case "z12tu" -> z12tu;
                case "z12ab" -> z12ab;
                default -> "";
            };
        }
    }

    private final List<Row> rows = new ArrayList<>();

    public static Z11Z12Mapping read(Path file) throws IOException {
        Z11Z12Mapping mapping = new Z11Z12Mapping();
        try (Reader reader = new java.io.BufferedReader(new java.io.InputStreamReader(file.toString().endsWith(".gz")
                ? new java.util.zip.GZIPInputStream(Files.newInputStream(file)) : Files.newInputStream(file), StandardCharsets.UTF_8));
             CSVParser parser = CSVFormat.DEFAULT.builder().setHeader().setSkipHeaderRecord(true).get().parse(reader)) {
            for (String required : new String[]{"z11", "z12tu", "z12ab", "conflict"}) {
                if (!parser.getHeaderMap().containsKey(required)) {
                    throw new IllegalArgumentException("z11 to z12 mapping has no " + required + " column");
                }
            }
            for (CSVRecord r : parser) {
                mapping.rows.add(new Row(r.get("z11").trim(), r.get("z12tu").trim(), r.get("z12ab").trim(),
                        r.get("conflict").trim(), optional(r, "conflict_zfin_db_genes"),
                        optional(r, "conflict_ncbi_genes"), optional(r, "xref_mismatch_genes")));
            }
        }
        return mapping;
    }

    private static String optional(CSVRecord r, String column) {
        return r.isMapped(column) ? r.get(column).trim() : "";
    }

    public List<Row> rows() {
        return rows;
    }

    /** GRCz11 ENSDARG to the GRCz12 ENSDARGs of rows with no conflict: the bridge evidence for the assembly column. */
    public Map<String, Set<String>> evidence(String assemblyColumn) {
        Map<String, Set<String>> map = new TreeMap<>();
        for (Row row : rows) {
            if (row.conflict().isEmpty() && !row.z11().isEmpty() && !row.target(assemblyColumn).isEmpty()) {
                map.computeIfAbsent(row.z11(), k -> new TreeSet<>()).add(row.target(assemblyColumn));
            }
        }
        return map;
    }

    /** GRCz11 ENSDARG to the rows with a conflict (that have a target in the assembly column). */
    public Map<String, List<Row>> conflicts(String assemblyColumn) {
        Map<String, List<Row>> map = new TreeMap<>();
        for (Row row : rows) {
            if (!row.conflict().isEmpty() && !row.z11().isEmpty() && !row.target(assemblyColumn).isEmpty()) {
                map.computeIfAbsent(row.z11(), k -> new ArrayList<>()).add(row);
            }
        }
        return map;
    }
}
