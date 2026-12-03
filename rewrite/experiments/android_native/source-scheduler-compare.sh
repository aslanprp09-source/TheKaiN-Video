#!/usr/bin/env bash
set -Eeuo pipefail

evidence="${1:?Separate source scheduler comparison directory required}"
mkdir -p "$evidence"
status="$evidence/status.txt"
settings_log="$evidence/settings.txt"
smoke="$(dirname -- "${BASH_SOURCE[0]}")/source-scheduler-smoke.sh"
serial="${ANDROID_SERIAL:-}"
printf 'diagnostic_only=true\ngrants_acceptance=false\nsource_sha=%s\nserial=%s\n' \
  "${GITHUB_SHA:-unknown}" "$serial" > "$status"

adb_read() {
  timeout --foreground --kill-after=1 3 adb -s "$serial" "$@" 2>> "$settings_log" | tr -d '\r'
}

if [[ "$serial" != emulator-5554 ]] || ! command -v adb >/dev/null; then
  printf 'comparison=UNAVAILABLE\nreason=CI_EMULATOR_REQUIRED\n' >> "$status"
  exit 1
fi
if ! api=$(adb_read shell getprop ro.build.version.sdk) || [[ "$api" != 29 ]]; then
  printf 'comparison=UNAVAILABLE\nreason=API_29_REQUIRED\n' >> "$status"
  exit 1
fi
printf 'api=%s\n' "$api" >> "$status"

numeric='^[+-]?([0-9]+([.][0-9]*)?|[.][0-9]+)([eE][+-]?[0-9]+)?$'
if ! original=$(adb_read shell settings get global animator_duration_scale) ||
   [[ "$original" != null && ! "$original" =~ $numeric ]]; then
  printf 'comparison=UNAVAILABLE\nreason=ORIGINAL_ANIMATOR_SCALE_UNREADABLE\n' >> "$status"
  exit 1
fi
printf 'original_animator_duration_scale=%s\n' "$original" >> "$status"

# The value is checked above before passing it as a literal to the device shell.
restore_command="settings put global animator_duration_scale '$original'"
if [[ "$original" == null ]]; then
  restore_command='settings delete global animator_duration_scale >/dev/null'
fi
restore_pending=false
active_capture=
capture_failed=0

restore_scale() {
  local observed
  if ! observed=$(adb_read shell "$restore_command && settings get global animator_duration_scale") ||
     [[ "$observed" != "$original" ]]; then
    printf 'animator_duration_scale_restored=false\n' >> "$status"
    return 1
  fi
  restore_pending=false
  printf 'animator_duration_scale_restored=true\nrestored_animator_duration_scale=%s\n' "$observed" >> "$status"
}

cleanup() {
  local result=$?
  trap - EXIT
  trap '' INT TERM
  if [[ -n "$active_capture" ]]; then
    kill -TERM "$active_capture" 2>/dev/null || true
  fi
  if [[ "$restore_pending" == true ]]; then
    restore_scale || result=1
  fi
  if [[ -n "$active_capture" ]]; then
    wait "$active_capture" || true
  fi
  exit "$result"
}
trap cleanup EXIT
trap 'printf "comparison=INTERRUPTED\n" >> "$status"; exit 143' TERM
trap 'printf "comparison=INTERRUPTED\n" >> "$status"; exit 130' INT

capture() {
  local name=$1 result=0
  mkdir -p "$evidence/$name"
  timeout --kill-after=2 75 bash "$smoke" "$evidence/$name" > "$evidence/$name/driver.txt" 2>&1 &
  active_capture=$!
  wait "$active_capture" || result=$?
  active_capture=
  printf '%s_exit=%s\n' "$name" "$result" >> "$status"
  if [[ "$result" != 0 ]]; then capture_failed=1; fi
}

capture default-before
restore_pending=true
if ! applied=$(adb_read shell 'settings put global animator_duration_scale 0 && settings get global animator_duration_scale') ||
   [[ "$applied" != 0 ]]; then
  printf 'comparison=UNAVAILABLE\nreason=ANIMATOR_SCALE_ZERO_UNCONFIRMED\n' >> "$status"
  exit 1
fi
printf 'animations_off_animator_duration_scale=%s\n' "$applied" >> "$status"
capture animations-off
if ! restore_scale; then
  printf 'comparison=UNAVAILABLE\nreason=ANIMATOR_SCALE_RESTORE_UNCONFIRMED\n' >> "$status"
  exit 1
fi
capture default-after

if [[ "$capture_failed" == 0 ]]; then
  printf 'comparison=CAPTURES_AVAILABLE\n' >> "$status"
else
  printf 'comparison=CAPTURES_INCOMPLETE\n' >> "$status"
fi
exit "$capture_failed"
