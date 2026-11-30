#!/usr/bin/env bash
# Record one SILENT demo video (no narration, no subtitles) against the LOCAL
# recording stack (tutorials/recording-stack.sh): proof, capture, render to an
# MP4 with no audio track, QA gates that apply to a silent video.
#
#   tutorials/record-silent.sh <id> <seconds> <slug> [output-dir]
#
# <id> picks capture/scenarios/<id>.mjs; <seconds> is the planned length (the
# scenes share it by weight, as they share a narration's length); <slug> names
# the output, <output-dir>/<slug>.mp4 (default tutorials/output/demo).
# The scene callouts (title + one line) are the only words on screen.
#
# Kept: the MP4 and the QA evidence in tutorials/work/demo-qa/ (contact sheet,
# gate results, log). A passing take's raw clips and work/<id>/ are removed; a
# failed take keeps its raw clips with a REJECTED.md. Draft contracts a take
# created (logged as draft_contract_id=...) are deleted after every run.
set -euo pipefail

if [[ $# -lt 3 || $# -gt 4 ]]; then
  echo "Usage: $0 <id> <seconds> <slug> [output-dir]" >&2
  exit 2
fi
id=$(printf '%02d' "$((10#$1))")
seconds=$2
slug=$3
[[ "$seconds" =~ ^[0-9]+$ ]] && (( seconds >= 10 && seconds <= 600 )) || { echo "seconds must be 10..600" >&2; exit 2; }
[[ "$slug" =~ ^[0-9]{2}-[a-z0-9-]+$ ]] || { echo "slug must look like NN-kebab-case" >&2; exit 2; }
repo=$(cd "$(dirname "$0")/.." && pwd)
tut="$repo/tutorials"
out_dir=$(realpath -m "${4:-$tut/output/demo}")
case "$out_dir/" in "$tut/output/"*) ;; *) echo "Refusing: output must be under tutorials/output/ (gitignored)" >&2; exit 2 ;; esac

export PROD_BASE_URL=${TUTORIAL_WEB_URL:-http://localhost:${TUTORIAL_WEB_PORT:-3004}}
backend_url=${TUTORIAL_BACKEND_URL:-http://localhost:${TUTORIAL_BACKEND_PORT:-8084}}
case "$PROD_BASE_URL $backend_url" in
  http://localhost:*" "http://localhost:*|http://127.0.0.1:*" "http://127.0.0.1:*) ;;
  *) echo "Refusing: record-silent.sh records against a localhost stack only." >&2; exit 2 ;;
esac
export TUTORIAL_SEED_MANIFEST=${TUTORIAL_SEED_MANIFEST:-"$tut/work/seed/oasis-crest.out.json"}
export TUTORIAL_AUTH_STATE=${TUTORIAL_AUTH_STATE:-"$tut/.auth/superadmin-local.json"}
export TUTORIAL_RAW_DIR="$tut/raw"
export TUTORIAL_WORK_DIR="$tut/work/$id"
export TUTORIAL_SILENT_SECONDS=$seconds
[[ -f "$TUTORIAL_SEED_MANIFEST" ]] || { echo "Seed manifest missing: run tutorials/recording-stack.sh seed" >&2; exit 2; }
curl -fsS -o /dev/null "$PROD_BASE_URL/en/auth/login" \
  || { echo "Web stack is not up at $PROD_BASE_URL: run tutorials/recording-stack.sh start" >&2; exit 2; }

qa="$tut/work/demo-qa"
mkdir -p "$TUTORIAL_WORK_DIR" "$qa" "$out_dir"
log="$TUTORIAL_WORK_DIR/record.log"
: > "$log"

reset_to_snapshot() {
  if [[ "$(psql -h "${TUTORIAL_DB_HOST:-127.0.0.1}" -p "${TUTORIAL_DB_PORT:-5432}" -U postgres -Atc \
      "select 1 from pg_database where datname='${TUTORIAL_DB:-rentaxis_tutorials}_snap_pre$id'" postgres)" == 1 ]]; then
    echo "== restoring snapshot pre$id"
    "$tut/recording-stack.sh" restore "pre$id" 2>&1 | tee -a "$log"
  fi
}
delete_takes_drafts() {
  local ids
  ids=$(grep -oE 'draft_contract_id=[0-9a-f-]{36}' "$log" | cut -d= -f2 | sort -u || true)
  if [[ -n "$ids" ]]; then
    # shellcheck disable=SC2086
    node "$tut/capture/local-delete-drafts.mjs" "$TUTORIAL_SEED_MANIFEST" "$backend_url" $ids 2>&1 | tee -a "$log" || true
  fi
}
trap delete_takes_drafts EXIT

reset_to_snapshot
node "$tut/capture/local-auth.mjs" "$PROD_BASE_URL" "$TUTORIAL_AUTH_STATE" >> "$log"

echo "== proof (validate-only) $id"
(
  cd "$repo/web"
  TUTORIAL_CAPTURE_VALIDATE_ONLY=1 node ../tutorials/capture/record-tutorial.mjs \
    "$id" - "$TUTORIAL_WORK_DIR/validate.webm"
) 2>&1 | tee -a "$log"
grep -q '^scenario_validation=passed$' "$log" || { echo "Proof failed; nothing recorded." >&2; exit 1; }
delete_takes_drafts

reset_to_snapshot
echo "== capture $id"
webm="$TUTORIAL_WORK_DIR/$slug-silent.webm"
set +e
(
  cd "$repo/web"
  node ../tutorials/capture/record-tutorial.mjs "$id" - "$webm"
) 2>&1 | tee -a "$log"
capture_rc=${PIPESTATUS[0]}
set -e
raw_dir=$(grep -oE '^raw_video_dir=.*' "$log" | tail -1 | cut -d= -f2-)
reject() {
  if [[ -n "$raw_dir" && -d "$raw_dir" ]]; then
    { echo "# REJECTED $(date -u +%Y-%m-%dT%H:%M:%SZ)"; echo; echo "$1"; } > "$raw_dir/REJECTED.md"
    echo "raw take kept for review: $raw_dir"
  fi
  echo "$id REJECTED: $1" >&2
  exit 1
}
(( capture_rc == 0 )) || reject "recorder exited $capture_rc (see $log)"

echo "== render"
final="$out_dir/$slug.mp4"
ffmpeg -hide_banner -loglevel error -y -i "$webm" -an \
  -vf "scale=1920:1080:force_original_aspect_ratio=decrease,pad=1920:1080:(ow-iw)/2:(oh-ih)/2" \
  -c:v libx264 -preset medium -crf 20 -pix_fmt yuv420p -movflags +faststart "$final"

echo "== QA gates (silent)"
sheet="$qa/$slug-contact-sheet.jpg"
set +e
(
  failed=0
  ok()  { echo "  PASS  $*"; }
  bad() { echo "  FAIL  $*"; failed=1; }
  dur=$(ffprobe -v error -show_entries format=duration -of csv=p=0 "$final" | head -1)
  python3 -c "import sys; sys.exit(0 if ${dur:-0} > 3 else 1)" && ok "gate 1 readable, ${dur}s" || bad "gate 1 duration ${dur:-none}"
  err=$(ffmpeg -v error -i "$final" -f null - 2>&1 | head -5)
  [[ -z "$err" ]] && ok "gate 2 decodes clean" || bad "gate 2 decode errors: $err"
  codecs=$(ffprobe -v error -show_entries stream=codec_type,codec_name -of csv=p=0 "$final" | tr '\n' ' ')
  [[ "$codecs" == *"h264,video"* && "$codecs" != *audio* ]] && ok "gate 3 silent video: $codecs" || bad "gate 3 streams: $codecs"
  fps=$(python3 -c "print(max(0.05, 30.0 / $dur))")
  ffmpeg -v error -y -i "$final" -vf "fps=$fps,scale=384:-2,tile=6x5" -frames:v 1 "$sheet" 2>/dev/null
  [[ -s "$sheet" && $(stat -c%s "$sheet") -gt 8000 ]] && ok "gate 5 contact sheet $sheet  <- LOOK AT IT" || bad "gate 5 contact sheet"
  yavg=$(ffmpeg -v error -i "$final" -vf "select='not(mod(n\,30))',signalstats,metadata=print:key=lavfi.signalstats.YAVG:file=-" -f null - 2>/dev/null \
    | grep -oE 'YAVG=[0-9.]+' | cut -d= -f2 | sort -n | awk '{a[NR]=$1} END{if(NR)print a[int(NR/2)+1]}')
  [[ -n "$yavg" ]] && python3 -c "import sys; sys.exit(0 if 18 < $yavg < 233 else 1)" && ok "gate 7 luma $yavg" || bad "gate 7 luma ${yavg:-none}"
  exit $failed
) 2>&1 | tee "$qa/$slug-qa.txt"
qa_rc=${PIPESTATUS[0]}
set -e
(( qa_rc == 0 )) || reject "QA gates failed: $(grep FAIL "$qa/$slug-qa.txt" | tr '\n' ' ')"

trap - EXIT
delete_takes_drafts
cp "$log" "$qa/$slug-record.log"
[[ -n "$raw_dir" && "$(realpath "$raw_dir")" == "$tut/raw/"* ]] && rm -rf "$raw_dir"
[[ "$(realpath "$TUTORIAL_WORK_DIR")" == "$tut/work/$id" ]] && rm -rf "$TUTORIAL_WORK_DIR"
echo "output=$final"
echo "contact_sheet=$sheet  <- review it"
