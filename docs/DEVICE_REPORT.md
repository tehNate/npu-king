# Device report and physical-device testing

NPU King 0.8.0 includes the one-tap **device report**. It records what the phone
actually did: SoC, NPU probe, benchmark, TFLite/NNAPI result, on-device OCR and
Qwen stats, worker state, and the last 20 task-history rows.

The report contains **no API token, device secret, or private key**. The payout
SS58 address is included because it is a public address and is useful when
correlating a worker with a payout.

## Export from the phone

1. Install the debug APK.
2. Run **256³ BENCHMARK**.
3. Run **NNAPI + CPU TEST**.
4. Tap **SAVE + SHARE DEVICE REPORT**.

The JSON is written to app storage at `files/device-report.json` and the share
sheet opens. The same file can be pulled over adb:

```bash
adb shell run-as com.batchdaddy cat files/device-report.json > device-report.json
```

## Automated harness

The harness installs the APK, configures a test worker, waits for the report,
pulls it, and validates the shape:

```bash
./gradlew assembleDebug
PAYOUT_ADDRESS=5... ./scripts/device-report.sh
```

Optional environment:

| Variable | Default | Meaning |
|---|---|---|
| `TRACKER_URL` | `https://batch.cocoio.cc` | Tracker to register against |
| `COMPANY_SLUG` | `batchdaddy-mainnet` | Pool to join |
| `APK` | `app/build/outputs/apk/debug/app-debug.apk` | APK to install |
| `OUT` | `device-report.json` | Host output file |
| `ADB` | `adb` | adb binary |

The harness cannot tap the UI for you. It prints the three on-phone steps and
waits up to six minutes for the report file.

## Report shape

```json
{
  "schema": 1,
  "app": { "package": "com.batchdaddy", "version": "0.8.0", "version_code": 11 },
  "device": { "manufacturer": "...", "model": "...", "soc_manufacturer": "...", "soc_model": "...", "android_api": 35 },
  "npu": { "chipset": "...", "vendor": "...", "driver": "...", "available": true, "npu_claimed": false },
  "benchmark": { "size": 256, "threads": 4, "best_ms": 0.0, "gflops": 0.0, "device_score": 0 },
  "inference": { "summary": "...", "nnapi": { "delegate": "nnapi", "npu_claimed": false }, "cpu": { "delegate": "cpu" }, "error": "" },
  "worker": { "mode": "connect", "company_slug": "batchdaddy-mainnet", "worker_id": "...", "running": true, "state": "ONLINE" },
  "history": [ { "task_id": "...", "job_type": "MATMUL_I32", "kind": "VERIFIED", "sha256": "85fcdc…" } ],
  "ai": {
    "ocr": { "engine": "mlkit-text-recognition-v2-latin", "blocks": 5, "lines": 6, "latency_ms": 180.0, "chars": 120 },
    "qwen": { "mode": "cleanup", "model": "Qwen3.5-0.8B-Q4_0.gguf", "backend": "CPU", "vision": false, "generated_tokens": 42, "tokens_per_sec": 12.5 }
  },
  "notes": ["Qwen runs on CPU (llama.cpp); npu_claimed is always false.", "NNAPI is a delegate path; npu_claimed is always false."]
}
```

`benchmark` is `null` until the standalone benchmark runs. `inference.nnapi`
is `null` when NNAPI is unavailable or the attempt failed; `inference.cpu` is
the CPU baseline. `delegate=nnapi` means the Android NNAPI path was used, not
that an NPU executed the model.

## What still requires a phone

The report is deliberately produced on-device. The 204 build host has no
`/dev/kvm`, so the emulator cannot boot reliably (see
[`EMULATOR_TEST.md`](EMULATOR_TEST.md)). The physical matrix — Galaxy A55
(Exynos 1480), Dimensity 6000/7000/8000/9000, and high-end Snapdragon — must be
run on real hardware. Record one report per device and keep the JSON with the
release notes.

## Validation checklist

- `schema == 1`
- `app.version` matches the installed APK
- `npu.npu_claimed == false` and `inference.npu_claimed == false`
- benchmark has `best_ms > 0`, `gflops > 0`, and a plausible thread count
- inference CPU baseline returns top1 #934 (cheeseburger)
- a MATMUL_I32 history row is `VERIFIED` with
  `85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3`
- `ai.ocr` appears after an OCR run; `ai.qwen` appears after a Qwen run (CPU backend; `npu_claimed` is not set true)
- no `api_token`, `device_secret`, or private-key field appears in the JSON
