package org.zfin.datatransfer.ensembl;

import jakarta.persistence.*;
import lombok.Getter;
import lombok.Setter;

import java.util.Date;

/**
 * What the last committed Ensembl load decided for one ENSDARG and ZFIN gene (the per-gene page reads it). The load fills the
 * table with a JDBC batch, not through this entity: the key is an identity column, which Hibernate cannot batch, and the
 * table is the load's own.
 */
@Entity
@Table(name = "ensembl_load_gene_result")
@Getter
@Setter
public class EnsemblLoadGeneResult {

    @Id
    @Column(name = "elgr_pk_id")
    private Long id;

    @Column(name = "elgr_assembly")
    private String assembly;
    @Column(name = "elgr_ensdarg")
    private String ensdarg;
    @Column(name = "elgr_zdb_id")
    private String zdbId;
    @Column(name = "elgr_outcome")
    private String outcome;
    @Column(name = "elgr_detail")
    private String detail;
    @Column(name = "elgr_source")
    private String source;
    @Column(name = "elgr_sorting")
    private String sorting;
    @Column(name = "elgr_ncbi_gene_ids")
    private String ncbiGeneIds;
    @Column(name = "elgr_xref_state")
    private String xrefState;
    @Column(name = "elgr_xref_zfin_ids")
    private String xrefZfinIds;
    @Column(name = "elgr_uniprot_state")
    private String uniprotState;
    @Column(name = "elgr_uniprot_previous_state")
    private String uniprotPreviousState;
    @Column(name = "elgr_uniprot_accessions")
    private String uniprotAccessions;
    @Column(name = "elgr_uniprot_zfin_ids")
    private String uniprotZfinIds;
    @Column(name = "elgr_uniprot_agrees_ncbi_not_xref")
    private boolean uniprotAgreesNcbiNotXref;
    @Column(name = "elgr_gene_biotype")
    private String geneBiotype;
    @Column(name = "elgr_zfin_type")
    private String zfinType;
    @Column(name = "elgr_build55_only")
    private boolean build55Only;
    @Column(name = "elgr_run_date")
    private Date runDate;
}
