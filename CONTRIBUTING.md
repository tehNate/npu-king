# Contributing

## Build and test

```bash
export ANDROID_HOME=/opt/android-sdk
./gradlew test
./gradlew assembleDebug
```

Requirements: JDK 17, Android SDK 35, Gradle 8.7 (wrapper included).

Any change to `compute/MatMulI32.kt` or the worker result envelope must keep the
published KAT (`m=n=k=8, seed=1234` →
`85fcdc39515470ab8c0a78718344741e7b2f0a4ce99a365931fa1c5f51fe3bb3`) passing and
must be coordinated with the Python tracker verifier.

## Style

- Kotlin, Jetpack Compose, Material 3.
- Keep the tracker API client (`net/BatchApi.kt`) in sync with BatchDaddy's
  `docs/API.md`, including `job_type` and the result ack fields
  (`verified`, `result_sha256`, `verification_error`).
- Do not add tracker, payout, or treasury-key code here. NPU King is the worker.
- Escape or length-limit any server-provided text before showing it in the UI.
- Do not claim NPU execution. `delegate=nnapi` is an NNAPI path, not proof the
  NPU ran; the inference result must keep `npu_claimed=false`.

## Pull requests

1. Describe the user-visible change and the protocol impact.
2. Build the debug APK and include the SHA-256 in the PR.
3. Test standalone mode and, if possible, a local BatchDaddy tracker.
4. Do not commit `local.properties`, `.gradle/`, `build/`, APKs, keystores, or
   tokens.

## Scope

NPU King owns the Android app: NPU detection, worker service, settings, and the
standalone probe. The tracker, marketplace, company coins, and payout accounting
live in [BatchDaddy](https://github.com/tehNate/batch-daddy).
