#!/data/data/com.termux/files/usr/bin/bash
# Anti Gem: install a real OpenCode CLI in Termux.
#
# 1. Tries the official installer (https://opencode.ai/install).
# 2. Verifies the binary actually runs on Android/Bionic. The official Linux
#    arm64 build is glibc-based and normally fails here, so when that happens
#    we fall back to the native Android aarch64 build from
#    https://github.com/guysoft/opencode-termux (OpenCode 1.x, "opencode").
# The whole step is resumable: if a working `opencode` already exists it exits 0.
export HOME="${HOME:-/data/data/com.termux/files/home}"
export PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$HOME/.opencode/bin:$PATH"

DIR="$HOME/.antigem"
mkdir -p "$DIR" || exit 90
LOG="$DIR/install.log"
: > "$LOG"
say() { echo "[antigem] $*" | tee -a "$LOG"; }

resolve_oc() {
  for c in "$HOME/.opencode/bin/opencode" "$PREFIX/bin/opencode"; do
    if [ -x "$c" ] && "$c" --version >/dev/null 2>&1; then
      echo "$c"
      return 0
    fi
  done
  return 1
}

OC=$(resolve_oc)
if [ -n "$OC" ]; then
  say "already installed: $OC"
  say "version: $("$OC" --version 2>&1 | head -n 1)"
  exit 0
fi

TMP="$DIR/tmp"
rm -rf "$TMP"
mkdir -p "$TMP"

say "step 1/2: official OpenCode installer"
curl -fsSL --max-time 180 https://opencode.ai/install -o "$TMP/install.sh" >>"$LOG" 2>&1
if [ -s "$TMP/install.sh" ]; then
  bash "$TMP/install.sh" --no-modify-path >>"$LOG" 2>&1
  say "official installer exit=$?"
  if [ -x "$HOME/.opencode/bin/opencode" ]; then
    if "$HOME/.opencode/bin/opencode" --version >/dev/null 2>&1; then
      say "official binary runs on this device"
      OC="$HOME/.opencode/bin/opencode"
    else
      say "official glibc build does not run on Android/Termux - switching to native build"
      rm -f "$HOME/.opencode/bin/opencode"
    fi
  fi
fi

if [ -z "$OC" ]; then
  say "step 2/2: native Android aarch64 build (guysoft/opencode-termux)"
  json="$TMP/release.json"
  curl -fsSL --max-time 60 \
    "https://api.github.com/repos/guysoft/opencode-termux/releases/latest" \
    -o "$json" >>"$LOG" 2>&1 || true
  url=$(grep -o 'https://[^"]*opencode-[0-9][^"]*-android-aarch64\.zip' "$json" 2>/dev/null | head -n 1)
  if [ -z "$url" ]; then
    url="https://github.com/guysoft/opencode-termux/releases/download/v0.2.1/opencode-1.17.9-android-aarch64.zip"
    say "GitHub API unavailable; using the pinned stable native build"
  fi
  say "downloading $url"
  zip="$TMP/opencode.zip"
  curl -fL --max-time 900 -o "$zip" "$url" >>"$LOG" 2>&1 || { say "download failed"; exit 22; }
  rm -rf "$TMP/bin"
  mkdir -p "$TMP/bin"
  unzip -o "$zip" -d "$TMP/bin" >>"$LOG" 2>&1 || { say "unzip failed"; exit 23; }
  mkdir -p "$PREFIX/libexec/opencode" "$PREFIX/lib"
  if [ -f "$TMP/bin/opencode.bin" ]; then
    cp -f "$TMP/bin/opencode" "$PREFIX/bin/opencode"
    chmod 755 "$PREFIX/bin/opencode"
    cp -f "$TMP/bin/opencode.bin" "$PREFIX/libexec/opencode/opencode.bin"
    chmod 755 "$PREFIX/libexec/opencode/opencode.bin"
    for so in "$TMP/bin"/*.so; do
      [ -f "$so" ] && cp -f "$so" "$PREFIX/lib/"
    done
  elif [ -f "$TMP/bin/opencode" ]; then
    cp -f "$TMP/bin/opencode" "$PREFIX/bin/opencode"
    chmod 755 "$PREFIX/bin/opencode"
    for so in "$TMP/bin"/*.so; do
      [ -f "$so" ] && cp -f "$so" "$PREFIX/lib/"
    done
  else
    say "unexpected archive layout:"
    ls -l "$TMP/bin" | tee -a "$LOG"
    exit 24
  fi
  OC="$PREFIX/bin/opencode"
  if ! "$OC" --version >/dev/null 2>&1; then
    say "installed binary failed to start:"
    "$OC" --version 2>&1 | tail -n 10
    exit 25
  fi
fi

rm -rf "$TMP"
say "installed: $OC"
version=$("$OC" --version 2>&1 | head -n 1)
say "version: $version"
printf '%s\n' "$OC" > "$DIR/opencode.path"
date +%s > "$DIR/install.ok"
echo "$version"
exit 0
