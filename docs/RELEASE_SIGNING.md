# NPU King release signing (0.6.0+)

Release APKs are signed with the NPU King release keystore. The keystore and
`keystore.properties` are **never committed** (both are gitignored) and live on
the build host at:

- `$NPU_KING_KEY_DIR/release.jks` (mode 600, outside the repository)
- `./keystore.properties` (mode 600; referenced by Gradle, gitignored)
- an encrypted backup copy in secure storage outside the repository

Certificate SHA-256: `52:55:35:77:12:C3:65:76:77:C0:1B:F7:D9:D5:9F:A1:61:C3:1E:BE:4C:9C:21:D7:8E:20:FB:9C:4E:B5:44:7A`

Build:

```bash
cd npu-king
./gradlew test assembleRelease
# output: app/build/outputs/apk/release/app-release.apk
```

Verify the signer and version:

```bash
/opt/android-sdk/build-tools/35.0.0/apksigner verify --print-certs app/build/outputs/apk/release/app-release.apk
/opt/android-sdk/build-tools/35.0.0/aapt dump badging app/build/outputs/apk/release/app-release.apk | head -1
```

The **0.8.1** release APK is `NPU-King-0.8.1-release.apk`
(SHA-256 `a93601f829e6ee244c7f3a4af3e2a27dd7c3b6ee1b0e50046c8a58bbc91bd89c`, 30 MB), versionCode 12. Self-healing model verification (Verify button, auto-repair + GitHub backup re-download, explicit Installed state).

The **0.8.0** release APK is `NPU-King-0.8.0-release.apk`
(SHA-256 `e35e5a0f4d9436f861fbba94979fdb354e927d0244e065f0d9e2552228d829eb`, 30 MB), versionCode 11. It adds
`DOC_OCR_ANALYZE` BatchDaddy document jobs: private input download, PDF page
rendering + ML Kit OCR, Qwen map/reduce analysis, capabilities and 900 s
document task support. Built with `./gradlew test assembleRelease`.

The **0.7.1** release APK is `NPU-King-0.7.1-release.apk`
(SHA-256 `44880ea69b7849d1f6317e5aeeb534e616d3ccde58ac79e62187a68a8ca3614c`, 30 MB), versionCode 10. It adds an automatic fallback
to the pinned GitHub backup release of the Qwen models/vision projector in
`tehNate/npu-king-models` (`models-v1`) when Hugging Face fails or is
unavailable. Built with `./gradlew test assembleRelease` (still requires
`app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so`).

The **0.7.0** release APK is `NPU-King-0.7.0-release.apk`
(SHA-256 `52fe709df431420899bc1a4609ca2282ff7f53ffb6c509799c5c73e623ed27fc`,
30 MB). It adds ML Kit OCR and Qwen3.5-0.8B (llama.cpp CPU + optional vision
projector), versionCode 9. Built with:
`./gradlew test assembleRelease` (requires `app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so`
from `scripts/build-qwen-android.sh`). The 0.6.0 release APK remains
`NPU-King-0.6.0-release.apk` (SHA-256 `62f74847…3821a`). All default to
`https://batch.coco.cc` with fallback to `https://batch.cocoio.cc`; default
company pool `batchdaddy-mainnet` (mainnet BATCH #1011).
