# TFLite and NNAPI inference

## Assets

| File | Source | SHA-256 |
|---|---|---|
| `app/src/main/assets/mobilenet_v1_0.25_224_quant.tflite` | `https://storage.googleapis.com/download.tensorflow.org/models/mobilenet_v1_2018_02_22/mobilenet_v1_0.25_224_quant.tgz` | `7ea6d93a52eef5ca4c564fa0eabf5ef54bb3ed036f9f8b2ade576a6d8cc2ea04` |
| `app/src/main/assets/test_image.jpg` | `https://storage.googleapis.com/mediapipe-assets/burger.jpg` | `97c15bbbf3cf3615063b1031c85d669de55839f59262bbe145d15ca75b36ecbf` |
| `app/src/main/assets/imagenet_labels.txt` | `https://storage.googleapis.com/download.tensorflow.org/data/ImageNetLabels.txt` | `536feacc519de3d418de26b2effb4d75694a8c4c0063e36499a46fa8061e2da9` |

The model is MobileNetV1 0.25 width, 224×224 input, uint8 quantized, 1001
output classes (class 0 is background; the labels file includes it). The test
image is a 480×325 JPEG of a burger, used by the MediaPipe test suite.

Reference host result (`ai-edge-litert`, CPU, center crop, uint8 RGB):

```
top1 = 934 "cheeseburger", score 253/255
```

The Android preprocessing is: decode, scale the shorter side to 224 with
bilinear filtering, center crop to 224×224, read pixels as RGB, write uint8. This
matches the reference preprocessing closely enough that the top1 is stable; the
on-device test card reports both NNAPI and CPU top1 and whether they agree.

## NNAPI policy

`InferenceRunner` attempts NNAPI first when all of these are true:

- Android API 27+ (`NnApiDelegate` exists);
- the model asset is bundled and the input shape is `[1,224,224,3]`;
- `preferNnapi` is true (the job path and the test card both prefer it).

On API 29+ it creates the delegate with:

```kotlin
NnApiDelegate.Options()
    .setUseNnapiCpu(false)                       // don't pick nnapi-reference CPU
    .setExecutionPreference(SUSTAINED_SPEED)
    .setAllowFp16(true)
```

It then:

1. creates the interpreter and allocates tensors;
2. runs warmup (test card) and timed runs;
3. checks `delegate.hasErrors()` / `getNnapiErrno()`;
4. on any exception, error, or unexpected input shape, closes everything and
   runs a **fresh CPU interpreter**;
5. reports `delegate=cpu`, `nnapi_attempted=true`, `nnapi_used=false`, and a
   `fallback_reason`.

### What `delegate=nnapi` does and does not mean

It means the TFLite interpreter was created with an NNAPI delegate and the run
completed without the delegate reporting an error. NNAPI is free to partition
the graph: some nodes may be delegated to an accelerator, while unsupported
nodes remain on TFLite's CPU kernels. A vendor NNAPI driver can also implement
operations on the CPU internally.

Therefore:

- `npu_claimed` is always `false`.
- The app never emits “NPU verified”, “NPU accelerated”, or similar copy.
- The SoC probe reports an exposed surface, not an executed model.
- The history row says `NNAPI` or `CPU`; `NNAPI` is not a synonym for NPU.

If you need a true per-node NPU proof, that requires vendor tooling (QNN,
NeuroPilot, Exynos SDK, NNAPI benchmark with device inspection), which this APK
does not ship.

## INFERENCE job

Task:

```json
{
  "job_type": "INFERENCE",
  "payload_b64": "<base64 of {\"model\":\"mobilenet_v1_0.25_224_quant\",\"image\":\"test_image\",\"expected_top1\":934}>"
}
```

Accepted model aliases: blank, `default`, `mobilenet`, `mobilenet_v1`,
`mobilenet_v1_0.25_224_quant`, with or without `.tflite`. Accepted image aliases:
blank, `default`, `test`, `test_image`, `test_image.jpg`, `burger`,
`burger.jpg`. Anything else returns an error result; arbitrary asset paths are
not loaded.

`expected_top1` may be an integer or an English label (`"cheeseburger"`).

Worker result (`data_b64` = base64 of this JSON):

```json
{
  "type": "INFERENCE",
  "model": "mobilenet_v1_0.25_224_quant.tflite",
  "image": "test_image.jpg",
  "delegate": "nnapi",
  "nnapi_available": true,
  "nnapi_attempted": true,
  "nnapi_used": true,
  "nnapi_errno": 0,
  "nnapi_cpu_fallback_disabled": true,
  "fallback_reason": "",
  "npu_claimed": false,
  "latency_ms": 14.2,
  "init_ms": 38.0,
  "threads": 4,
  "top1": 934,
  "top1_label": "cheeseburger",
  "top1_score": 253,
  "top5": [{"index":934,"label":"cheeseburger","score":253}],
  "expected_top1": 934,
  "expected_label": "cheeseburger",
  "match": true,
  "device_manufacturer": "samsung",
  "device_model": "SM-A556B",
  "soc_manufacturer": "Samsung",
  "soc_model": "s5e8845",
  "hardware": "s5e8845",
  "board": "exynos1480",
  "android_version": "14",
  "android_api": 34,
  "soc_source": "Build.SOC_MANUFACTURER/SOC_MODEL",
  "compute_ms": 12.7
}
```

`latency_ms` is the best timed inference call; model load/delegate setup is
reported separately as `init_ms`. The standalone test card runs a CPU baseline
and an NNAPI attempt with one warmup and two timed runs each, then shows both
latencies and top1 agreement.
