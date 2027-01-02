#!/usr/bin/env bash
# Keep the bundled MDK framework self-contained. The prebuilt mdk binary carries
# absolute Homebrew/USR-local rpaths from its build host; when those directories
# exist they load a second FFmpeg/libass stack into Marco Movie and can leave
# the MDK fallback stuck without a prepare callback. MDK ships its own
# libffmpeg.9.dylib, so remove only these external rpaths before signing.
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 /path/to/marco_movie.app" >&2
  exit 64
fi

app="$1"
mdk="$app/Contents/Frameworks/mdk.framework/Versions/A/mdk"
if [[ ! -f "$mdk" ]]; then
  echo "MDK executable not found: $mdk" >&2
  exit 66
fi

for rpath in /opt/homebrew/lib /usr/local/lib; do
  if otool -l "$mdk" | grep -Fq "path $rpath "; then
    install_name_tool -delete_rpath "$rpath" "$mdk"
  fi
done

if otool -l "$mdk" | grep -Eq 'path (/opt/homebrew/lib|/usr/local/lib) '; then
  echo "external library rpath still present in $mdk" >&2
  exit 65
fi

# Editing load commands invalidates the nested framework signature. Re-sign it
# ad hoc now; the caller re-signs the enclosing app after all frameworks are ready.
codesign --force --sign - "$app/Contents/Frameworks/mdk.framework"
