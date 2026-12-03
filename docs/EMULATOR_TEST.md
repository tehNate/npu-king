# Emulator test status — 0.5.0 (historical)

> 0.5.1 adds the device report (`docs/DEVICE_REPORT.md`); the no-KVM
> limitation below is unchanged.

**Host:** 204 VPS (`/root/npu-king` build host).
**Result:** Android emulator boot could not be completed reliably because the
host has **no `/dev/kvm`** and no VMX/SVM. The emulator falls back to TCG
software CPU emulation, which is too slow/unstable for this app.

## What was tried

| Image | Flags | Result |
|---|---|---|
| `system-images;android-35;google_apis;x86_64` | `-accel off -gpu swiftshader_indirect -memory 2048 -cores 2`, `ANDROID_I_WANT_MY_TCG=yes` | ADB device appeared; `system_server`/ActivityManager became unstable; `sys.boot_completed` never set; install/launch failed. |
| `system-images;android-30;default;x86_64` | same, 2048 MB / 2 cores | `package` and `activity` services appeared, then `system_server` providers were missing; `adb install` failed with “Cannot access system provider: settings”. |
| `system-images;android-30;default;x86_64` | 3072 MB / 4 cores | QEMU ran at ~100% CPU; ADB stayed offline; no boot. |
| `system-images;android-30;default;x86_64` | `-qemu -cpu qemu64`, 3072 MB / 4 cores | QEMU did not bring ADB online; no boot. |

The emulator package and images were removed/cleaned up after the attempts.

## What was verified instead

- `./gradlew test assembleDebug` passes; the APK is built (versionCode 6,
  versionName 0.5.0).
- The tracker protocol was verified end-to-end against
  `https://batch.cocoio.cc` with a KAT worker:
  - job `1c06e1f2430d`, `MATMUL_I32` 8×8×8 seed 1234
  - result hash `85fcdc39…3bb3`, `verified=1`
  - mainnet BATCH payout `9136a6294fa7` (1 BATCH, tx `0x61e14f42…b640ea`)
- The APK is published at
  `https://github.com/tehNate/npu-king/releases/tag/v0.5.0` and served by the
  tracker `/downloads`.

## Physical-device test (recommended)

On a phone with USB debugging (or sideload the APK):

```bash
adb install -r NPU-King-0.5.0-debug.apk
adb shell am start -n com.batchdaddy/.ui.MainActivity \
  --es server_url https://batch.cocoio.cc \
  --es company_slug batchdaddy-mainnet \
  --es payout_address <your-SS58-address> \
  --ez autostart true
adb logcat -s NpuKingWorker NpuKingTask NpuDetector
```

Expected:

1. Register + join `batchdaddy-mainnet`; worker appears on
   `https://batch.cocoio.cc`.
2. A `MATMUL_I32` job is claimed and the history row is **VERIFIED** with the
   published hash.
3. **RUN 256³ BENCHMARK** reports ms/GFLOPS.
4. **RUN NNAPI + CPU TEST** reports `delegate`, top1, latency, agreement.

MediaTek Dimensity 9300/9400: record `soc_manufacturer=MediaTek`,
`soc_model=mt6989`/`mt6991` (or the phone's reported value), and whether NNAPI
was accepted. A CPU fallback is a valid result; do not label it NPU.

## Reproduce the emulator attempt on a KVM host

```bash
sdkmanager "emulator" "system-images;android-35;google_apis;x86_64"
avdmanager create avd -n npu-king-test \
  -k "system-images;android-35;google_apis;x86_64" -d pixel_7
emulator -avd npu-king-test -no-window -gpu swiftshader_indirect
adb install -r NPU-King-0.5.0-debug.apk
```

A host with `/dev/kvm` is required for a usable run.
