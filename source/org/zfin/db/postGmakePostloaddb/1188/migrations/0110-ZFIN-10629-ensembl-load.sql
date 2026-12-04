--liquibase formatted sql
--changeset rtaylor:ZFIN-10629-ensembl-load

-- ZFIN-10629: one weekly Ensembl load (Load-Ensembl_w) replaces Load-Ensembl-Mapping and
-- Load-Ensembl-Transcripts-z12ab-z12tu-z13ab.
--
-- The "Ensembl" load owns the Ensembl(<assembly>) gene links that carry one of its managed publications
-- (load_publication.lp_load_managed). Its publications are DATA, not part of this migration: before the first run, add
-- one row per managed publication (see the PR description). The row with lp_precedence = 1 is the publication new
-- links and transcripts are attributed to; it must be managed too.
--
--   insert into load_publication (lp_ld_id, lp_pub_zdb_id, lp_precedence, lp_matching_logic, lp_load_managed)
--   select ld_id, 'ZDB-PUB-...', 1, 'Ensembl gene links added by the weekly Ensembl load', true from load where ld_name = 'Ensembl';

insert into load (ld_name, ld_description)
select 'Ensembl',
       'Ensembl gene (ENSDARG) links and transcripts (ENSDARTs) for the current assemblies (Load-Ensembl_w job): ZFIN gene, to its NCBI Gene ID, to NCBI gene2ensembl, to ENSDARG, kept only when 1:1 and when Ensembl''s xref and UniProt do not disagree.'
 where not exists (select 1 from load where ld_name = 'Ensembl');

-- What the last committed run decided for each ENSDARG and ZFIN gene, for the per-gene page
-- (/action/marker/ensembl-match/{zdbId}). A committed run replaces the rows of the assemblies it loaded.
create table if not exists ensembl_load_gene_result (
    elgr_pk_id                       bigserial primary key,
    elgr_assembly                    text      not null,
    elgr_ensdarg                     text      not null,
    elgr_zdb_id                      text,
    elgr_outcome                     text      not null,
    elgr_detail                      text,
    elgr_source                      text,
    elgr_sorting                     text,
    elgr_ncbi_gene_ids               text,
    elgr_xref_state                  text,
    elgr_xref_zfin_ids               text,
    elgr_uniprot_state               text,
    elgr_uniprot_previous_state        text,
    elgr_uniprot_accessions          text,
    elgr_uniprot_zfin_ids            text,
    elgr_uniprot_agrees_ncbi_not_xref boolean not null default false,
    elgr_gene_biotype                text,
    elgr_zfin_type                   text,
    elgr_build55_only                boolean   not null default false,
    elgr_run_date                    timestamp not null default now()
);
create index if not exists elgr_zdb_id_idx on ensembl_load_gene_result (elgr_zdb_id);
create index if not exists elgr_ensdarg_idx on ensembl_load_gene_result (elgr_ensdarg);
create index if not exists elgr_assembly_idx on ensembl_load_gene_result (elgr_assembly);

--rollback drop table if exists ensembl_load_gene_result;
--rollback delete from load where ld_name = 'Ensembl' and not exists (select 1 from load_file where lf_ld_id = ld_id);
