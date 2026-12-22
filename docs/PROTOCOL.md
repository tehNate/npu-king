# NPU King — BatchDaddy worker protocol (0.5.1)

The canonical API reference is in the BatchDaddy repo:
[`docs/API.md`](https://github.com/tehNate/batch-daddy/blob/master/docs/API.md).

This page is the short version the app implements.

## 1. Register

`POST /api/worker/register`

```json
{
  "device_id": "android-...",
  "device_secret": "...",
  "device_name": "Google Pixel 8",
  "npu": {
    "chipset": "tensor",
    "vendor": "google",
    "driver": "NNAPI",
    "api_level": "NNAPI 5",
    "compute_units": 4,
    "max_memory_mb": 2048,
    "supported_ops": ["ADD", "MUL", "CONV_2D"]
  },
  "battery_pct": 82,
  "charging": true,
  "android_version": "15",
  "payout_address": "5..."
}
```

Store `worker_id` and `api_token` locally. `payout_address` is optional at
registration but required before rewards accrue.

## 2. Join a company (optional)

`POST /api/companies/{slug}/join`

```json
{
  "worker_id": "a1b2c3d4",
  "token": "...",
  "payout_address": "5..."
}
```

The tracker verifies the worker token and the SS58 address. Membership is
idempotent. Blank slug = platform dev pool. Fresh 0.5.0 installs default the
slug to `batchdaddy-mainnet`; a previously saved value (including blank) wins.

## 3. Heartbeat

`POST /api/worker/heartbeat` every 30 seconds, from an independent coroutine:

```json
{
  "worker_id": "a1b2c3d4",
  "token": "...",
  "battery_pct": 82,
  "charging": true,
  "cpu_load": 0.1,
  "npu_load": 0.0,
  "memory_used_mb": 512,
  "status": "IDLE"
}
```

`status` is `IDLE`, `WORKING`, or `PAUSED` (low-battery policy). The heartbeat
keeps running during long compute, so the worker is not marked offline.

## 4. Pull a task

`POST /api/worker/next-task` every 5 seconds.

```json
{ "worker_id": "a1b2c3d4", "token": "...", "max_tasks": 1 }
```

Response:

```json
{
  "task": {
    "job_id": "abc123",
    "task_id": "abc123-0",
    "job_type": "MATMUL_I32",
    "payload_b64": "...",
    "input_b64": "",
    "timeout_s": 300,
    "priority": 50
  }
}
```

`job_type` selects the path. If an older tracker omits it, the app inspects the
payload JSON; anything unknown falls back to legacy XOR.

### 4.1 `MATMUL_I32`

Payload is base64 of UTF-8 JSON:

```json
{"m":8,"n":8,"k":8,"seed":1234}
```

Frozen algorithm (must match the Python tracker verifier):

1. `x = seed & 0xffffffff`; if `x == 0`, `x = 0x12345678`.
2. xorshift32: `x ^= (x << 13) & 0xffffffff; x ^= x >> 17; x ^= (x << 5) & 0xffffffff; x &= 0xffffffff`.
3. Generate A (`m*k`) then B (`k*n`), row-major, reinterpret as signed Int32.
4. `C = A*B` with Int32 wraparound.
5. Serialize C row-major as unsigned 32-bit little-endian; SHA-256 those bytes.

Result `data_b64` is base64 of **only** this JSON (no matrix):

```json
{"sha256":"<hex>","m":8,"n":8,"k":8,"compute_ms":2.41}
```

Published KAT: `m=n=k=8, seed=1234` →
`85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3`.

Dimensions are limited to 1..2048 and `m*n*k <= 300,000,000` per task.
The kernel checks cancellation every 16 output rows so `timeout_s` is enforced.

### 4.2 `INFERENCE`

Payload JSON: `{"model":"...","image":"...","expected_top1":934}`.
Only the bundled model/image aliases are accepted. See
[`INFERENCE.md`](INFERENCE.md) for the full result schema.

The result reports `delegate=nnapi|cpu`, `nnapi_available`, latency, top1,
top5, expected/match, `soc_manufacturer`, `soc_model`, `hardware`, Android
version/API, and `npu_claimed=false`. `delegate=nnapi` is not an NPU claim.

### 4.3 Anything else

Legacy 0.3.x XOR of `input_b64` with `payload_b64`, raw output bytes. Kept so
old CUSTOM_BINARY jobs keep completing.

## 5. Post a result

`POST /api/worker/result`

```json
{
  "worker_id": "a1b2c3d4",
  "token": "...",
  "job_id": "abc123",
  "task_id": "abc123-0",
  "data_b64": "...",
  "compute_time_ms": 42.5,
  "error": ""
}
```

For MATMUL_I32 the tracker verifies the `sha256` inside `data_b64` against the
payload dimensions/seed.

Response:

```json
{
  "received": true,
  "job_complete": false,
  "verified": true,
  "result_sha256": "...",
  "verification_error": ""
}
```

Older trackers may omit `verified`/`verification_error`; the app treats absent as
“not reported”. A MATMUL_I32 response with `verified=false` or a non-empty
`verification_error` is shown as `REJECTED` in the task history and notification;
the tracker marks the task FAILED.

### 4.4 `DOC_OCR_ANALYZE` (0.8.0+)

Document OCR + optional Qwen3.5-0.8B analysis. Register/heartbeat now carry
`capabilities` (`ocr_mlkit`, `pdf_render`, `qwen_text`, `qwen_vision`),
`app_version`, and `models`; the tracker only assigns document tasks to workers
with all required capabilities.

Task payload JSON (`stage: "map"`):

```json
{
  "version": 1, "kind": "DOC_OCR_ANALYZE", "stage": "map",
  "input": {"sha256": "…", "bytes": 12345, "mime": "application/pdf"},
  "page_start": 0, "page_end": 2, "page_count": 5,
  "replica_index": 0, "replicas": 1,
  "ocr": {"engine": "mlkit-text-recognition-v2-latin"},
  "analyze": {"mode": "summary|fields|classify|none", "prompt": "…",
               "fields_schema": {"type": "object", "required": ["total"]}, "max_tokens": 200},
  "output": {"max_chars": 100000}
}
```

Fetch input after claiming:

```
GET /api/worker/task-input/{task_id}
Headers: X-Worker-Id: <worker_id>, X-Worker-Token: <api_token>
```

- map: PDF/image bytes (tracker may 302 to a short-lived R2 presigned URL);
  verify `sha256`.
- reduce (`stage: "reduce"`): JSON `{job_id, task_id, results:[{task_id, page_start,
  page_end, replica_index, result:{…}}]}` with successful map results.
  Reduce task payload has no page range; it depends on all map tasks.

Result JSON (`stage: "map"`):

```json
{
  "version": 1, "job_type": "DOC_OCR_ANALYZE", "stage": "map",
  "input_sha256": "…", "page_start": 0, "page_end": 2, "page_count": 5,
  "pages": [{"page": 0, "text": "…", "chars": 12, "ocr_ms": 850.0}],
  "full_text_sha256": "sha256 of pages texts joined with \n\f\n",
  "analysis": {"text": "…"} | {"text": "…", "json": {…}} | null,
  "engine": {"ocr": "mlkit-text-recognition-v2-latin", "pdf": "android-pdf-renderer"},
  "model": {"name": "Qwen3.5-0.8B-Q4_0.gguf", "sha256": "…", "backend": "CPU"},
  "metrics": {"ocr_ms": 0.0, "llm_ms": 0.0, "total_ms": 0.0, "prompt_tokens": 0, "generated_tokens": 0, "tokens_per_sec": 0.0},
  "npu_claimed": false
}
```

Reduce result: `"stage":"reduce"` + `"analysis"` object (no pages). The tracker
always structurally verifies document results; invalid results mark the task
FAILED and accrue no reward.

## Retry and durability rules

- Results are written to a durable outbox **before** the first POST and removed
  only after an acknowledgement. Airplane mode, process death, and token
  rotation do not lose a computed result.
- `403`: keep the result, clear the worker token, re-register, retry.
- `400` / `404` / `409`: the task is no longer ours; drop the record and show
  `REFUSED` in history.
- Network error: keep the record and retry on the next poll cycle.
- A task that exceeds `timeout_s` posts an error result so the tracker can
  requeue/mark it FAILED.
