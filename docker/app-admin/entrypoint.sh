#!/bin/sh
# Runs the JWT validator and nginx until one of them exits or a signal arrives, then stops both.
# Exits with 0 after a signal, otherwise with the status of the process that exited first (1 if that was 0).
set -u

node /app/index.js &
jwt_pid=$!

nginx -g 'daemon off;' &
nginx_pid=$!

stop() {
  trap '' TERM INT
  echo "Shutting down..."
  kill -TERM "$jwt_pid" "$nginx_pid" 2>/dev/null
  wait
}

trap 'stop; exit 0' TERM INT

while kill -0 "$jwt_pid" 2>/dev/null && kill -0 "$nginx_pid" 2>/dev/null; do
  sleep 1
done

if kill -0 "$jwt_pid" 2>/dev/null; then
  exited_pid=$nginx_pid
else
  exited_pid=$jwt_pid
fi
wait "$exited_pid"
exit_code=$?

stop
[ "$exit_code" -ne 0 ] || exit_code=1
exit "$exit_code"
