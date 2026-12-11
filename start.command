#!/usr/bin/env bash
# Double-click this file (macOS) to start WiZ Screen Sync and open it in your browser.
# Close the window or press Ctrl-C to stop the server.
#   PORT=8001 ./start.command     use another port
#   NO_BROWSER=1 ./start.command  start without opening a browser tab
cd "$(dirname "$0")" || exit 1

PORT="${PORT:-8000}"
URL="http://127.0.0.1:$PORT"

open_browser() {
  [ -n "$NO_BROWSER" ] && return
  open "$URL" 2>/dev/null || xdg-open "$URL" 2>/dev/null || echo "Open $URL in your browser."
}

pause_on_error() {
  echo
  read -r -p "Press Enter to close..." _
  exit 1
}

# Already running? Just open the page.
if curl -sf -o /dev/null "$URL/api/config"; then
  echo "WiZ Screen Sync is already running at $URL"
  open_browser
  exit 0
fi

# First run: create the virtualenv and install dependencies.
if [ ! -x .venv/bin/uvicorn ]; then
  echo "First run: setting up (this takes a minute)..."
  python3 -m venv .venv && .venv/bin/pip install -q -r requirements.txt || {
    echo "Setup failed. Check that Python 3 is installed."
    pause_on_error
  }
fi

.venv/bin/uvicorn app.main:app --host 127.0.0.1 --port "$PORT" &
SERVER=$!
trap 'kill "$SERVER" 2>/dev/null; wait "$SERVER" 2>/dev/null' EXIT INT TERM HUP

# Wait up to ~10s for the server to answer, bailing out if it died (e.g. port in use).
for _ in $(seq 1 50); do
  kill -0 "$SERVER" 2>/dev/null || { echo "The server stopped unexpectedly (is port $PORT in use?)."; pause_on_error; }
  curl -sf -o /dev/null "$URL/api/config" && break
  sleep 0.2
done

open_browser
echo
echo "WiZ Screen Sync is running at $URL"
echo "(macOS: allow Screen Recording for Terminal in System Settings > Privacy & Security)"
echo "Press Ctrl-C or close this window to stop."
wait "$SERVER"
