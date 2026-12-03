#!/usr/bin/env bash
# Install NPU King, start a test worker, and pull the one-tap device report.
#
# Usage:
#   PAYOUT_ADDRESS=5... ./scripts/device-report.sh
#
# Then on the phone run the benchmark and the NNAPI+CPU test, and tap
# "SAVE + SHARE DEVICE REPORT". This script waits for files/device-report.json
# and validates its shape.
set -euo pipefail

ADB="${ADB:-adb}"
APK="${APK:-app/build/outputs/apk/debug/app-debug.apk}"
PKG="com.batchdaddy"
OUT="${OUT:-device-report.json}"
TRACKER_URL="${TRACKER_URL:-https://batch.cocoio.cc}"
COMPANY_SLUG="${COMPANY_SLUG:-batchdaddy-mainnet}"
PAYOUT_ADDRESS="${PAYOUT_ADDRESS:-}"

if [[ -z "$PAYOUT_ADDRESS" ]]; then
  echo "Set PAYOUT_ADDRESS to a valid SS58 address (starts with 5)." >&2
  exit 2
fi
if [[ ! -f "$APK" ]]; then
  echo "APK not found: $APK (build with ./gradlew assembleDebug)" >&2
  exit 2
fi
if ! "$ADB" get-state >/dev/null 2>&1; then
  echo "No adb device. Connect a phone with USB debugging enabled." >&2
  exit 2
fi

echo "Installing $APK"
"$ADB" install -r "$APK" >/dev/null

echo "Starting test worker against $TRACKER_URL ($COMPANY_SLUG)"
"$ADB" shell am force-stop "$PKG"
"$ADB" shell am start -n "$PKG/.ui.MainActivity" \
  --es server_url "$TRACKER_URL" \
  --es company_slug "$COMPANY_SLUG" \
  --es payout_address "$PAYOUT_ADDRESS" \
  --ez autostart true >/dev/null

echo
echo "On the phone:"
echo "  1. Run 256³ BENCHMARK"
echo "  2. Run NNAPI + CPU TEST"
echo "  3. Tap SAVE + SHARE DEVICE REPORT"
echo
echo "Waiting for files/device-report.json (up to 6 minutes)..."
for _ in $(seq 1 180); do
  if "$ADB" shell run-as "$PKG" test -f files/device-report.json 2>/dev/null; then
    "$ADB" shell run-as "$PKG" cat files/device-report.json > "$OUT"
    break
  fi
  sleep 2
done

if [[ ! -s "$OUT" ]]; then
  echo "No report received. Tap the export button and re-run, or pull it manually:" >&2
  echo "  adb shell run-as $PKG cat files/device-report.json > $OUT" >&2
  exit 1
fi

"$ADB" logcat -d -s NpuKingWorker NpuKingTask NpuDetector NpuKingInference > device-report.logcat || true

python3 - "$OUT" <<'PY'
import json, sys
path = sys.argv[1]
with open(path, encoding="utf-8") as fh:
    data = json.load(fh)
assert data.get("schema") == 1, "unexpected report schema"
app = data.get("app", {})
device = data.get("device", {})
npu = data.get("npu", {})
bench = data.get("benchmark")
inference = data.get("inference", {})
history = data.get("history", [])
assert npu.get("npu_claimed") is False, "report must not claim NPU execution"
assert "api_token" not in json.dumps(data), "report leaked an API token"
print(f"report: {path}")
print(f"app: {app.get('version')} ({app.get('version_code')})")
print(f"device: {device.get('manufacturer')} {device.get('model')} / {device.get('soc_manufacturer')} {device.get('soc_model')}")
print(f"npu: {npu.get('chipset')} {npu.get('vendor')} available={npu.get('available')}")
print(f"benchmark: {'yes' if bench else 'not run'}")
print(f"inference: {'nnapi=' + str(inference.get('nnapi', {}).get('delegate')) if inference.get('nnapi') else 'not run'}")
print(f"history: {len(history)} tasks")
PY

echo "Saved $OUT and device-report.logcat"
