#!/data/data/com.termux/files/usr/bin/bash
# Anti Gem: prepare Termux with the tools the OpenCode runtime needs.
# Idempotent: safe to run again after a failure.
export HOME="${HOME:-/data/data/com.termux/files/home}"
export PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$HOME/.opencode/bin:$PATH"
export DEBIAN_FRONTEND=noninteractive

DIR="$HOME/.antigem"
mkdir -p "$DIR" || { echo "cannot create $DIR"; exit 90; }
LOG="$DIR/prep.log"
: > "$LOG"

say() { echo "[antigem] $*" | tee -a "$LOG"; }

say "step 1/3: refreshing Termux package lists"
(yes | pkg update -y) >>"$LOG" 2>&1
say "pkg update finished (exit=$?)"

say "step 2/3: installing curl, unzip, tar, ripgrep, git, coreutils"
(yes | pkg install -y curl unzip tar ripgrep git coreutils procps termux-tools) >>"$LOG" 2>&1
rc=$?
tail -n 25 "$LOG"
if [ "$rc" -ne 0 ]; then
  say "dependency install failed (exit $rc)"
  exit 11
fi

say "step 3/3: verifying tools"
missing=""
for t in curl unzip tar rg; do
  if command -v "$t" >/dev/null 2>&1; then
    say "ok: $t -> $(command -v "$t")"
  else
    say "missing: $t"
    missing="$missing $t"
  fi
done
if [ -n "$missing" ]; then
  say "still missing:$missing"
  exit 12
fi

say "dependencies ready"
date +%s > "$DIR/prep.ok"
exit 0
