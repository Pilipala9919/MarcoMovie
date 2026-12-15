#!/bin/sh
# Launcher shared by the Arch package (/usr/bin/marco-movie) and AppImage
# (AppRun). The Flutter bundle keeps `data/` and `lib/` beside the engine
# binary, so always exec that binary instead of the launcher itself.
if [ -n "$APPDIR" ] && [ -x "$APPDIR/usr/lib/marco-movie/marco_movie" ]; then
  exec "$APPDIR/usr/lib/marco-movie/marco_movie" "$@"
fi
exec /opt/marco-movie/marco_movie "$@"
