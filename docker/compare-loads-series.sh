#!/bin/bash
#
# Backward daily-sweep driver for before/after table comparisons.
#
# Steps backward through a series of dated DB unloads, one at a time, and for
# each consecutive pair produces an exact churn comparison report -- reusing the
# committed snapshot_table_summary.sh + compare_table_summaries.sh + `gradle
# loaddb`. Each dump is loaded exactly once: the snapshot of day D is the
# "before" of the (D -> D+1) report and, one step later, the "after" of the
# (D-1 -> D) report (the "relabel before as after" step). Finally it derives an
# "unchanged since" summary from the accumulated per-date snapshots.
#
# It spans host + container by necessity: the dumps live on a host-side (often
# read-only sshfs) mount, but `gradle loaddb` only works inside the running
# container. So this runs on the host and `docker exec`s the DB-side steps.
#
# Disk discipline: only one ~1.3 GB dump is staged locally at a time (deleted
# right after loading), and only two days of per-row hash dirs (~3 GB each) are
# kept at once. A free-space floor aborts before the disk can fill.
#
# Resumable: each day's snapshot + hash dir are promoted atomically (written to
# .tmp/.partial, renamed on success), and a re-run skips any day whose snapshot
# already exists and any report already written. So an interrupted sweep -- or a
# later run with more --days -- continues without re-loading finished days. The
# tiny per-date snapshot CSVs are kept permanently; only the big hash dirs are
# pruned as the window slides.
#
# Usage:
#   compare-loads-series.sh [options]
#
# Options (env var fallback in parentheses; CLI overrides env overrides default):
#   -m, --mount DIR         dir of dated unload dirs        (CELL_MOUNT; ~/remotes/cell)
#   -d, --days N            number of reports = days back   (DAYS/REPORTS; 10)
#   -s, --start DATE        newest date-dir to start from   (START; newest on mount)
#       --dates "A B C"     explicit newest->oldest list, overrides --days/--start (DATES)
#   -f, --forward           catch up instead: from the newest snapshot already in the
#                           output dir, process every newer dump on the mount; keeps the
#                           newest day's hashes so the next --forward run loads only new
#                           dumps; exits 0 if there is nothing new (FORWARD=1)
#   -c, --container NAME    container running gradle/db      (CONTAINER; dazed-jenkins-1)
#   -l, --local-unloads DIR host stage dir, bind-mounted     (LOCAL_UNLOADS; dumps go in its _sweep/)
#       --ctr-unloads DIR   container view of that stage dir (CTR_UNLOADS; /opt/zfin/unloads/db)
#       --min-free-gb N     abort if free space drops below  (MIN_FREE_GB; 8)
#       --mount-wait-hours N  if the mount drops, wait this long for a remount (MOUNT_WAIT_HOURS; 24)
#       --copy-timeout-min N  a dump copy still running after N min means a hung
#                           mount: abort its fuse connection (COPY_TIMEOUT_MIN; 30)
#   -o, --outrel DIR        output dir relative to repo root (OUTREL; build/db-load-comparison/series)
#   -h, --help              show this help
#
# Examples:
#   compare-loads-series.sh --days 10
#   compare-loads-series.sh --mount /mnt/cell --start 2026.08.13.1 --days 5
#   compare-loads-series.sh --dates "2026.08.13.1 2026.08.12.1 2026.08.11.1"
#   compare-loads-series.sh --forward --outrel /mnt/research/zunloads/table_churn/dazed

set -euo pipefail

# Defaults (env overrides these; CLI args override env, parsed below).
CELL_MOUNT="${CELL_MOUNT:-$HOME/remotes/cell}"
LOCAL_UNLOADS="${LOCAL_UNLOADS:-/research/zunloads/databases/zfindb}"
CTR_UNLOADS="${CTR_UNLOADS:-/opt/zfin/unloads/db}"
CONTAINER="${CONTAINER:-dazed-jenkins-1}"
DAYS="${DAYS:-${REPORTS:-10}}"
START="${START:-}"
DATES="${DATES:-}"
FORWARD="${FORWARD:-0}"
MIN_FREE_GB="${MIN_FREE_GB:-8}"
MOUNT_WAIT_HOURS="${MOUNT_WAIT_HOURS:-24}"
COPY_TIMEOUT_MIN="${COPY_TIMEOUT_MIN:-30}"
OUTREL="${OUTREL:-build/db-load-comparison/series}"

usage() { sed -n '2,/^set -euo/{/^set -euo/d;s/^# \{0,1\}//;p}' "${BASH_SOURCE[0]}"; }

while [[ $# -gt 0 ]]; do
    case "$1" in
        -m|--mount)         CELL_MOUNT="$2"; shift 2;;
        -d|--days|--reports) DAYS="$2"; shift 2;;
        -s|--start)         START="$2"; shift 2;;
        --dates)            DATES="$2"; shift 2;;
        -f|--forward)       FORWARD=1; shift;;
        -c|--container)     CONTAINER="$2"; shift 2;;
        -l|--local-unloads) LOCAL_UNLOADS="$2"; shift 2;;
        --ctr-unloads)      CTR_UNLOADS="$2"; shift 2;;
        --min-free-gb)      MIN_FREE_GB="$2"; shift 2;;
        --mount-wait-hours) MOUNT_WAIT_HOURS="$2"; shift 2;;
        --copy-timeout-min) COPY_TIMEOUT_MIN="$2"; shift 2;;
        -o|--outrel)        OUTREL="$2"; shift 2;;
        -h|--help)          usage; exit 0;;
        *) echo "unknown option: $1 (try --help)" >&2; exit 2;;
    esac
done

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_HOST="$(cd "$SCRIPT_DIR/.." && pwd)"
SNAP="server_apps/DB_maintenance/postgres/snapshot_table_summary.sh"
CMP="server_apps/DB_maintenance/postgres/compare_table_summaries.sh"
US="server_apps/DB_maintenance/postgres/unchanged_since.sh"
IDX="server_apps/DB_maintenance/postgres/build_churn_index.sh"

log() { echo "[$(date '+%H:%M:%S')] $*"; }
die() { echo "ERROR: $*" >&2; exit 1; }
# Check the dump mount before reading it: a dead sshfs mount errors or hangs on
# access. If it has dropped, wait (up to MOUNT_WAIT_HOURS) for it to be
# remounted, so an overnight drop pauses the sweep instead of ending it.
# Non-empty, not just readable: an unmounted mount point is an empty dir, and
# would otherwise make every day look like a failed unload (no .bak).
mount_ok() { timeout -k 5 15 find "$CELL_MOUNT" -mindepth 1 -maxdepth 1 -print -quit 2>/dev/null | grep -q .; }
check_mount() {
    mount_ok && return 0
    log "cannot read $CELL_MOUNT (sshfs mount dropped?); waiting up to ${MOUNT_WAIT_HOURS}h for a remount..."
    local waited=0
    until mount_ok; do
        (( waited >= MOUNT_WAIT_HOURS * 60 )) \
            && die "cannot read $CELL_MOUNT after ${MOUNT_WAIT_HOURS}h; remount it or pass --mount <dir>"
        sleep 60; waited=$((waited + 1))
    done
    log "$CELL_MOUNT is readable again after ${waited} min; continuing"
}
free_gb() { df -BG --output=avail / | tail -1 | tr -dc '0-9'; }
require_disk() {
    local f; f=$(free_gb)
    [[ "$f" -ge "$MIN_FREE_GB" ]] || die "only ${f}G free (< ${MIN_FREE_GB}G floor); aborting"
}
# Run a command from $SOURCEROOT in the container with a login shell.
ctr() { docker exec "$CONTAINER" bash -lc "cd \$SOURCEROOT && $*"; }

# Kill any lingering background step if the sweep is interrupted.
trap 'jobs -p | xargs -r kill 2>/dev/null' EXIT INT TERM

# Run a command in the background (output silenced) while printing an
# elapsed-time heartbeat every 30s, so long silent steps (copy, load) show they
# are alive. Returns the command's exit status.
# Optional watchdog: with HB_LIMIT=<seconds> and HB_ON_LIMIT=<function> set,
# HB_ON_LIMIT runs once if the command is still going after HB_LIMIT seconds.
with_heartbeat() {
    local label="$1"; shift
    "$@" >/dev/null 2>&1 &
    local pid=$! start=$SECONDS fired=0
    while kill -0 "$pid" 2>/dev/null; do
        sleep 30
        kill -0 "$pid" 2>/dev/null || break
        log "    ...$label — $((SECONDS - start))s elapsed"
        if [[ -n "${HB_LIMIT:-}" && $fired == 0 ]] && (( SECONDS - start >= HB_LIMIT )); then
            fired=1; "$HB_ON_LIMIT" "$pid"
        fi
    done
    wait "$pid"
}

# A read from a hung sshfs mount sits in uninterruptible sleep: even SIGKILL
# can't stop it. Aborting the mount's fuse connection fails the read (and kills
# the mount), so the copy errors out and the retry loop waits for a remount.
abort_hung_copy() {
    local pid="$1" dev conn
    log "copy still running after $((HB_LIMIT / 60)) min; treating the mount as hung"
    dev=$(mountpoint -d "$CELL_MOUNT" 2>/dev/null) || { kill "$pid" 2>/dev/null; return 0; }
    conn="/sys/fs/fuse/connections/${dev#*:}/abort"
    if [[ -w "$conn" ]]; then
        log "aborting fuse connection ${dev#*:} for $CELL_MOUNT (remount it to continue)"
        echo 1 > "$conn"
    else
        log "cannot write $conn; kill the copy or abort the mount by hand"
    fi
    kill "$pid" 2>/dev/null || true
}

have_snapshot() { ctr "test -s $OUTREL/snapshots/$1.csv" 2>/dev/null; }
have_hashes()   { ctr "test -d $OUTREL/hashes/$1"       2>/dev/null; }
have_report()   { ctr "test -s $OUTREL/reports/$1.csv"  2>/dev/null; }

# Stage a dump, load it, and snapshot (+per-row hashes). Snapshot CSV and hash
# dir are promoted atomically so an interrupted run never leaves them looking
# complete; the snapshot CSV is promoted last, as the "day done" sentinel.
load_and_snapshot() {
    local date="$1" bak bakname size
    require_disk
    check_mount                                # the mount can drop mid-sweep
    local baks=("$CELL_MOUNT/$date"/*.bak)     # glob, not `ls | head` (avoids SIGPIPE)
    bak="${baks[0]}"
    [[ -f "$bak" ]] || die "no .bak in $CELL_MOUNT/$date"
    bakname=$(basename "$bak"); size=$(du -h "$bak" | cut -f1)

    log "[$date] copying dump $bakname ($size) from mount..."
    # Staged under a private _sweep/ subdir: the stage dir also holds other people's
    # dumps under the same <date> names, which must be neither overwritten nor removed.
    mkdir -p "$LOCAL_UNLOADS/_sweep/$date"
    local try
    for try in 1 2 3; do                       # a mid-copy mount drop: wait for it, retry
        HB_LIMIT=$((COPY_TIMEOUT_MIN * 60)) HB_ON_LIMIT=abort_hung_copy \
            with_heartbeat "copying $date" cp -f "$bak" "$LOCAL_UNLOADS/_sweep/$date/$bakname" && break
        [[ $try == 3 ]] && die "copy failed for $date"
        log "[$date] copy failed (try $try); checking the mount and retrying"
        check_mount
    done

    log "[$date] loading into DB — drop + pg_restore (~15 min)..."
    with_heartbeat "loading $date" \
        docker exec "$CONTAINER" bash -lc "cd \$SOURCEROOT && gradle loaddb -Dunload=$CTR_UNLOADS/_sweep/$date/$bakname" \
        || die "loaddb failed for $date"

    log "[$date] freeing staged dump, snapshotting tables + per-row hashes (~15 min)..."
    rm -rf "${LOCAL_UNLOADS:?}/_sweep/$date"   # 1.3 GB back before we write hashes
    # Stream the snapshot's per-table output: show every 50th table and the
    # summary lines, so the pane ticks along while ~520 tables are hashed.
    ctr "rm -rf $OUTREL/snapshots/$date.csv.tmp $OUTREL/hashes/$date.partial \
      && DBNAME=\$DBNAME OUTFILE=$OUTREL/snapshots/$date.csv.tmp HASHDIR=$OUTREL/hashes/$date.partial bash $SNAP" \
      | awk '/^snap /{c++; if (c%50==0){printf "    ...%d tables hashed\n", c; fflush()}; next}
             /^Snapshotting|^done\./{print "    "$0; fflush()}'
    # Promote atomically only after the snapshot succeeded (snapshot CSV last).
    ctr "rm -rf $OUTREL/hashes/$date && mv $OUTREL/hashes/$date.partial $OUTREL/hashes/$date \
      && mv $OUTREL/snapshots/$date.csv.tmp $OUTREL/snapshots/$date.csv"
}

# ---- resolve the newest->oldest date-dir sequence ---------------------------
check_mount
if [[ -n "$DATES" ]]; then
    read -r -a dates <<< "$DATES"
else
    # Canonical unload dirs only (YYYY.MM.DD.N); excludes .dumpall siblings etc.
    mapfile -t all < <(cd "$CELL_MOUNT" && ls -d 20??.??.??.* 2>/dev/null \
        | grep -E '^20[0-9][0-9]\.[0-9][0-9]\.[0-9][0-9]\.[0-9]+$' | sort -r)
    [[ "${#all[@]}" -gt 0 ]] || die "no dated unload dirs under $CELL_MOUNT"
    if [[ "$FORWARD" == 1 ]]; then
        # Newest snapshot already on disk, then every newer dump (newest->oldest,
        # like a backward sweep that stops at what is already done).
        newest=$(ctr "ls $OUTREL/snapshots 2>/dev/null" | sed -n 's/\.csv$//p' \
            | grep -E '^20[0-9]{2}\.[0-9]{2}\.[0-9]{2}\.[0-9]+$' | sort | tail -1 || true)
        [[ -n "$newest" ]] || die "--forward needs an existing snapshot in $OUTREL/snapshots (run a backward sweep first)"
        dates=()
        for d in "${all[@]}"; do [[ "$d" > "$newest" || "$d" == "$newest" ]] && dates+=("$d"); done
        if [[ "${#dates[@]}" -lt 2 ]]; then
            log "--forward: no dump newer than $newest; nothing to do"
            exit 0
        fi
    else
        start_idx=0
        if [[ -n "$START" ]]; then
            for i in "${!all[@]}"; do [[ "${all[$i]}" == "$START" ]] && start_idx=$i && break; done
        fi
        dates=("${all[@]:$start_idx:$((DAYS + 1))}")   # N reports need N+1 snapshots
    fi
fi
# --forward keeps the newest day's hashes as the next run's "before".
KEEP_HASHES=""
[[ "$FORWARD" == 1 ]] && KEEP_HASHES="${dates[0]}"
[[ "${#dates[@]}" -ge 2 ]] || die "need at least 2 dumps to make a report (got ${#dates[@]})"

ctr "mkdir -p $OUTREL/snapshots $OUTREL/hashes $OUTREL/reports"

log "sweep: ${#dates[@]} dumps -> $((${#dates[@]} - 1)) reports"
log "  dates (newest->oldest): ${dates[*]}"
log "  mount=$CELL_MOUNT  stage=$LOCAL_UNLOADS  container=$CONTAINER"
if [[ "$OUTREL" == /* ]]; then
    log "  output=$OUTREL  (container path)"
else
    log "  output=$REPO_HOST/$OUTREL"
fi

prev=""                                        # newer day's snapshot = the "after"
for date in "${dates[@]}"; do
    if have_snapshot "$date"; then
        log "=== $date : snapshot present, skipping load ==="
    else
        # A failed unload can leave an empty date dir: skip it, so the next
        # report spans the gap (as for a day with no dir at all).
        check_mount
        if ! compgen -G "$CELL_MOUNT/$date/*.bak" >/dev/null; then
            log "=== $date : no .bak on the mount (failed unload?), skipping ==="
            continue
        fi
        load_and_snapshot "$date"
    fi

    if [[ -n "$prev" ]]; then
        rpt="${date}_to_${prev}"
        if have_report "$rpt"; then
            log "$date : report present, skipping compare ($rpt)"
        else
            # Churn needs both days' per-row hashes; regenerate any that were
            # pruned by an earlier run (snapshot exists but hashes are gone).
            have_hashes "$date" || { log "$date : hashes pruned, reloading to regenerate"; load_and_snapshot "$date"; }
            have_hashes "$prev" || { log "$prev : hashes pruned, reloading to regenerate"; load_and_snapshot "$prev"; }
            log "[$date → $prev] comparing (churn) -> reports/$rpt.csv"
            ctr "DBNAME=\$DBNAME BEFORE=$OUTREL/snapshots/$date.csv AFTER=$OUTREL/snapshots/$prev.csv \
                 BEFORE_HASHDIR=$OUTREL/hashes/$date AFTER_HASHDIR=$OUTREL/hashes/$prev \
                 OUT=$OUTREL/reports/$rpt.csv.tmp bash $CMP \
                 && mv $OUTREL/reports/$rpt.csv.tmp $OUTREL/reports/$rpt.csv" | sed 's/^/    /'
        fi
        # $rpt is the finest report ending on $prev; move coarser ones (X_to_$prev,
        # X older than $date, e.g. from a weekly pass) to reports/superseded/.
        have_report "$rpt" && ctr "mkdir -p $OUTREL/reports/superseded
            for f in $OUTREL/reports/*_to_$prev.csv; do
                b=\${f##*/}
                [[ -e \$f && \${b%%_to_*} < $date ]] && mv \$f $OUTREL/reports/superseded/ && echo superseded \$b
            done; true" | sed 's/^/    /'
        [[ "$prev" == "$KEEP_HASHES" ]] || ctr "rm -rf $OUTREL/hashes/$prev"   # prev's hashes are done (were the "after")
    fi
    prev="$date"
done
[[ "$prev" == "$KEEP_HASHES" ]] || ctr "rm -rf $OUTREL/hashes/$prev"     # last remaining hash dir

# ---- index of all reports (built in-container, where the files live) --------
ctr "bash $IDX $OUTREL/reports $OUTREL/index.csv"

# ---- unchanged-since summary over ALL accumulated snapshots -----------------
ctr "bash $US $OUTREL/snapshots $OUTREL/unchanged_since.csv" | sed 's/^/  /'

log "done."
log "  reports:          $REPO_HOST/$OUTREL/reports/"
log "  index:            $REPO_HOST/$OUTREL/index.csv"
log "  unchanged-since:  $REPO_HOST/$OUTREL/unchanged_since.csv"
ctr "cat $OUTREL/index.csv" | sed 's/^/  /'
