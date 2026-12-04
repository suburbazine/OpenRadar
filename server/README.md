# OpenRadar Static Data Server (WHM / cPanel Dedicated)

Zero-database, zero-Docker static hosting for OpenRadar's drop-in `manifest.json` and `.pmtiles` vector archives.

## 1. Create a cPanel Subdomain
1. In cPanel, create a subdomain such as `data.yourdomain.com` with AutoSSL enabled (HTTPS required).
2. Copy everything in `public_html/` into that subdomain's document root (e.g. `/home/<user>/data.yourdomain.com/`).
3. Edit `manifest.json` and replace `https://data.yourdomain.com` with your real HTTPS subdomain.

## 2. Build OSM Road/PSL & Camera PMTiles Packs
On your dedicated WHM server (AlmaLinux / Rocky / Ubuntu) via SSH:
```bash
# Install build tools once (Ubuntu/Debian example; on Alma/Rocky use epel + tippecanoe build)
sudo apt-get update && sudo apt-get install -y osmium-tool curl jq tippecanoe

# Fast single-state test (~30-80 MB, ~2 minutes)
REGION="us/ohio" \
BASE_URL="https://data.yourdomain.com" \
OUT_DIR="/home/<cpanel_user>/data.yourdomain.com" \
bash builder/build_osm_packs.sh

# Full Continental US (~2.0-3.5 GB, ~20-35 minutes on dedicated server)
REGION="north-america/us" \
BASE_URL="https://data.yourdomain.com" \
OUT_DIR="/home/<cpanel_user>/data.yourdomain.com" \
bash builder/build_osm_packs.sh
```

## 3. Schedule Monthly Auto-Refresh (Cron)
```cron
0 4 1 * * REGION=north-america/us BASE_URL=https://data.yourdomain.com OUT_DIR=/home/<cpanel_user>/data.yourdomain.com /opt/openradar/build_osm_packs.sh >> /var/log/openradar-build.log 2>&1
```

## 4. Connect OpenRadar App
Open **OpenRadar -> Settings -> Drop-In Manifest URL**, paste `https://data.yourdomain.com/manifest.json`, and tap **Load Manifest**.

> Tip: Putting **Cloudflare Free DNS/CDN** in front of `data.yourdomain.com` caches HTTP `Range:` chunks at the edge so thousands of drivers add virtually zero load to your WHM server.
