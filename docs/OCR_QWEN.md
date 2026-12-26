# OCR + Qwen3.5-0.8B on-device (NPU King 0.7.0+)

NPU King 0.8.0 adds BatchDaddy document jobs (PDF/image OCR + Qwen map/reduce analysis; see `PROTOCOL.md`). NPU King 0.7.0 added local OCR and a lightweight local language/vision model;
**0.7.1** adds an automatic GitHub backup mirror for the model files.
No image, OCR text, or model prompt leaves the phone.

## Components

### OCR — Google ML Kit Text Recognition v2
- Dependency: `com.google.mlkit:text-recognition:16.0.1` (bundled Latin model).
- Runs fully offline; no Play Services model download required.
- Flow: pick image or take photo → downscale to max 2048 px → ML Kit text
  blocks → show/copy text and latency. The image is cached as JPEG for Qwen
  vision input.
- Not trained/fine-tuned here; ML Kit is a deterministic on-device library.

### Qwen — Qwen3.5-0.8B (GGUF Q4_0) + optional mmproj
- Model: `ggml-org/Qwen3.5-0.8B-GGUF` (official llama.cpp GGUF).
- Text model: `Qwen3.5-0.8B-Q4_0.gguf`
  - 563,036,064 bytes
  - SHA-256 `57d1997790d1744fba5b40a7317df71ea5e2acee28c47e78f0cce39c0703f8cf`
- Vision projector (optional): `mmproj-Qwen3.5-0.8B-Q8_0.gguf`
  - 115,923,616 bytes
  - SHA-256 `6c956be1be0cedf25f0c0452c0ec3d084608a5207ffca064f28ced88ace4d84d`
- Architecture: Qwen3.5 unified vision-language (text + vision); benchmark
  target is prototyping/research per the Qwen model card, Apache-2.0.
- Runtime: llama.cpp **v1.2.0** (`libllama`, `libllama-common`, `libmtmd`,
  `libggml`) statically linked into `libcoco_qwen.so`, arm64-v8a, CPU only
  (NEON, no OpenMP/GPU/NPU). `npu_claimed` is always false.
- Context: 4096 tokens; max generation 256 tokens; temperature 0.3, top-p 0.9.
- Memory: weights are mmap'd; with text-only model + 4096 context expect a
  roughly 0.7–1.2 GB app working-set; adding the 116 MB mmproj and an image
  adds vision activations. Designed to fit 8 GB phones; close other apps for
  vision tests.

## Model files are NOT bundled in the APK

The app stores models under its app-specific external directory:

```
/sdcard/Android/data/com.batchdaddy/files/models/
  Qwen3.5-0.8B-Q4_0.gguf
  mmproj-Qwen3.5-0.8B-Q8_0.gguf
```

Options:
1. **In-app download (0.7.1 with mirror fallback):** tap **Download
   Qwen3.5-0.8B text (563 MB)** and optionally **Download vision projector
   (116 MB)**. The app tries Hugging Face first; if that fails (HTTP error,
   network failure, wrong size or SHA-256) it deletes the partial file and
   retries automatically from the pinned GitHub release assets in
   [`tehNate/npu-king-models`](https://github.com/tehNate/npu-king-models)
   (tag `models-v1`). Status shows `(source 1/2)` / `(source 2/2)`. Every
   source is verified against the SHA-256 values above before use;
   `.sha256.ok` marker is written.
2. **adb side-load (faster for testing):**

```bash
adb push Qwen3.5-0.8B-Q4_0.gguf /sdcard/Android/data/com.batchdaddy/files/models/
adb push mmproj-Qwen3.5-0.8B-Q8_0.gguf /sdcard/Android/data/com.batchdaddy/files/models/
```

Then open the app and tap **Verify files** (required for side-loaded files).
Model download URLs (primary / backup):

- `https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/main/Qwen3.5-0.8B-Q4_0.gguf`
- `https://github.com/tehNate/npu-king-models/releases/download/models-v1/Qwen3.5-0.8B-Q4_0.gguf`
- `https://huggingface.co/ggml-org/Qwen3.5-0.8B-GGUF/resolve/main/mmproj-Qwen3.5-0.8B-Q8_0.gguf`
- `https://github.com/tehNate/npu-king-models/releases/download/models-v1/mmproj-Qwen3.5-0.8B-Q8_0.gguf`

The backup repo also publishes `MANIFEST.json`, `SHA256SUMS`,
`THIRD_PARTY_NOTICES.md` and `licenses/Qwen3.5-0.8B-Apache-2.0.txt`, and is
intended to hold future custom models as additional GitHub Releases.

## UI flows (0.7.0+)

Card **OCR + Qwen 3.5-0.8B**:

1. **Pick image** (photo picker) or **Take photo** → ML Kit OCR runs
   automatically; OCR text + latency are displayed and stored in the report.
2. **OCR cleanup** → sends OCR text to Qwen3.5-0.8B (text-only) with a cleanup
   prompt; result and tokens/s are displayed.
3. **Qwen vision OCR on image** → uses the loaded mmproj + cached JPEG and asks
   Qwen to read/describe the image; compares against ML Kit OCR.
4. **Ask Qwen** → custom prompt, text-only.
5. Output stats include backend (`CPU`), prompt/generation tokens, prompt/gen
   ms, tokens/s; exported device report includes `ai.ocr` and `ai.qwen`.

The model loads lazily on first Qwen use; loading the 537 MB text model may take
a few seconds. Vision requires both files verified.

## Build integration

- Native source: `native/qwen_engine.{h,cpp}`, `native/qwen_jni.cpp`,
  `native/CMakeLists.txt`.
- Build script: `scripts/build-qwen-android.sh` (needs NDK 28.2 and llama.cpp
  v1.2.0 checkout; outputs `app/src/main/jniLibs/arm64-v8a/libcoco_qwen.so`).
- Gradle: `abiFilters += "arm64-v8a"`; R8 keep rule for `QwenEngine` and native
  method names in `app/proguard-rules.pro`.
- OCR dependency: `com.google.mlkit:text-recognition:16.0.1`.

## Physical-device test checklist (Poco X8 Pro / 8 GB class)

- [ ] Install 0.8.0 release APK; open app; check header version `0.8.0`.
- [ ] Download or adb-push both GGUF files; tap Verify files → both verified.
- [ ] Pick/take a clear printed text image → ML Kit OCR text matches.
- [ ] Tap OCR cleanup → cleaned text shown; record tokens/s and ms.
- [ ] Tap Qwen vision OCR on image → text/description shown; compare with ML Kit.
- [ ] Test in airplane mode after models are downloaded (fully offline).
- [ ] Export device report; confirm `ai.ocr` and `ai.qwen` fields present and no
      tokens/secrets included.
- [ ] Repeat with low light / non-English text if applicable.
- [ ] Watch memory/thermal behavior on the 8 GB phone; record tokens/s.

## Known limitations

- Qwen is 0.8B; quality is limited compared to larger 2B+ models. Do not
  present outputs as OCR ground truth; use ML Kit OCR for exact text capture.
- Qwen is CPU-only in 0.7.0+. NPU acceleration for this architecture is not
  provided by llama.cpp; vendor NPU SDKs would require separate conversion.
- Vision OCR quality/latency will be measured on real hardware; no emulator is
  available on the build host (no KVM).
- Custom training/fine-tuning is on the roadmap; see `docs/TRAINING_TODO.md`.

## Verification (2026-12-26)

- **0.8.1:** Gradle `./gradlew test assembleRelease` → BUILD SUCCESSFUL; APK
  `NPU-King-0.8.1-release.apk` (30 MB), versionCode 12, versionName 0.8.1,
  SHA-256 `a93601f829e6ee244c7f3a4af3e2a27dd7c3b6ee1b0e50046c8a58bbc91bd89c`, same release signer. Model Manager self-heals corrupt
  files: Verify checks size, GGUF header and SHA-256, deletes mismatches, retries
  Hugging Face + GitHub backup and re-verifies the final file.

## Verification (2026-12-22)

- **0.8.0:** Gradle `./gradlew test assembleRelease` → BUILD SUCCESSFUL; APK
  `NPU-King-0.8.0-release.apk` (30 MB), versionCode 11, versionName 0.8.0,
  SHA-256 `e35e5a0f4d9436f861fbba94979fdb354e927d0244e065f0d9e2552228d829eb`, same release signer. Adds
  `DOC_OCR_ANALYZE` worker support (PDF render + OCR + Qwen map/reduce,
  capabilities, task-input download).
- **0.7.1:** Gradle `./gradlew test assembleRelease` → BUILD SUCCESSFUL; APK
  `NPU-King-0.7.1-release.apk` (30 MB), versionCode 10, versionName 0.7.1,
  SHA-256 `44880ea69b7849d1f6317e5aeeb534e616d3ccde58ac79e62187a68a8ca3614c`, same release signer. Adds GitHub mirror fallback in
  `ModelManager`; both GitHub release assets re-downloaded and SHA-256 checked
  against the pinned values.
- **0.7.0:** APK `NPU-King-0.7.0-release.apk` (30 MB), versionCode 9,
  versionName 0.7.0,
  signed with the CoCo NPU King release key (cert SHA-256 `52553577…5447a`).
- APK contains `lib/arm64-v8a/libcoco_qwen.so` (12.3 MB),
  `libmlkit_google_ocr_pipeline.so` (11.1 MB), `libtensorflowlite_jni.so`.
- Native engine built from llama.cpp v1.2.0 + mtmd with NDK 28.2 for
  arm64-v8a; host CPU test used the same `qwen_engine.cpp` and official
  ggml-org GGUF files (hashes verified):
  - text-only prompt "Reply with exactly: OK" → `OK` (17 prompt tokens,
    44.9 tok/s on x86_64 host, 4 threads)
  - vision test on a synthetic PNG (`CoCo OCR TEST 2026` / `Qwen 3.5 0.8B on
    Poco X8 Pro` / `Order #12345 TOTAL 42.50`) → exact text returned
    (61 prompt tokens, 41 generated tokens, 40.8 tok/s, image encode 4.46 s on
    host, CPU)
  - compute buffer with n_ctx 4096 / n_batch 512 = 501 MiB; weights ~537 MB
    text (plus 111 MB projector when vision is loaded)
  - OCR-cleanup probe on a short garbled string returned it unchanged at 0.8B;
    treat Qwen cleanup as assistive and ML Kit OCR as raw-text baseline.
- No Android device/emulator available on the build host (no KVM); physical
  Poco X8 Pro tests remain for the in-app checklist above.
