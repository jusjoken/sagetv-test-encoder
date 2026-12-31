#!/bin/sh
# Builds the encoder command line from environment variables. Any arguments passed to the
# container are used verbatim instead (e.g. `docker run ... --bind 0.0.0.0 9000 /var/tv`).
set -e
if [ "$#" -gt 0 ]; then
  exec java -jar /app/sagetv-test-encoder.jar "$@"
fi
set -- --bind "${BIND:-0.0.0.0}" --fail-after "${FAIL_AFTER:-0}" --fail-every "${FAIL_EVERY:-1}"
# MAPPINGS: semicolon-separated <sagetv-prefix>=<local-dir> entries.
if [ -n "$MAPPINGS" ]; then
  old_ifs=$IFS; IFS=';'
  for m in $MAPPINGS; do
    [ -n "$m" ] && set -- "$@" --map "$m"
  done
  IFS=$old_ifs
fi
exec java -jar /app/sagetv-test-encoder.jar "$@" "${PORTS:-9000}" "${RECORDING_DIR:-/var/tv}"
