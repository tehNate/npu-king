# Device matrix and test procedure

NPU King 0.5.1 runs the same verified int32 kernel and the same bundled TFLite
model on every Android 8.0+ phone (API 26+; NNAPI needs API 27+). The NNAPI path is delegated to the OEM's
Android driver; there is no per-vendor QNN/NeuroPilot SDK in this APK. Treat the
rows below as **expected starting points**, not guarantees. The phone's own
report is authoritative.

## Matrix

| Device / SoC family | Example identifiers | Likely acceleration surface | What 0.5.1 does | What to expect in the report |
|---|---|---|---|---|
| Samsung Galaxy A55 (Exynos 1480) | `s5e8845`, board `exynos1480`, model `SM-A556B` | Exynos NPU; private driver, not a public NNAPI accelerator on every firmware | TFLite + NNAPI attempt; fresh CPU interpreter if the delegate throws or reports errors | `soc_manufacturer=Samsung`, `soc_model=s5e8845`, `hardware=s5e8845`. `delegate=nnapi` only if the delegate attached and did not report errors; otherwise `delegate=cpu` with a fallback reason. This still does not prove the Exynos NPU executed the model. |
| MediaTek Dimensity 6000 series | `mt6835`, `mt6835v`, … | MediaTek APU via NeuroPilot; stock NNAPI exposure is firmware-dependent | TFLite + NNAPI attempt; CPU fallback | Often `delegate=cpu` or partial NNAPI. Never label this an NPU run unless the NNAPI delegate was actually attached and did not error. |
| MediaTek Dimensity 7000 series | `mt6877`, `mt6878`, … | MediaTek APU via NeuroPilot; stock NNAPI exposure is firmware-dependent | TFLite + NNAPI attempt; CPU fallback | Same as above. Record top1 and latency for the fleet baseline. |
| MediaTek Dimensity 8000 series | `mt6895`, `mt6896`, … | MediaTek APU | TFLite + NNAPI attempt; CPU fallback | NNAPI may partition; unsupported ops run on TFLite CPU. Compare NNAPI and CPU top1 on the test card. |
| MediaTek Dimensity 9000 series | `mt6983`, `mt6985`, `mt6989`, … | MediaTek APU | TFLite + NNAPI attempt; CPU fallback | Flagship drivers may accept more of MobileNet, but this APK does not bundle NeuroPilot. Do not claim NPU use from a model name or SoC name. |
| High-end Snapdragon 8-series | `sm8450` (8 Gen 1), `sm8550` (8 Gen 2), `sm8650` (8 Gen 3), `qcom` | Hexagon NPU via QNN; some OEMs install an NNAPI/QNN driver | TFLite + NNAPI attempt; CPU fallback | `soc_manufacturer=Qualcomm` on API 31+; `delegate=nnapi` if the OEM NNAPI driver accepts it. QNN SDK is not bundled. |
| Google Tensor | `tensor`, `gs101`, `gs201`, `zuma` | EdgeTPU / NNAPI | TFLite + NNAPI attempt; CPU fallback | NNAPI is usually present; still report the delegate honestly. |
| Android 8.0 (API 26) | any | NNAPI is not used | TFLite CPU only | `nnapi_available=false`, `delegate=cpu`. |

### SoC reporting fallback

- API 31+: `soc_manufacturer` and `soc_model` come from
  `Build.SOC_MANUFACTURER` / `Build.SOC_MODEL`.
- API < 31: they fall back to a vendor inferred from `Build.HARDWARE`/`Build.BOARD`
  and to `Build.HARDWARE` (`Build.BOARD` if hardware is blank). The JSON field
  `soc_source` says `Build.HARDWARE/BOARD fallback`.

## Per-device test checklist

1. Install `app-debug.apk` (`adb install -r app/build/outputs/apk/debug/app-debug.apk`).
2. Open the app → **Standalone** → **RUN DEVICE PROBE**. Record chipset, vendor,
   driver, NNAPI API string, and the advertised surface.
3. Tap **RUN 256³ BENCHMARK**. Record best ms, median ms, GFLOPS, score, and
   thread count. Run it while charging and not thermal-throttled; rerun once to
   check stability.
4. Tap **RUN NNAPI + CPU TEST**. Record:
   - NNAPI attempt: `delegate`, `nnapi_available`, latency, top1.
   - CPU baseline: latency, top1.
   - top1 agreement (expected: both #934 cheeseburger).
   - fallback reason, if any.
5. Connect mode: confirm the default company is `batchdaddy-mainnet`, enter the
   payout SS58 address used for this test unit (the Start button validates it),
   and start the worker.
6. Submit a MATMUL_I32 test job `{"m":8,"n":8,"k":8,"seed":1234}` and confirm the
   history row is `VERIFIED` with
   `85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3`.
7. Submit an INFERENCE test job and confirm `delegate`, `top1`, and latency in
   the tracker result.

## Performance notes

- The f32 benchmark uses `min(4, cores)` threads and reports the best of three
  runs after one warmup. Score is `round(GFLOPS * 100)`; quote it with the size
  and thread count or it is meaningless.
- Thermal throttling is real on all three vendors. A plugged-in, cool phone can
  be several times faster than one that has been mining for ten minutes.
- NNAPI latency can be **slower** than CPU for a small model because delegation
  has fixed setup costs. That is a normal result; report it, don't hide it.
- A positive NPU probe means a driver surface exists. It is not evidence that
  MobileNet ran on the NPU.
