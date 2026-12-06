#!/data/data/com.termux/files/usr/bin/bash
# Anti Gem: verify the OpenCode binary and save the managed server launcher.
export HOME="${HOME:-/data/data/com.termux/files/home}"
export PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$HOME/.opencode/bin:$PATH"

DIR="$HOME/.antigem"
mkdir -p "$DIR" || exit 90

resolve_oc() {
  if [ -f "$DIR/opencode.path" ]; then
    p=$(head -n 1 "$DIR/opencode.path" 2>/dev/null)
    if [ -n "$p" ] && [ -x "$p" ]; then echo "$p"; return 0; fi
  fi
  for c in "$HOME/.opencode/bin/opencode" "$PREFIX/bin/opencode"; do
    if [ -x "$c" ]; then echo "$c"; return 0; fi
  done
  return 1
}

OC=$(resolve_oc)
if [ -z "$OC" ]; then
  echo "opencode executable not found - run the install step"
  exit 31
fi

version=$("$OC" --version 2>&1 | head -n 1)
if [ -z "$version" ]; then
  echo "opencode --version returned nothing"
  exit 32
fi
echo "executable: $OC"
echo "version: $version"
printf '%s\n' "$OC" > "$DIR/opencode.path"

help=$("$OC" serve --help 2>&1)
if echo "$help" | grep -q -- '--hostname'; then
  echo "serve --hostname: supported"
else
  echo "serve --hostname: not advertised (default bind is used)"
fi
if echo "$help" | grep -q -- '--port'; then
  echo "serve --port: supported"
else
  echo "serve --port: not advertised (default port is used)"
fi

date +%s > "$DIR/verify.ok"
echo "runtime ready"
exit 0
