# Comparing two databases table by table

Use this to see what a change did to the data: snapshot the database on a stack
without the change and on one with it, after running the same load or job on
both, then compare the two snapshots. It covers every table, so it also shows
side effects on tables the change was not meant to touch.

The commands are in `server_apps/DB_maintenance/postgres/`; the code behind them is
in `source/org/zfin/db/snapshot/`.

| Command | What it does |
|---|---|
| `snapshot-table-summary` | One row per table: row count, a hash of its contents, and a "real" hash that leaves out surrogate IDs and timestamps. With `--with-hashes`, also the sorted per-row hashes, for exact row counts in the comparison; with `--with-rows`, also the rows themselves. |
| `compare-table-summaries` | Compares two snapshot directories into a per-table report and prints a summary. Needs no database. |
| `churn-columns` | Shows which columns the real hash leaves out for a table. |

They connect to the stack's own database (`JDBC_URL` from `zfin.properties`), so
there is nothing to configure when you run them on the stack. They are Groovy
launchers over compiled classes: the stack needs `gradle dirtycopy` (or a normal
build and deploy) done once after the code changes, so the classes and
`churn_columns.tsv` are in `WEB-INF/classes`.

> The old `snapshot_table_summary.sh` / `compare_table_summaries.sh` /
> `churn_columns.sh` scripts and their environment variables (`OUTFILE`,
> `HASHDIR`, `ROWDIR`, `BEFORE`, `AFTER`, ...) are gone; use the flags below.

## Steps

On each stack, from `$SOURCEROOT` (which is where `z run --` starts):

```bash
# stack without the change
z run -- ./server_apps/DB_maintenance/postgres/snapshot-table-summary --with-hashes --outdir cmp-out/before
# stack with the change
z run -- ./server_apps/DB_maintenance/postgres/snapshot-table-summary --with-hashes --outdir cmp-out/after
```

Inside a container, drop the `z run --`. Use a path inside the worktree, as above:
`z run` starts a fresh container (`--rm`) in `$SOURCEROOT`, which is the worktree,
so files written there land on the host, while anything under `/tmp` is gone when
the command exits. `--outdir` is created, with parents, by the command itself, so
it belongs to whoever runs it. `cmp-out/` is untracked: delete it when you are done. There is no default output
location: without `--outdir` the command stops with an error rather than writing
into the current directory.

To compare two stacks, copy one stack's snapshot directory into the other's
worktree with `cp -r` (not hard links: the files belong to the container user, and
the kernel refuses hard links to files you do not own), so both are under
`cmp-out/` in one worktree. Then:

```bash
./server_apps/DB_maintenance/postgres/compare-table-summaries \
    --before cmp-out/before --after cmp-out/after --out cmp-out/diff
```

Each snapshot directory looks like this:

```
summary.csv                              one row per table
hashes/<schema>.<table>.md5              sorted per-row hashes          (--with-hashes)
hashes/<schema>.<table>.real.md5         same, meaningful columns only  (tables with churn columns)
rows/<schema>.<table>.rows.tsv           every row, keyed by real hash  (--with-rows)
```

and the comparison writes `comparison.csv` (plus `rows/`, see below) under `--out`.
A snapshot directory that already has a `summary.csv` is not overwritten unless
you add `--force`.

Options of `snapshot-table-summary` (each flag wins over its environment variable,
shown in brackets; the variables exist so a wrapper can set them once):

| Flag | |
|---|---|
| `--outdir DIR` | where to write (required) `[OUTDIR]` |
| `--tables a.b,c.d` | only these `schema.table` names; a name that matches no table is an error `[TABLES]` |
| `--schemas s1,s2` | only these schemas (default: all user schemas) `[SCHEMAS]` |
| `--exclude REGEX` | skip tables whose `schema.table` matches `[EXCLUDE]` |
| `--with-hashes` | also write the per-row hashes |
| `--with-rows` | also write every table's rows; implies `--with-hashes` `[ROWS=1]` |
| `--force` | replace an existing snapshot in `--outdir` |
| `--across-databases` | leave out ids that differ between independent loads (see below); use when the other snapshot is from another database |
| `--registry FILE` | churn column rules (default: the bundled `churn_columns.tsv`) `[REGISTRY]` |
| `--db`, `--host`, `--user`, `--jdbc-url` | another database than the stack's own `[DBNAME, PGHOST, PGUSER]`; `PGPASSWORD` is used if set |

## Reading the report

One row per table, with `status` `added`, `removed`, `changed` or `unchanged`.

- `before_count`, `after_count`, `delta`: row counts.
- `rows_added`, `rows_removed`: rows whose full contents are in one database and
  not the other. A table rebuilt with new serial IDs shows every row here.
- `real_rows_added`, `real_rows_removed`: the same, leaving out `excluded_cols`
  (date/time columns, integer `id` / `*_id` columns, a sole integer primary key,
  plus `churn_columns.tsv` overrides). These are the rows whose meaning changed.
  Blank when the two snapshots left out different columns.

Without `hashes/` in both snapshots the report has counts and a changed /
unchanged flag only. Duplicate rows are counted: losing one of two identical rows
is one row removed.

## Comparing a few tables, row by row

When only some tables matter, name them with `--tables` and add `--with-rows`:

```bash
T=public.marker,public.db_link
# on each stack
./server_apps/DB_maintenance/postgres/snapshot-table-summary --tables $T --with-rows --outdir cmp-out/before
./server_apps/DB_maintenance/postgres/snapshot-table-summary --tables $T --with-rows --outdir cmp-out/after
# then
./server_apps/DB_maintenance/postgres/compare-table-summaries --before cmp-out/before --after cmp-out/after --out cmp-out/diff
```

For each table with real churn, `cmp-out/diff/rows/` gets `<schema>.<table>.added.tsv`
(rows only in the after database) and `<schema>.<table>.removed.tsv` (rows only in
the before one). Rows are matched on their meaningful columns, so a row that only
got a new serial ID or timestamp is not listed; a row whose meaning changed shows
up once in each file. Every column is written, with a header line, tab separated,
with tabs, newlines and backslashes in values escaped as `\t`, `\n`, `\\`.
`--no-rows` skips these files.

`--with-rows` stores a full copy of each table's data, so on a whole database it
needs as much disk as the data itself; use it with `--tables`.

## Cost

On a full ZFIN database a snapshot with `--with-hashes` takes about 7 minutes and
the hash directory is about 4-5 GB. Without it the snapshot is faster and writes
only `summary.csv`. The hashing and sorting happen in Postgres and the results are
streamed to disk, so the JVM's memory use does not grow with table size.

## Comparing two different databases (two stacks)

Some ids are stable across reruns of one database but are assigned afresh by each
independent load: `ptfs_psg_id` in `pheno_term_fast_search` is one (ZFIN-10350
made it stable within a database, not across them). Compared across two stacks,
such a column shows rows that differ with no real change. When the two snapshots
come from different databases, take **both** with `--across-databases`:

```bash
z run -- ./server_apps/DB_maintenance/postgres/snapshot-table-summary --across-databases --with-rows --outdir cmp-out/base ...
```

The registry's `same-db` lines are then left out of the real hash (without the flag
they count, as `include`). `genotype_figure_fast_search` has no such line: its
`gffs_psg_id` and `gffs_pg_id` are churn columns in every mode.

The trade-off: in this mode a `pheno_term_fast_search` row re-pointed to a different
phenotype statement is not noticed, because without `ptfs_psg_id` the row is only
(term, tag, is_direct). The content of `phenotype_observation_generated` is the
backstop for that. Use the flag for cross-stack comparisons only, not for
before/after on one database.

The mode is recorded in `mode.txt` in the snapshot directory (`same-db` or
`across-databases`; a snapshot without the file is `same-db`).
`compare-table-summaries` **refuses** two snapshots taken in different modes (exit
status 2, nothing written): their real hashes leave out different columns, so a
report would be wrong or full of `n/a`. Retake the one that is out of step.

## When the rules get a table wrong

If a table shows real churn that is only IDs or load bookkeeping, add an
`exclude` line for it to `source/org/zfin/db/snapshot/churn_columns.tsv` (then
`gradle dirtycopy`, or pass `--registry FILE`); if a meaningful integer `*_id`
column is being left out, add an `include` line; `same-db` is an `include` that
becomes an exclude with `--across-databases`. See the comments in that file.

To see what the rules leave out for particular tables before adding a line:

```bash
./server_apps/DB_maintenance/postgres/churn-columns ui.term_phenotype_display public.marker
./server_apps/DB_maintenance/postgres/churn-columns --across-databases public.pheno_term_fast_search
```

It prints one line per table, `schema|table|excluded_cols|meaningful_cols`, with
each column list `;`-separated.

## Possible future work

**TODO: hash the referenced row's content instead of the id.** For an integer id that
points into another regenerated table (today only `ptfs_psg_id`; formerly
`gffs_psg_id` and `gffs_pg_id`), the snapshot would join to the parent row and hash
its meaningful content (or the parent's real hash) in place of the id. "psg_id
764154069" would become "the phenotype statement with this content".

Why it is interesting: one mode would be right for both kinds of comparison, one
database over time and two stacks. A row re-pointed to a different statement would
be caught even across stacks, and the `same-db` kind and the `--across-databases`
flag would not be needed.

Cost: a join per referencing column in the snapshot, the parent table's own content
rules, and a decision for ids that point at nothing.

Open question, not settled: the tool should stay easy for someone else to run and
understand. Hashing by reference removes a flag and a concept, which could make it
simpler to use. But it makes "why does this row differ?" harder to explain, because
the row's hash then depends on another table. Weigh that before building it.

**TODO: extract the snapshot tools into their own repository.** The goal is a tool
anyone can run against any PostgreSQL database, not only ZFIN's.

What ties it to ZFIN today:
- the `org.zfin.db.snapshot` package, and `ZfinProperties` / `zfin.properties`
  (`ZFIN_PROPERTIES_PATH`, `JDBC_URL`) for the default connection;
- the launchers run on `GROOVY_CLASSPATH`, which points at the deployed webapp
  classes (`WEB-INF/classes`), so a change needs `gradle dirtycopy` first;
- `churn_columns.tsv` is a classpath resource copied by `copyClasspathTemplates` in
  `build.gradle`, and its lines are ZFIN tables;
- the churn rules assume ZFIN conventions (integer `id` / `*_id` columns are
  surrogates, ZDB IDs are text);
- `z run`, the `$SOURCEROOT` paths and the `cmp-out/` convention in this document;
- the tests are registered in `org.zfin.UnitTests` and `DbUnitTests`, and the
  database test uses `TestConfiguration` and the test database.

What extraction would need: a standalone build (for example one runnable jar with
the PostgreSQL driver and Commons CSV), plain connection settings (host, port,
database, user, password, or a JDBC URL) with no `zfin.properties`, the registry as
a user-supplied file with ZFIN's copy kept in this repository and passed with
`--registry`, and its own tests and CI (the database test would need a PostgreSQL
service).

Open question: whether a second repository and a release step are worth it before
anyone outside ZFIN uses the tools.

Once extracted, the tools could be the first "z extension": installed as a jar and run
from the dev-stacks orchestrator as, say, `z tool db-compare <stack-a> <stack-b>`, with
`z` handling stack names and output directories (details in the orchestrator's
`docs/dev-stacks.md`, "Possible future work").
