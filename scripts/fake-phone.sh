#!/usr/bin/env bash
# Dev helper: pretend to be a phone and send a small 2-part game to the running PC app over
# loopback (the same path the USB tunnel uses), slowly enough to watch the tiles fill.
# Usage: scripts/fake-phone.sh [game-name] [port] [bytes-per-second]
set -euo pipefail
GAME="${1:-demo}"; PORT="${2:-54820}"; RATE="${3:-400k}"
BASE="http://127.0.0.1:$PORT/api/v1"
WHO=(--noproxy '*' -H "X-Tessura-Device-Id: fake-phone-0001" -H "X-Tessura-Device: Test Phone")
TMP="$(mktemp -d)"; trap 'rm -rf "$TMP"' EXIT

python - "$TMP" "$GAME" <<'PY'
import os, sys, zipfile
tmp, game = sys.argv[1], sys.argv[2]
for i in (1, 2):
    with zipfile.ZipFile(os.path.join(tmp, f"{game}part{i}.zip"), "w", zipfile.ZIP_STORED) as z:
        z.writestr(f"{game}/data{i}.bin", os.urandom(1_500_000))
PY

sha() { sha256sum "$1" | cut -d' ' -f1; }
size() { stat -c %s "$1"; }
P1="$TMP/${GAME}part1.zip"; P2="$TMP/${GAME}part2.zip"; ID="fake-$(date +%s)"

curl -sS -o /dev/null "${WHO[@]}" "$BASE/status"
curl -sS -o /dev/null "${WHO[@]}" -X POST "$BASE/batches" -d "{\"batch_id\":\"$ID\",\"group_name\":\"$GAME\",\"transfer_action\":\"COPY\",\"auto_extract\":true,\"device_name\":\"Test Phone\",\"parts\":[{\"part_name\":\"${GAME}part1.zip\",\"part_index\":1,\"size_bytes\":$(size "$P1"),\"sha256\":\"$(sha "$P1")\"},{\"part_name\":\"${GAME}part2.zip\",\"part_index\":2,\"size_bytes\":$(size "$P2"),\"sha256\":\"$(sha "$P2")\"}]}"
for f in "$P1" "$P2"; do
  curl -sS -o /dev/null "${WHO[@]}" --limit-rate "$RATE" -X PUT -H "X-Offset: 0" --data-binary "@$f" "$BASE/batches/$ID/parts/$(basename "$f")"
  echo "sent $(basename "$f")"
done
sleep 2
curl -sS "${WHO[@]}" "$BASE/batches/$ID" | python -c "import json,sys; b=json.load(sys.stdin); print('PC says:', b['status'], '| from', b.get('device_name'), '|', b['staging_dir'])"
