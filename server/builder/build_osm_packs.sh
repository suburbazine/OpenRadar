#!/usr/bin/env bash
# OpenRadar OSM -> PMTiles Builder (WHM / cPanel dedicated cron or GitHub Actions)
# Extracts ONLY road centerlines (name, ref, maxspeed, oneway) and fixed enforcement cameras
# into compact single-file .pmtiles archives and atomically updates manifest.json.
set -euo pipefail

REGION="${REGION:-north-america/us/ohio}"
BASE_URL="${BASE_URL:-https://data.yourdomain.com}"
OUT_DIR="${OUT_DIR:-./public_html}"
WORK_DIR="${WORK_DIR:-/tmp/openradar-osm-build}"

for bin in curl osmium tippecanoe jq; do
    if ! command -v "$bin" >/dev/null 2>&1; then
        echo "ERROR: Missing required dependency '$bin'. Install osmium-tool, tippecanoe, curl, and jq." >&2
        exit 1
    fi
done

mkdir -p "$WORK_DIR" "$OUT_DIR/tiles"
PBF_URL="https://download.geofabrik.de/${REGION}-latest.osm.pbf"
PBF_FILE="$WORK_DIR/region.osm.pbf"

echo "[1/5] Downloading Geofabrik extract: $PBF_URL"
curl -fL --retry 3 -o "$PBF_FILE" "$PBF_URL"

echo "[2/5] Filtering roads (name + ref + maxspeed + highway + oneway)..."
osmium tags-filter -O "$PBF_FILE" \
    w/highway=motorway,motorway_link,trunk,trunk_link,primary,primary_link,secondary,secondary_link,tertiary,tertiary_link,unclassified,residential \
    -o "$WORK_DIR/roads.osm.pbf"
osmium export -O --geometry-types=linestring --output-format=geojsonseq \
    "$WORK_DIR/roads.osm.pbf" -o "$WORK_DIR/roads.geojsonl"

echo "[3/5] Filtering fixed speed & red-light cameras..."
osmium tags-filter -O "$PBF_FILE" \
    n/highway=speed_camera n/enforcement=maxspeed,traffic_signals,average_speed \
    -o "$WORK_DIR/cameras.osm.pbf"
osmium export -O --geometry-types=point --output-format=geojsonseq \
    "$WORK_DIR/cameras.osm.pbf" -o "$WORK_DIR/cameras.geojsonl"

echo "[4/5] Building PMTiles archives..."
tippecanoe --force --read-parallel \
    -o "$WORK_DIR/roads-psl.pmtiles.tmp" \
    -l roads_psl \
    -Z 10 -z 14 \
    --drop-densest-as-needed \
    --include=highway --include=name --include=ref --include=maxspeed --include=oneway \
    "$WORK_DIR/roads.geojsonl"

tippecanoe --force --read-parallel \
    -o "$WORK_DIR/cameras.pmtiles.tmp" \
    -l cameras \
    -Z 6 -z 12 \
    -r1 --no-feature-limit --no-tile-size-limit \
    --include=highway --include=enforcement --include=maxspeed --include=direction --include=name \
    "$WORK_DIR/cameras.geojsonl"

echo "[5/5] Atomically publishing to $OUT_DIR/tiles/ and updating manifest.json..."
mv -f "$WORK_DIR/roads-psl.pmtiles.tmp" "$OUT_DIR/tiles/roads-psl.pmtiles"
mv -f "$WORK_DIR/cameras.pmtiles.tmp" "$OUT_DIR/tiles/cameras.pmtiles"

NOW_UTC="$(date -u +"%Y-%m-%dT%H:%M:%SZ")"
MANIFEST_PATH="$OUT_DIR/manifest.json"
if [ -f "$MANIFEST_PATH" ]; then
    jq --arg now "$NOW_UTC" --arg base "$BASE_URL" \
        '.updatedAt = $now | .roadsPsl.url = ($base + "/tiles/roads-psl.pmtiles") | .cameras.url = ($base + "/tiles/cameras.pmtiles")' \
        "$MANIFEST_PATH" > "$MANIFEST_PATH.tmp"
    mv -f "$MANIFEST_PATH.tmp" "$MANIFEST_PATH"
fi

ls -lh "$OUT_DIR/tiles/roads-psl.pmtiles" "$OUT_DIR/tiles/cameras.pmtiles"
echo "OpenRadar PMTiles build complete at $NOW_UTC!"
