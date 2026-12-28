# NPU King

**Android verified-compute and TFLite/NNAPI worker for phone fleets.**

NPU King runs a real, deterministic compute kernel and a real TFLite model on
Android phones, reports what actually ran, and connects to a
[BatchDaddy](https://github.com/tehNate/batch-daddy) tracker as a compute worker.

> **Status:** `0.11.0` (versionCode 15). The package ID is still
> `com.batchdaddy` for upgrade continuity with the 0.2.x worker. The label and
> product are NPU King. Release APKs are signed with the production NPU King
> release key; debug builds remain for local development only.
>
> **0.11.0 adds — profiles & job-type ratings:** worker register/heartbeat now sends your linked CoCo `account_token` so devices, tasks and ratings roll up to your BatchDaddy profile; BatchBay projects show job-type + automation mode (OCR, Research, Data Compilation, Crawling, …); **My profile ↗** opens `batch.cocoio.cc/profile`. APK SHA-256 `58ade1387c103e7b13be6c75118daf4e9d5ad091662205a5f2f286765e34dac8`.
>
> **0.10.0 added — BatchBay + ModelDock:** Projects, Cart & ModelDock panel: browse joinable public/pool projects with rewards and progress, **redeem private-project invite codes** (auto-adds to the cart), cart/queue list with remove, join company pools, and download public/pool **ModelDock** models to `Android/data/com.batchdaddy/files/modeldock/<model>/` with SHA-256 verification. Uses worker credentials (`X-Worker-Id`/`X-Worker-Token`) and `BatchApi.downloadFile`. APK SHA-256 `52f2b5698be7ecf12699c1db140010e2fba2a4358e051cf6b0e4c211e19a2ce3`.
>
> **0.9.0 added — BatchDaddy Chat:** a Chat panel (below OCR & Qwen) with **Local Qwen** (on-device, free, streamed tokens, Stop, saved history) and **BATCH → tracker** mode (each turn is paid from your prepaid BATCH credit, no rate limits; link your CoCo account with the device-link browser flow or pay from the shared web balance). Assistant replies with `batchplan` blocks render as Plan Cards: fill items, **Validate & estimate**, **Deploy** to the tracker, and see project status/outputs. New native JNI multi-turn streaming/cancel chat API (`nativeChat`), `BatchApi.rawRequest`, `Prefs.accountToken/chatMode/chatHistoryJson`. APK SHA-256 `116a77ca0e20336524dcb2e1a5da8ece24d88299353fe7f300579849b4c41515`.
>
> **0.8.1 added:** self-healing model verification — explicit Installed state, **Verify** button and automatic repair/download from the GitHub backup mirror when a SHA-256/size/header mismatch is found.
>
> **0.8.0 added:** BatchDaddy document jobs (`DOC_OCR_ANALYZE`) — PDF/image
> input download, Android `PdfRenderer` page rendering + ML Kit OCR, optional
> Qwen3.5-0.8B map/reduce analysis (summary/fields/classify), worker
> capability advertisement, and task-input fetch. See
> [`docs/PROTOCOL.md`](docs/PROTOCOL.md).
>
> **0.7.1 added:** automatic fallback to the pinned GitHub backup release of the
> Qwen models and vision projector in
> [`tehNate/npu-king-models`](https://github.com/tehNate/npu-king-models)
> (`models-v1`), in case Hugging Face is unavailable.
>
> **0.7.0 added:** on-device ML Kit OCR (bundled Latin, offline) and
> Qwen3.5-0.8B text/vision inference via llama.cpp v1.2.0 on CPU (optional
> mmproj vision projector). See [`docs/OCR_QWEN.md`](docs/OCR_QWEN.md).
>
> Default tracker: `https://batch.coco.cc` (network-level fallback to
> `https://batch.cocoio.cc` if the primary host is unreachable during DNS/TLS
> cutover). Default company pool: `batchdaddy-mainnet` (mainnet BATCH #1011).

## What is implemented

| Capability | 0.5.1 behaviour |
|---|---|
| Verified compute | `MATMUL_I32`: deterministic xorshift32 operands, int32 matmul with wraparound, little-endian C serialization, SHA-256. Uploads only `{sha256,m,n,k,compute_ms}`. |
| Benchmark | Standalone 256×256×256 f32 matmul, warmup + 3 timed runs, best/median ms, GFLOPS, device score (`round(GFLOPS × 100)`), thread count. |
| Legacy jobs | Unknown/CUSTOM_BINARY jobs still run the 0.3.x XOR path, byte-for-byte. |
| TFLite | Bundled MobileNetV1 0.25 224 quantized model + fixed burger test image + ImageNet labels. |
| NNAPI | Tries `NnApiDelegate` on API 27+, disables the NNAPI reference CPU device on API 29+, falls back to a fresh CPU interpreter on any failure. |
| Honest reporting | Reports `delegate=nnapi|cpu`, `nnapi_available`, `soc_manufacturer`, `soc_model`, `hardware`, Android version/API, latency, top1/top5. Never claims NPU execution. |
| Robustness | Independent 30 s heartbeat coroutine, task `timeout_s`, durable result outbox with retry, battery/charging pause policy, last-20 task history. |
| Device report | One-tap JSON export of SoC, NPU probe, benchmark, TFLite/NNAPI result, worker state, and task history; share sheet or `adb` pull. No tokens or secrets. |
| Default pool | New installs default to `batchdaddy-mainnet`; a saved slug always wins (blank = platform dev pool). |

## Verified `MATMUL_I32` protocol

Task payload (`payload_b64`, base64 of UTF-8 JSON):

```json
{"m":8,"n":8,"k":8,"seed":1234}
```

Algorithm, frozen for the Python tracker verifier:

1. `x = seed & 0xffffffff`; if `x == 0`, `x = 0x12345678`.
2. xorshift32: `x ^= (x << 13); x ^= (x >> 17); x ^= (x << 5)` with 32-bit
   wraparound.
3. Generate A row-major `m*k` then B row-major `k*n` from one stream; reinterpret
   each unsigned 32-bit value as signed Int32.
4. `C[i][j] = sum_p A[i][p] * B[p][j]` with Int32 wraparound.
5. Serialize C row-major as unsigned 32-bit little-endian. SHA-256 those
   `m*n*4` bytes.

Worker result (`data_b64` is base64 of this JSON, no C matrix is uploaded):

```json
{"sha256":"<hex>","m":8,"n":8,"k":8,"compute_ms":2.41}
```

Known-answer test, also in `app/src/test/java/com/batchdaddy/compute/MatMulI32Test.kt`:

```
m=n=k=8, seed=1234
SHA-256 = 85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3
```

The tracker's `verified`/`verification_error` in the result acknowledgement is
shown in the phone's task history and a notification. A rejected MATMUL result
is displayed as `REJECTED`; the tracker marks the task FAILED.

## TFLite / NNAPI

The TFLite test card and `INFERENCE` jobs use:

| Asset | SHA-256 |
|---|---|
| `mobilenet_v1_0.25_224_quant.tflite` | `7ea6d93a52eef5ca4c564fa0eabf5ef54bb3ed036f9f8b2ade576a6d8cc2ea04` |
| `test_image.jpg` (burger) | `97c15bbbf3cf3615063b1031c85d669de55839f59262bbe145d15ca75b36ecbf` |
| `imagenet_labels.txt` | `536feacc519de3d418de26b2effb4d75694a8c4c0063e36499a46fa8061e2da9` |

Reference result on the bundled image (center-crop 224, uint8 RGB): **top1 #934
cheeseburger**, score 253/255 (`ai-edge-litert`, x86 CPU). The phone runs both a
CPU baseline and an NNAPI attempt in the test card and reports whether top1
agrees.

`delegate=nnapi` means TFLite delegated through Android NNAPI. It does **not**
mean an NPU executed the model:

- NNAPI may partition the graph; unsupported ops stay on TFLite CPU.
- On API 27–28 the NNAPI reference CPU device can be selected.
- On API 29+ the worker sets `setUseNnapiCpu(false)` and reruns on CPU if the
  delegate reports errors, but a vendor NNAPI driver may still implement ops on
  CPU internally.
- `npu_claimed` is always `false`. The NPU detection card reports an exposed
  surface, not a benchmark of the NPU.

If NNAPI is unavailable or throws, the worker reports `delegate=cpu`,
`nnapi_attempted=true`, `nnapi_used=false`, and a `fallback_reason`. It never
reports a fabricated NPU result.

## Device matrix

This build targets phones running Android 8.1+ (API 27+ for NNAPI; API 31+ for
`SOC_MANUFACTURER`/`SOC_MODEL`). The NNAPI path is best-effort per OEM driver.
Verify each unit with the on-device test card before trusting its score.

| Device / SoC | NPU surface | 0.5.1 path | Expected reporting |
|---|---|---|---|
| Samsung Galaxy A55 (Exynos 1480, `s5e8845`) | Exynos NPU, vendor-private | TFLite + NNAPI attempt; CPU fallback | `soc_model=s5e8845`; delegate is `nnapi` only if the delegate attached and did not report errors, otherwise `cpu`. Do not assume the Exynos NPU ran. |
| MediaTek Dimensity 6000 / 7000 (`mt6835`, `mt6877`, …) | MediaTek APU/NeuroPilot; vendor SDK, not the same as stock NNAPI | TFLite + NNAPI attempt; CPU fallback | Often `delegate=cpu` or partial NNAPI; report `soc_model` from `Build.SOC_MODEL` on API 31+. |
| MediaTek Dimensity 8000 / 9000 (`mt6895`, `mt6983`, `mt6989`, …) | MediaTek APU; vendor SDK | TFLite + NNAPI attempt; CPU fallback | NNAPI acceptance varies by OEM/driver; use the on-device card, never infer NPU use from the model name. |
| High-end Snapdragon 8-series (`sm8450`, `sm8550`, `sm8650`, …) | Hexagon NPU via QNN; some OEMs expose NNAPI drivers | TFLite + NNAPI attempt; CPU fallback | NNAPI may delegate; QNN SDK is not bundled. `soc_manufacturer=Qualcomm` on API 31+, hardware fallback below. |
| Pixel / Tensor | EdgeTPU, NNAPI | TFLite + NNAPI attempt; CPU fallback | NNAPI availability is good; still report delegate truthfully. |
| Older API 26 | No NNAPI requirement | TFLite CPU only | `nnapi_available=false`, `delegate=cpu`. |

On API < 31 the inference report falls back to `Build.HARDWARE` and `Build.BOARD`
for `soc_manufacturer`/`soc_model` and labels the source
`Build.HARDWARE/BOARD fallback`. This is best-effort and visible in the JSON.

## Worker behaviour

```
MainActivity (Compose)
  ├── Standalone: NPU probe, 256³ benchmark, NNAPI + CPU TFLite test
  └── Connect: WorkerService
        ├── POST /api/worker/register
        ├── POST /api/companies/{slug}/join       (optional; default batchdaddy-mainnet)
        ├── heartbeat coroutine                   every 30 s, independent of compute
        ├── POST /api/worker/next-task            every 5 s
        ├── MATMUL_I32 | INFERENCE | legacy XOR   with task timeout
        ├── durable result outbox                 retries after network loss
        └── POST /api/worker/result               shows verified/rejected
```

- **Heartbeat:** runs in its own coroutine, so a long matmul or TFLite run does
  not make the phone look offline. Battery pause is reported as `PAUSED`.
- **Timeout:** `timeout_s` (clamped 1–3600 s) wraps the compute. The int kernel
  checks cancellation every 16 output rows; on expiry the worker posts an error
  result so the tracker can mark/requeue the task.
- **Outbox:** results are appended to SharedPreferences before the first POST
  and removed only after acknowledgement. Network loss, airplane mode, and
  process death do not lose a result. `400/404/409` drops a task the tracker no
  longer owns; `403` keeps it for the next registration.
- **Battery policy:** default OFF for testing. When enabled, claims pause below
  the chosen threshold (5–50%, default 20%) while unplugged; heartbeats continue
  with status `PAUSED`.
- **History:** last 20 tasks show job type, result hash, `VERIFIED`/`NNAPI`/
  `CPU`/`LEGACY`/`REJECTED`/`REFUSED`/`ERROR`, and latency.

## OCR + Qwen3.5-0.8B (0.7.0+)

- **OCR:** Google ML Kit Text Recognition v2 (`16.0.1`, bundled Latin model),
  fully offline. Pick or capture an image; text and latency are shown and
  included in the device report.
- **Qwen:** `ggml-org/Qwen3.5-0.8B-GGUF` official GGUF:
  - text: `Qwen3.5-0.8B-Q4_0.gguf` — 563,036,064 bytes,
    SHA-256 `57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf`
  - vision projector (optional): `mmproj-Qwen3.5-0.8B-Q8_0.gguf` — 115,923,616
    bytes, SHA-256 `6c956be1be0cedf25f0c0452c0ec3d084608a5207ffca064f28ced88ace4d84d`
  - not bundled in the APK; download in-app (SHA-256 verified) or `adb push`
    to `/sdcard/Android/data/com.batchdaddy/files/models/` and tap **Verify files**.
  - **backup mirror (0.7.1+):** in-app download tries Hugging Face first, then
    automatically falls back to the pinned GitHub release assets in
    [`tehNate/npu-king-models`](https://github.com/tehNate/npu-king-models)
    (`models-v1`, `MANIFEST.json`, Apache-2.0 license/notices in the repo).
- **Runtime:** llama.cpp v1.2.0 + libmtmd statically linked into
  `libcoco_qwen.so` (arm64-v8a, CPU only; no NPU claim). Context 4096,
  max 256 new tokens, temperature 0.3. With the text model, working set is
  roughly 0.7–1.2 GB; designed to fit 8 GB phones. The 2B model is intentionally
  not included for now.
- **UI:** **OCR cleanup** (ML Kit OCR → Qwen cleanup), **Qwen vision OCR on
  image** (requires mmproj), and **Ask Qwen** (custom text prompt). Stats show
  CPU backend, tokens, prompt/gen ms, and tokens/s; exported device report
  includes `ai.ocr` and `ai.qwen`.
- **Build native library:** `scripts/build-qwen-android.sh` (NDK 28.2 + shallow
  llama.cpp v1.2.0 clone) → `app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so`.
  The release APK requires this library; `./gradlew assembleRelease` packages it.
- **Future work:** custom training/fine-tuning is tracked in
  [`docs/TRAINING_TODO.md`](docs/TRAINING_TODO.md).

## Document OCR + Qwen jobs (0.8.0+)

NPU King 0.8.0 executes BatchDaddy `DOC_OCR_ANALYZE` tasks:

- Advertises capabilities in register/heartbeat: `ocr_mlkit`, `pdf_render`;
  `qwen_text` once `Qwen3.5-0.8B-Q4_0.gguf` is verified; `qwen_vision` when
  the projector is verified too.
- Map task: downloads private PDF/image input via `GET /api/worker/task-input/{task_id}`
  (worker headers), verifies SHA-256, renders PDF pages with `PdfRenderer`
  (~1600 px long edge), OCRs with ML Kit, then optionally runs Qwen analysis
  on up to 8,000 chars (`summary` / strict-JSON `fields` / `classify`).
- Reduce task: downloads chunk-result JSON from task-input and asks Qwen to
  merge section notes into the final document analysis.
- Task timeout 900 s; result JSON verified structurally by tracker; no raw
  document bytes are stored by the app.
- Long jobs need the Qwen text model downloaded/verified; OCR-only jobs work
  without any model. Qwen remains CPU-only (`npu_claimed=false`).

See the full tracker-side manual in the BatchDaddy repo:
`docs/DOCUMENT_JOBS.md` (`tehNate/batch-daddy`).

## Build and test

Requirements: JDK 17, Android SDK 35, Gradle 8.7 (wrapper included). The Android
SDK path is read from `local.properties` (`sdk.dir=/opt/android-sdk` on this
build host).

```bash
export ANDROID_HOME=/opt/android-sdk
./gradlew test
./gradlew assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`. For a physical-device test, see [`docs/DEVICE_REPORT.md`](docs/DEVICE_REPORT.md) and `scripts/device-report.sh`. The JVM tests
cover the published kernel vectors, wraparound, edge dimensions, serialization,
cancellation, and the benchmark reference. TFLite/NNAPI execution requires a
device (or emulator with NNAPI); the JVM tests intentionally do not fake it.

## NPU detection (best-effort)

The detector fingerprints the SoC and probes known NPU driver paths:

| Vendor | Detection |
|---|---|
| MediaTek / Dimensity | `/sys/class/npu`, Neuron adapter libs |
| Qualcomm / Snapdragon | Build properties, QNN libs, NNAPI |
| Samsung / Exynos | `sys/kernel/npu`, NNAPI |
| Google / Tensor | EdgeTPU client libs, NNAPI |
| HiSilicon / Kirin | `/sys/class/npu`, Da Vinci, NNAPI |
| Generic | NNAPI (Android 8.1+) |

Detection is best-effort. A positive result means the phone exposes an NPU
surface, not that a model has been executed on it. See
[`docs/DEVICE_MATRIX.md`](docs/DEVICE_MATRIX.md) and
[`docs/INFERENCE.md`](docs/INFERENCE.md).

## Security

- No treasury seeds, mnemonics, private keys, or chain keys on the phone.
- The worker token is per-install; registration is bound to a device secret.
- Payout addresses must be valid SS58 (prefix 42).
- The app does not sign payouts. The tracker prepares a batch; the pool owner
  signs it.
- Use HTTPS. The beta allows cleartext for local testing and shows a warning.

See [`SECURITY.md`](SECURITY.md).

## Repository layout

```
app/                     Android app (Kotlin, Jetpack Compose)
  src/main/assets/       TFLite model, ImageNet labels, fixed test image
  src/main/java/com/batchdaddy/
    compute/             MATMUL_I32 kernel, f32 benchmark, legacy XOR
    inference/           TFLite + NNAPI runner and device reporting
    llm/                 Qwen JNI wrapper/runtime (serialized) + model download/verification
    ocr/                 ML Kit OCR + image prep
    net/                 REST client for the BatchDaddy tracker
    npu/                 NPU detection
    ui/                  Compose UI
    worker/              Foreground service, task runner, outbox, history
native/                  JNI C++ engine/CMake for llama.cpp + mtmd (arm64-v8a)
  src/test/              JVM kernel/benchmark tests
docs/                    Protocol, architecture, device matrix, inference notes
```

## Related

- [BatchDaddy](https://github.com/tehNate/batch-daddy) — tracker, marketplace,
  company coins, payout accounting.
- [companycoin.org](https://companycoin.org) — CoCo chain and wallet.

## License

GPL-3.0. See [`LICENSE`](LICENSE).
