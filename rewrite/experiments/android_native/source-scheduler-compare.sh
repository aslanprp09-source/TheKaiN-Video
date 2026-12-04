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

read_scales() {
  # Read all three settings in one guest command without changing device configuration.
  adb_read shell '
    for name in animator_duration_scale window_animation_scale transition_animation_scale; do
      value=$(settings get global "$name") || exit 1
      printf "%s=%s\n" "$name" "$value"
    done
  '
}

if ! original=$(read_scales) || ! awk -F= '
  function valid(scale) {
    return scale == "null" || scale ~ /^[+]?([0-9]+([.][0-9]*)?|[.][0-9]+)([eE][+-]?[0-9]+)?$/
  }
  NF != 2 { exit 1 }
  $1 == "animator_duration_scale" {
    # The framework reads this setting as a float. Reject zero and out-of-range readings.
    animator = valid($2) && ($2 == "null" || ($2 + 0 >= 1.0e-45 && $2 + 0 <= 3.4028235e38))
  }
  $1 == "window_animation_scale" { window = valid($2) }
  $1 == "transition_animation_scale" { transition = valid($2) }
  END { exit !(NR == 3 && animator && window && transition) }
' <<< "$original"; then
  printf 'comparison=UNAVAILABLE\nreason=ANIMATION_SCALES_INVALID\n' >> "$status"
  exit 1
fi
printf '%s\n' "$original" >> "$status"

active_capture=
capture_failed=0
cleanup() {
  if [[ -n "$active_capture" ]]; then
    kill -TERM "$active_capture" 2>/dev/null || true
    wait "$active_capture" || true
  fi
}
trap cleanup EXIT
trap 'printf "comparison=INTERRUPTED\n" >> "$status"; exit 143' TERM
trap 'printf "comparison=INTERRUPTED\n" >> "$status"; exit 130' INT

record_scales() {
  local label=$1 output=$2 observed
  if ! observed=$(read_scales); then
    printf 'comparison=UNAVAILABLE\nreason=ANIMATION_SCALES_UNREADABLE\n' >> "$status"
    return 1
  fi
  awk -F= -v label="$label" '{ print $1 "_" label "=" $2 }' <<< "$observed" >> "$output"
  if [[ "$observed" != "$original" ]]; then
    printf 'comparison=UNAVAILABLE\nreason=ANIMATION_SCALES_CHANGED\n' >> "$status"
    return 1
  fi
}

capture() {
  local name=$1 indicator=$2 result=0 dir="$evidence/$1"
  mkdir -p "$dir"
  : > "$dir/settings.txt"
  record_scales before "$dir/settings.txt"
  timeout --kill-after=2 75 bash "$smoke" "$dir" "$indicator" > "$dir/driver.txt" 2>&1 &
  active_capture=$!
  wait "$active_capture" || result=$?
  active_capture=
  printf '%s_exit=%s\n' "$name" "$result" >> "$status"
  record_scales after "$dir/settings.txt"
  if [[ -f "$dir/status.txt" ]]; then
    cat "$dir/settings.txt" >> "$dir/status.txt"
  fi
  if [[ "$result" != 0 ]]; then capture_failed=1; fi
}

capture animated-before animated
capture static static
capture animated-after animated

if [[ "$capture_failed" == 0 ]]; then
  printf 'comparison=CAPTURES_AVAILABLE\n' >> "$status"
else
  printf 'comparison=CAPTURES_INCOMPLETE\n' >> "$status"
fi
exit "$capture_failed"
