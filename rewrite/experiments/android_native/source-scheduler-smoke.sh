#!/usr/bin/env bash
set -Eeuo pipefail

evidence="${1:?Separate source scheduler evidence directory required}"
indicator="${2:?Analysis indicator variant required}"
case "$indicator" in
  animated|static) ;;
  *) exit 1 ;;
esac
mkdir -p "$evidence"
status="$evidence/status.txt"
serial="${ANDROID_SERIAL:-}"
app=com.thekain.video.rebuild
runner=com.thekain.video.rebuild.test/androidx.test.runner.AndroidJUnitRunner
test_class='com.thekain.video.OwnedIsolatedUiTest#realHomeAnalyzesOwnedPageAndKeepsUncheckedDownloadDisabled'
session="thekain-source-scheduler-$BASHPID-$RANDOM"
device_trace="/data/misc/perfetto-traces/$session.pftrace"
config="$evidence/perfetto-config.pbtxt"
printf 'diagnostic_only=true\ngrants_acceptance=false\nsource_sha=%s\nserial=%s\nmethod=%s\nindicator=%s\n' \
  "${GITHUB_SHA:-unknown}" "$serial" "$test_class" "$indicator" > "$status"

adb_call() {
  local limit=$1
  shift
  timeout --kill-after=1 "$limit" adb -s "$serial" "$@"
}

logged() {
  local step=$1 output=$2 result=0
  shift 2
  "$@" > "$evidence/$output" 2>&1 || result=$?
  printf '%s_exit=%s\n' "$step" "$result" >> "$status"
  return "$result"
}

if [[ "$serial" != emulator-5554 ]]; then
  printf 'capture=UNAVAILABLE\nreason=CI_EMULATOR_REQUIRED\n' >> "$status"
  exit 1
fi
if ! command -v adb >/dev/null; then
  printf 'capture=UNAVAILABLE\nreason=ADB_MISSING\n' >> "$status"
  exit 1
fi

preflight_result=0
adb_call 5 shell '
  printf "api=%s\n" "$(getprop ro.build.version.sdk)"
  printf "boot_complete=%s\n" "$(getprop sys.boot_completed)"
  printf "fingerprint=%s\n" "$(getprop ro.build.fingerprint)"
  printf "abi=%s\n" "$(getprop ro.product.cpu.abi)"
  command -v perfetto && pm path com.thekain.video.rebuild && pm list instrumentation com.thekain.video.rebuild
' 2>&1 | tr -d '\r' > "$evidence/preflight.txt" || preflight_result=$?
printf 'preflight_exit=%s\n' "$preflight_result" >> "$status"
if [[ "$preflight_result" != 0 ]] || ! grep -Fxq 'api=29' "$evidence/preflight.txt" ||
   ! grep -Fxq 'boot_complete=1' "$evidence/preflight.txt" ||
   ! grep -Fxq "instrumentation:$runner (target=$app)" "$evidence/preflight.txt"; then
  printf 'capture=UNAVAILABLE\nreason=API_29_APP_PREFLIGHT\n' >> "$status"
  exit 1
fi

# Android 10 help can return nonzero. The actual session commands confirm support.
logged perfetto_help perfetto-help.txt adb_call 3 shell perfetto --help || true

cat > "$config" <<'PERFETTO'
buffers { size_kb: 32768 fill_policy: RING_BUFFER }
buffers { size_kb: 1024 fill_policy: RING_BUFFER }
duration_ms: 57000
write_into_file: true
file_write_period_ms: 1000
flush_period_ms: 1000
max_file_size_bytes: 67108864
data_sources {
  config {
    name: "linux.ftrace"
    target_buffer: 0
    ftrace_config {
      ftrace_events: "sched/sched_switch"
      ftrace_events: "sched/sched_waking"
      ftrace_events: "sched/sched_wakeup"
      ftrace_events: "ftrace/print"
      atrace_apps: "com.thekain.video.rebuild"
    }
  }
}
data_sources {
  config {
    name: "linux.process_stats"
    target_buffer: 1
    process_stats_config { scan_all_processes_on_start: true }
  }
}
PERFETTO

if ! logged force_stop force-stop.txt adb_call 4 shell am force-stop "$app"; then
  printf 'capture=UNAVAILABLE\nreason=APP_FORCE_STOP\n' >> "$status"
  exit 1
fi
logged journal_sizes_before journal-sizes-before.txt adb_call 3 exec-out run-as "$app" wc -c \
  files/isolated-evidence.jsonl files/isolated-source-evidence.jsonl || true

stop_pending=true
cleanup() {
  if [[ "$stop_pending" == true ]]; then
    logged perfetto_cleanup_stop perfetto-cleanup-stop.txt adb_call 3 shell perfetto --attach="$session" --stop || true
  fi
  logged perfetto_cleanup_file perfetto-cleanup-file.txt adb_call 3 shell rm -f "$device_trace" || true
}
trap cleanup EXIT
trap 'printf "capture=INTERRUPTED\n" >> "$status"; exit 124' TERM INT

start_result=0
logged perfetto_start perfetto-start.txt adb_call 5 shell perfetto --txt -c - --detach="$session" -o "$device_trace" < "$config" || start_result=$?
detach_result=0
logged perfetto_detached perfetto-detached.txt adb_call 3 shell perfetto --is_detached="$session" || detach_result=$?
if [[ "$start_result" != 0 || "$detach_result" != 0 ]]; then
  printf 'capture=UNAVAILABLE\nreason=PERFETTO_SESSION_NOT_CONFIRMED\n' >> "$status"
  exit 1
fi

instrumentation_result=0
logged instrumentation instrumentation.txt adb_call 54 shell am instrument -w -r \
  -e class "$test_class" -e sourceAnalysisIndicator "$indicator" \
  -e listener com.thekain.video.UiFailureListener "$runner" || instrumentation_result=$?
if [[ "$instrumentation_result" == 124 || "$instrumentation_result" == 137 ]]; then
  printf 'instrumentation_report=COMMAND_TIMEOUT\n' >> "$status"
elif grep -Eq '^OK \(1 test\)[[:space:]]*$' "$evidence/instrumentation.txt"; then
  printf 'instrumentation_report=JUNIT_OK\n' >> "$status"
elif grep -Eq 'FAILURES!!!|INSTRUMENTATION_(FAILED|ABORTED)|shortMsg=' "$evidence/instrumentation.txt"; then
  printf 'instrumentation_report=JUNIT_FAILURE\n' >> "$status"
else
  printf 'instrumentation_report=NO_JUNIT_RESULT\n' >> "$status"
fi

stop_result=0
logged perfetto_stop perfetto-stop.txt adb_call 4 shell perfetto --attach="$session" --stop || stop_result=$?
# Exit 2 means the duration/size limit may already have ended the detached session.
if [[ "$stop_result" == 0 || "$stop_result" == 2 ]]; then
  stop_pending=false
else
  printf 'trace_finalization=UNCONFIRMED\n' >> "$status"
fi
pull_result=0
logged perfetto_pull perfetto-pull.txt adb_call 6 pull "$device_trace" "$evidence/source.pftrace" || pull_result=$?

copy_journal() {
  local name=$1 remote=$2 result=0
  adb_call 3 exec-out run-as "$app" cat "$remote" > "$evidence/$name-journal.jsonl" 2>> "$evidence/journal-errors.txt" || result=$?
  printf '%s_journal_exit=%s\n' "$name" "$result" >> "$status"
}
copy_journal runtime files/isolated-evidence.jsonl
copy_journal source files/isolated-source-evidence.jsonl

if [[ "$pull_result" == 0 && -s "$evidence/source.pftrace" ]]; then
  printf 'capture=TRACE_AVAILABLE\n' >> "$status"
else
  printf 'capture=UNAVAILABLE\nreason=PERFETTO_TRACE_MISSING\n' >> "$status"
  exit 1
fi
