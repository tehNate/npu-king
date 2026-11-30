# NPU King architecture (0.5.0)

NPU King is a single Android app with two modes.

## Standalone

```
MainActivity
  ├── NpuDetector                  SoC / driver / NNAPI surface probe
  ├── Benchmark                    256³ f32 matmul, warmup + 3 runs
  └── InferenceRunner
        ├── CPU baseline           TFLite, fixed threads
        └── NNAPI attempt          NnApiDelegate, CPU fallback on error
```

No network calls, no registration. The UI displays the probe, the benchmark
score, and a side-by-side NNAPI/CPU top1 + latency report for the bundled
MobileNet model.

## Connect

```
MainActivity
  └── WorkerService (foreground, specialUse, partial wake lock)
        ├── registration loop
        │     ├── BatchApi.register()
        │     ├── BatchApi.joinCompany()      default batchdaddy-mainnet for new installs
        │     └── startHeartbeat()
        ├── heartbeat coroutine               30 s, independent of compute
        ├── poll loop                         5 s
        │     ├── outbox flush                10 s / after every task
        │     ├── worker stats                15 s
        │     ├── battery policy              pause claims, status PAUSED
        │     ├── BatchApi.nextTask()
        │     └── TaskRunner.execute()        under withTimeout(timeout_s)
        └── ResultOutbox + TaskHistory
```

### Compute paths

| `job_type` | Module | Output |
|---|---|---|
| `MATMUL_I32` | `compute/MatMulI32.kt` | base64 JSON `{sha256,m,n,k,compute_ms}` |
| `INFERENCE` | `inference/InferenceRunner.kt` | base64 JSON with delegate/top1/latency/device |
| anything else | `compute/LegacyXor.kt` | raw XOR bytes |

`TaskRunner.classify()` prefers the tracker's `job_type`; when an older tracker
omits it, payload keys (`m/n/k` vs `model/image/expected_top1`) decide, and
unknown payloads use XOR.

### Kernel

`MatMulI32` is pure Kotlin/JVM code, no Android APIs, so `./gradlew test`
exercises the exact bytes that are hashed. The algorithm is frozen in
`docs/PROTOCOL.md`; the 8×8×8/seed 1234 known-answer test lives in
`app/src/test/java/com/batchdaddy/compute/MatMulI32Test.kt`.

The f32 benchmark is separate and never contributes to a verified result. It
splits output rows across `min(4, cores)` threads and reports best/median
latency, GFLOPS, and `round(GFLOPS * 100)` as a device score.

### Timeouts and cancellation

`WorkerService.executeTask()` wraps the synchronous runner in
`withTimeoutOrNull(timeout_s)` on `Dispatchers.Default`. The int kernel checks a
cancellation callback every 16 output rows. On expiry the worker posts an error
result (task FAILED / server requeue) rather than silently abandoning it. TFLite
native `run()` cannot be interrupted mid-call; the coroutine returns at the
deadline and the result is discarded, which is why inference payloads should use
a realistic timeout.

### Heartbeat

The heartbeat is a separate coroutine started after registration and cancelled
when re-registering. It reads an atomic status (`IDLE`, `WORKING`, `PAUSED`), so a
long task cannot make the phone look offline. A 403/404 sets an atomic flag and
the poll loop clears the token and re-registers.

### Result outbox

`ResultOutbox` stores each pending result as JSON in the legacy `batchdaddy`
SharedPreferences file before the first network attempt. It retries on every
poll cycle and after every task. Records are removed only after an ack.
`400/404/409` drops a record the tracker no longer owns; `403` keeps it for the
next registration. The outbox is capped at 200 records.

The ack (`received`, `job_complete`, `verified`, `result_sha256`,
`verification_error`) is used to update the history row and notification. A
MATMUL mismatch becomes `REJECTED`.

### History

`TaskHistory` keeps the last 20 completions in SharedPreferences:
`{task_id, job_type, kind, sha256, latency_ms, detail, created_at}`. Kinds are
`VERIFIED`, `NNAPI`, `CPU`, `LEGACY`, `REJECTED`, `REFUSED`, `ERROR`. A result
posted later from the outbox updates its existing row via
`markVerification()`.

### Battery policy

Default **off** for testing. When enabled, the poll loop checks
`!isCharging() && battery <= threshold` (5–50%, default 20) before claiming.
While paused it keeps heartbeating with status `PAUSED` and shows the reason in
the UI.

## Identity

- `device_id`: random per install, not `ANDROID_ID`.
- `device_secret`: random per install, stored only as a SHA-256 hash by the
  tracker.
- `worker_id` + `api_token`: issued by the tracker on register.
- Reinstall creates a new worker. A `409` means the device identity changed;
  the app clears the local identity and registers again.

## Settings

`Prefs` uses the legacy `batchdaddy` SharedPreferences file so an existing
0.2.x install keeps its worker identity and payout address after upgrading to
NPU King. New keys:

- `mode`: `standalone` or `connect`.
- `company_slug`: saved slug wins; a fresh install defaults to
  `batchdaddy-mainnet`.
- `battery_policy` / `battery_threshold`.
- `pending_results` mirror for the UI.

## Failure handling

| Tracker response | App behavior |
|---|---|
| `403` / `404` | Keep queued results, clear worker token, re-register |
| `409` | Clear device id/secret and re-register as a new install |
| `400` on result | Task no longer assigned; drop that record, history `REFUSED` |
| Network error | Keep the outbox, show ERROR/queued, retry next cycle |
| NNAPI failure | Fresh TFLite CPU interpreter, `delegate=cpu` + reason |

## Honesty boundary

- `npu_claimed` is always false in inference results.
- `delegate=nnapi` means the Android delegate was attached and completed; it
  does not prove an NPU executed the graph.
- The NPU card is a surface probe, not a performance claim.
- The XOR path is explicitly labelled legacy and is never presented as NPU work.
