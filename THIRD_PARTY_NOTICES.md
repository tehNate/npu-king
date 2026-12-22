# NPU King third-party notices

- **llama.cpp** (v1.2.0) — MIT License, https://github.com/ggml-org/llama.cpp.
  Statically linked into `libcoco_qwen.so` (llama, llama-common, mtmd, ggml).
- **Qwen3.5-0.8B** — Apache License 2.0, Qwen team / Alibaba Cloud.
  GGUF weights are downloaded by the user at runtime from
  `ggml-org/Qwen3.5-0.8B-GGUF` (primary) or the pinned GitHub backup release
  in `tehNate/npu-king-models` (`models-v1`, unmodified Apache-2.0 copies with
  license/attribution in that repository) and are not bundled in the APK or
  this repository.
- **Google ML Kit Text Recognition v2** — subject to Google APIs Terms of
  Service / ML Kit terms; bundled on-device OCR model (`com.google.mlkit:text-recognition:16.0.1`).
- **TensorFlow Lite** — Apache License 2.0 (existing app dependency).
- **OkHttp** — Apache License 2.0 (existing app dependency).
- **CoCo NPU King** — GPL-3.0 (see LICENSE).
