#!/usr/bin/env bash
set -euo pipefail

# Usage:
#   import_zip.sh <zip-file> [category] [project-name]
# Example:
#   import_zip.sh /sdcard/Download/mygame.zip Games mygame
#
# Extracts a source zip into My-Android-Projects/<category>/<project-name>/
# Then runs detection and prints project info.
# Does NOT delete the zip. Does NOT overwrite existing project unless OVERWRITE=1.

ZIP_PATH="${1:-}"
CATEGORY="${2:-Apps}"
NAME="${3:-}"
WORKSPACE="$(cd "$(dirname "$0")/../.." && pwd)"

if [ -z "$ZIP_PATH" ]; then
  echo "Usage: import_zip.sh <zip-file> [category] [project-name]" >&2
  echo "Categories: Games Apps Websites Other" >&2
  exit 2
fi
if [ ! -f "$ZIP_PATH" ]; then
  echo "ERROR: zip not found: $ZIP_PATH" >&2
  exit 2
fi

case "$CATEGORY" in
  Games|Apps|Websites|Other) ;;
  *) echo "ERROR: invalid category '$CATEGORY' (use Games/Apps/Websites/Other)" >&2; exit 2;;
esac

if [ -z "$NAME" ]; then
  base="$(basename "$ZIP_PATH")"
  NAME="${base%.zip}"
  NAME="${NAME%.ZIP}"
  # sanitize
  NAME="$(echo "$NAME" | tr ' ' '-' | tr -cd 'A-Za-z0-9._-')"
fi
if [ -z "$NAME" ]; then
  echo "ERROR: could not derive project name" >&2; exit 2
fi

DEST="$WORKSPACE/$CATEGORY/$NAME"
if [ -e "$DEST" ]; then
  if [ "${OVERWRITE:-0}" = "1" ]; then
    echo "OVERWRITE=1 set, replacing existing: $DEST"
    rm -rf "$DEST"
  else
    echo "ERROR: destination already exists: $DEST" >&2
    echo "Set OVERWRITE=1 to replace (this deletes that destination folder only)." >&2
    exit 3
  fi
fi

TMPDIR_EXTRACT="$(mktemp -d "${TMPDIR:-/data/user/0/ai.antigem/files/usr/tmp}/import-XXXXXX")"
cleanup() { rm -rf "$TMPDIR_EXTRACT"; }
trap cleanup EXIT

echo "Extracting: $ZIP_PATH"
unzip -q "$ZIP_PATH" -d "$TMPDIR_EXTRACT"

# If zip contains a single top-level folder, use its contents
shopt -s dotglob nullglob
entries=("$TMPDIR_EXTRACT"/*)
if [ ${#entries[@]} -eq 1 ] && [ -d "${entries[0]}" ]; then
  SRC_ROOT="${entries[0]}"
else
  SRC_ROOT="$TMPDIR_EXTRACT"
fi

mkdir -p "$(dirname "$DEST")"
cp -a "$SRC_ROOT" "$DEST"

echo "Imported to: $DEST"
echo ""
echo "Detection:"
bash "$WORKSPACE/Shared/scripts/detect_android_project.sh" "$DEST" || true
