#!/usr/bin/env bash
# Runs the in-app Band-SCNet (Oppo) benchmark for every engine and
# execution provider the module supports, and prints the results.
#
# The app benchmarks the real playback step: analysis (8 x 2048 rFFT) ->
# 29-tensor inference -> 11-frame overlap-add synthesis, one 4096-sample block
# at 48 kHz per iteration (85.33 ms of audio). Iteration time is derived from
# the reported real-time factor: ms = 85.333 / rtf.
#
# Prerequisites:
#   * module installed
#   * band_scnet.onnx / band_scnet.mnn / models.json pushed to /data/local/tmp,
#     with models.json and the two models copied into the module's own storage:
#       adb shell "run-as org.francasio.sing mkdir -p files/models"
#       adb shell "run-as org.francasio.sing sh -c \
#         'cp /data/local/tmp/band_scnet.* files/models/ && \
#          cp /data/local/tmp/models.json files/models.json'"
#
# Known device limits (OnePlus CPH2645, SM8650, Android 17):
#   * NNAPI is not usable, so that case is not run.
#   * MNN's QNN session is created but its first run fails on this graph, so
#     "MNN QNN HTP" reports the CPU fallback.
#
# Usage: ./tools/bandscnet_bench_device.sh [threads] [timeout_seconds] [repeats]
set -u

PKG="org.francasio.sing"
ACT="$PKG/.ui.MainActivity"
THREADS="${1:-4}"
TIMEOUT="${2:-60}"
REPEATS="${3:-1}"

if ! adb shell pm path "$PKG" >/dev/null 2>&1; then
  echo "error: $PKG is not installed on the attached device" >&2
  exit 1
fi

run_case() {
  local label="$1" model="$2" target="$3"; shift 3
  adb logcat -c >/dev/null 2>&1
  # The app refreshes files/models.json from the published catalog, which does
  # not list Band-SCNet yet. Restore the local catalog before every case.
  adb shell "run-as $PKG cp /data/local/tmp/models.json files/models.json" >/dev/null 2>&1
  # No force-stop: the activity is singleTask and re-runs the benchmark from
  # onNewIntent, so the screen does not flash a restart for every case.
  adb shell am start -n "$ACT" \
    --ez run_benchmark true \
    --es model_id "$model" \
    --es hardware_target "$target" \
    --ei threads "$THREADS" "$@" >/dev/null 2>&1

  local waited=0
  while [ "$waited" -lt "$TIMEOUT" ]; do
    sleep 2
    waited=$((waited + 2))
    adb logcat -d -s AppleSing_Bench 2>/dev/null \
      | grep -q "Benchmark intent result\|Benchmark failed" && break
  done

  local provider result sanity
  provider=$(adb logcat -d -s AppleSing_Bench 2>/dev/null \
    | grep "Backend initialized" | tail -1 | sed 's/.*provider=//')
  result=$(adb logcat -d -s AppleSing_Bench 2>/dev/null \
    | grep "Benchmark intent result" | tail -1 | sed 's/.*Benchmark intent result: //')
  sanity=$(adb logcat -d -s AppleSing_Bench 2>/dev/null \
    | grep "Band-SCNet output" | tail -1 | sed 's/.*Band-SCNet output: //')
  printf '%-20s %-44s %s | %s\n' \
    "$label" "${provider:-?}" "${result:-NO RESULT}" "${sanity:-no output check}"
}

for repeat in $(seq 1 "$REPEATS"); do
  echo "=== run $repeat of $REPEATS (threads=$THREADS, block=85.33 ms)"
  run_case "ORT CPU"        band_scnet_onnx_fp32 CPU
  run_case "ORT WebGPU"     band_scnet_onnx_fp32 GPU
  run_case "ORT QNN HTP"    band_scnet_onnx_fp32 NPU
  run_case "MNN CPU"        band_scnet_mnn_fp32  CPU
  run_case "MNN GPU"        band_scnet_mnn_fp32  GPU
  run_case "MNN QNN HTP"    band_scnet_mnn_fp32  NPU
done

echo
echo "Full log: adb logcat -d -s AppleSing_Bench AppleSing_ONNX AppleSing_MNN"
