# NPU King custom training TODO (future work)

This is a planning TODO; nothing here is enabled in 0.7.1.

## Goals

1. Improve OCR/field-extraction accuracy for user-provided documents/forms
   without sending data to the cloud.
2. Optionally fine-tune Qwen3.5-0.8B (LoRA/SFT) for:
   - OCR post-correction / cleanup (fixing common OCR mistakes, preserving text)
   - structured field extraction (receipts, labels, invoices)
   - short on-device Q&A over OCR text
3. Keep model artifacts reproducible, signed, and verifiable on-device.

## Data collection (privacy first)

- No training data leaves a phone without explicit opt-in.
- Prefer a local export flow: user selects OCR result → labels correction →
  exports JSON (image hash, ML Kit text, corrected text) via share sheet.
- Maintain a consented, versioned dataset with PII redaction; store hashes of
  images, never raw images in public repos.
- License/consent checks for any public OCR datasets.

## Training plan (offline on GPU host; not on 204/phone)

- Base: Qwen3.5-0.8B (Apache-2.0) + PEFT LoRA (rank 16–32) for text cleanup;
  multimodal LoRA for vision only if a supported trainer exists.
- Dataset split: train/val/test by document source; metrics: character error
  rate (CER), exact-match, field F1, hallucination rate.
- Evaluate against ML Kit OCR baseline and Qwen3.5-0.8B zero-shot before any
  fine-tune is shipped.
- Convert merged model to GGUF (llama.cpp `convert_hf_to_gguf.py`), quantize
  Q4_0/Q4_K_M, validate with the same prompts on host and phone.
- Publish weights as GitHub Release assets in `tehNate/npu-king-models` (never
  commit GGUF files to Git), update its `MANIFEST.json` (name, size, SHA-256,
  role, base model, license, changelog, eval metrics, release URL), add
  license/attribution, and mirror links on `cocoio.cc/npu-king.html`.
- Reference the manifest in the in-app model manager with verified hashes and
  GitHub fallback URLs.
- Keep a model rollback path (previous GGUF) and sign/hash verification.
- Never claim NPU execution unless a real vendor backend is used and measured.
