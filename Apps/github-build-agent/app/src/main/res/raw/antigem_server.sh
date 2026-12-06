#!/data/data/com.termux/files/usr/bin/bash
# Anti Gem managed OpenCode server (runs inside Termux, in the background).
# Usage: antigem-server.sh start|stop|restart|status [port] [provider]
# The optional server password and provider API key are read from stdin.
export HOME="${HOME:-/data/data/com.termux/files/home}"
export PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
export PATH="$PREFIX/bin:$HOME/.opencode/bin:$PATH"

DIR="$HOME/.antigem"
PIDFILE="$DIR/server.pid"
LOGFILE="$DIR/server.log"
mkdir -p "$DIR" 2>/dev/null

action="${1:-start}"
port="${2:-4096}"
provider="${3:-}"
pass=""
key=""
# The password and provider key arrive on stdin so they never appear in
# /proc/<pid>/cmdline while the launcher runs.
if [ ! -t 0 ]; then
  IFS= read -r pass || true
  IFS= read -r key || true
fi

resolve_oc() {
  if [ -f "$DIR/opencode.path" ]; then
    p=$(head -n 1 "$DIR/opencode.path" 2>/dev/null)
    if [ -n "$p" ] && [ -x "$p" ]; then echo "$p"; return 0; fi
  fi
  for p in "$HOME/.opencode/bin/opencode" "$PREFIX/bin/opencode"; do
    if [ -x "$p" ]; then echo "$p"; return 0; fi
  done
  command -v opencode 2>/dev/null || true
}

alive() { [ -n "${1:-}" ] && kill -0 "$1" 2>/dev/null; }
is_opencode() {
  [ -n "${1:-}" ] && [ -r "/proc/$1/cmdline" ] || return 1
  tr '\0' ' ' < "/proc/$1/cmdline" | grep -q opencode
}
read_pid() { cat "$PIDFILE" 2>/dev/null; }

stop_server() {
  if [ ! -f "$PIDFILE" ]; then
    echo "not running"
    return 0
  fi
  pid=$(read_pid)
  if ! alive "$pid"; then
    rm -f "$PIDFILE"
    echo "stale pidfile removed"
    return 0
  fi
  if ! is_opencode "$pid"; then
    rm -f "$PIDFILE"
    echo "refusing to kill pid $pid: not an opencode process"
    return 1
  fi
  kill "$pid" 2>/dev/null
  i=0
  while alive "$pid" && [ "$i" -lt 40 ]; do
    sleep 0.25
    i=$((i + 1))
  done
  alive "$pid" && kill -9 "$pid" 2>/dev/null
  rm -f "$PIDFILE"
  echo "stopped pid=$pid"
  command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock
  return 0
}

case "$action" in
  stop)
    stop_server
    exit $?
    ;;
  status)
    pid=$(read_pid)
    if alive "$pid"; then
      echo "running pid=$pid port=$port"
    else
      echo "stopped"
    fi
    exit 0
    ;;
esac

# start / restart: never create a second managed process
if [ -f "$PIDFILE" ]; then
  pid=$(read_pid)
  if alive "$pid" && is_opencode "$pid"; then
    if [ "$action" = "restart" ]; then
      stop_server || exit 1
    else
      echo "already running pid=$pid"
      exit 0
    fi
  else
    rm -f "$PIDFILE"
  fi
fi

OC=$(resolve_oc)
if [ -z "$OC" ]; then
  echo "opencode executable not found - finish runtime setup first"
  exit 2
fi

# Never run a duplicate: if something already answers on the port, report it
# instead of starting a second server (and never kill an unknown process).
if command -v curl >/dev/null 2>&1; then
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 1 \
    "http://127.0.0.1:$port/config" 2>/dev/null || true)
  if [ -n "$code" ] && [ "$code" != "000" ]; then
    echo "something is already listening on 127.0.0.1:$port (HTTP $code)"
    echo "not starting a duplicate; stop that process or choose another port"
    exit 7
  fi
fi

case "$provider" in
  openai) export OPENAI_API_KEY="$key" ;;
  anthropic) export ANTHROPIC_API_KEY="$key" ;;
  google) export GOOGLE_GENERATIVE_AI_API_KEY="$key" ; export GEMINI_API_KEY="$key" ;;
  groq) export GROQ_API_KEY="$key" ;;
  openrouter) export OPENROUTER_API_KEY="$key" ;;
esac
[ -n "$pass" ] && export OPENCODE_SERVER_PASSWORD="$pass"

command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock

: > "$LOGFILE"
cd "$HOME" || exit 3

help=$("$OC" serve --help 2>&1)
if ! echo "$help" | grep -q -- '--port'; then
  echo "this opencode build has no --port flag; cannot bind 127.0.0.1:$port"
  exit 8
fi
set -- serve
echo "$help" | grep -q -- '--hostname' && set -- "$@" --hostname 127.0.0.1
set -- "$@" --port "$port"

nohup "$OC" "$@" >>"$LOGFILE" 2>&1 &
pid=$!
disown 2>/dev/null || true
echo "$pid" > "$PIDFILE"

i=0
while [ "$i" -lt 120 ]; do
  if ! alive "$pid"; then
    echo "server exited during startup (pid=$pid)"
    tail -n 60 "$LOGFILE"
    rm -f "$PIDFILE"
    exit 4
  fi
  code=$(curl -s -o /dev/null -w '%{http_code}' --max-time 2 \
    "http://127.0.0.1:$port/config" 2>/dev/null || true)
  if [ -n "$code" ] && [ "$code" != "000" ]; then
    echo "listening pid=$pid port=$port http=$code"
    echo "url: http://127.0.0.1:$port"
    exit 0
  fi
  sleep 0.5
  i=$((i + 1))
done

echo "startup timed out after 60s"
tail -n 60 "$LOGFILE"
exit 5
