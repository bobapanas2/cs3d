#!/bin/sh
# Adds Boba Cloudstream Linux to the app menu of the current user (no root needed). Run it from the unpacked "Boba Cloudstream Linux" folder.
set -e
dir="$(cd "$(dirname "$0")" && pwd)"
icon="$dir/lib/Boba Cloudstream.png"
[ -f "$icon" ] || icon="boba-cloudstream"
apps="${XDG_DATA_HOME:-$HOME/.local/share}/applications"
mkdir -p "$apps"
cat > "$apps/boba-cloudstream.desktop" <<EOF
[Desktop Entry]
Type=Application
Name=Boba Cloudstream Linux
Comment=Watch films, series and live TV through extensions
Exec="$dir/bin/Boba Cloudstream" %u
Icon=$icon
Terminal=false
Categories=AudioVideo;Video;Player;
MimeType=x-scheme-handler/cloudstreamrepo;x-scheme-handler/cloudstreamapp;x-scheme-handler/cloudstreamsearch;x-scheme-handler/csshare;
StartupWMClass=Boba Cloudstream
EOF
command -v update-desktop-database >/dev/null 2>&1 && update-desktop-database "$apps" || true
echo "Boba Cloudstream Linux added to the app menu ($apps/boba-cloudstream.desktop)"
