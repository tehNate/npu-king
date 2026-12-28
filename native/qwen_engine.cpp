// CoCo NPU King — Qwen3.5-0.8B text + multimodal (mtmd) engine.
// Built against llama.cpp v1.2.0. Runs on CPU (arm64 NEON); no NPU claims.

#include "qwen_engine.h"

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <mutex>
#include <sstream>
#include <stdexcept>
#include <string>
#include <vector>

#include "chat.h"
#include "common.h"
#include "llama.h"
#include "mtmd-helper.h"
#include "mtmd.h"
#include "sampling.h"

#if defined(__ANDROID__)
#include <android/log.h>
#define QWEN_LOGI(...) __android_log_print(ANDROID_LOG_INFO, "QwenNative", __VA_ARGS__)
#define QWEN_LOGE(...) __android_log_print(ANDROID_LOG_ERROR, "QwenNative", __VA_ARGS__)
#else
#define QWEN_LOGI(...) do { fprintf(stderr, "[QwenNative] "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#define QWEN_LOGE(...) do { fprintf(stderr, "[QwenNative-ERR] "); fprintf(stderr, __VA_ARGS__); fprintf(stderr, "\n"); } while (0)
#endif

namespace {

struct Engine {
    std::mutex mu;
    llama_model* model = nullptr;
    llama_context* ctx = nullptr;
    const llama_vocab* vocab = nullptr;
    mtmd_context* mtmd = nullptr;
    common_chat_templates_ptr tmpls;
    int n_ctx = 4096;
    int n_batch = 1024;
    int n_threads = 4;
    int n_gpu_layers = 0;
    std::string backend_name = "cpu";
    bool vision = false;
    bool initialized = false;
};

Engine g;

std::string jsonEscape(const std::string& s) {
    std::string out;
    out.reserve(s.size() + 16);
    for (unsigned char c : s) {
        switch (c) {
            case '"': out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\n': out += "\\n"; break;
            case '\r': out += "\\r"; break;
            case '\t': out += "\\t"; break;
            case '\b': out += "\\b"; break;
            case '\f': out += "\\f"; break;
            default:
                if (c < 0x20) {
                    char buf[8];
                    snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out.push_back((char)c);
                }
        }
    }
    return out;
}

std::string formatJsonError(const std::string& error) {
    return std::string("{\"ok\":false,\"error\":\"") + jsonEscape(error) + "\"}";
}

void logCallback(enum ggml_log_level level, const char* text, void*) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR) QWEN_LOGE("%s", text);
    else if (level == GGML_LOG_LEVEL_WARN) QWEN_LOGI("WARN %s", text);
    else QWEN_LOGI("%s", text);
}

void cleanupUnlocked() {
    if (g.mtmd) { mtmd_free(g.mtmd); g.mtmd = nullptr; }
    g.tmpls.reset();
    if (g.ctx) { llama_free(g.ctx); g.ctx = nullptr; }
    g.vocab = nullptr;
    if (g.model) { llama_model_free(g.model); g.model = nullptr; }
    g.vision = false;
}

std::string buildChatPrompt(const std::string& userPrompt,
                            const std::string& systemPrompt,
                            bool addMarker) {
    common_chat_templates_inputs inputs;
    inputs.use_jinja = true;
    inputs.add_generation_prompt = true;
    inputs.add_bos = false;
    inputs.add_eos = false;
    inputs.enable_thinking = false;
    inputs.reasoning_format = COMMON_REASONING_FORMAT_NONE;

    if (!systemPrompt.empty()) {
        common_chat_msg sys;
        sys.role = "system";
        sys.content = systemPrompt;
        inputs.messages.push_back(sys);
    }
    common_chat_msg user;
    user.role = "user";
    user.content = addMarker ? (std::string(mtmd_default_marker()) + userPrompt) : userPrompt;
    inputs.messages.push_back(user);

    auto applied = common_chat_templates_apply(g.tmpls.get(), inputs);
    return applied.prompt.str();
}

std::string buildChatPromptMessages(const std::vector<coco::QwenChatMessage>& messages) {
    common_chat_templates_inputs inputs;
    inputs.use_jinja = true;
    inputs.add_generation_prompt = true;
    inputs.add_bos = false;
    inputs.add_eos = false;
    inputs.enable_thinking = false;
    inputs.reasoning_format = COMMON_REASONING_FORMAT_NONE;
    for (const auto& m : messages) {
        common_chat_msg msg;
        msg.role = m.role.empty() ? "user" : m.role;
        msg.content = m.content;
        inputs.messages.push_back(msg);
    }
    auto applied = common_chat_templates_apply(g.tmpls.get(), inputs);
    return applied.prompt.str();
}

size_t completeUtf8Len(const std::string& s) {
    size_t i = 0, n = s.size();
    while (i < n) {
        unsigned char c = (unsigned char)s[i];
        size_t len = 1;
        if ((c & 0x80) == 0) len = 1;
        else if ((c & 0xE0) == 0xC0) len = 2;
        else if ((c & 0xF0) == 0xE0) len = 3;
        else if ((c & 0xF8) == 0xF0) len = 4;
        else { i++; continue; }
        if (i + len > n) break;
        i += len;
    }
    return i;
}

bool decodeTokens(llama_context* ctx, int n_batch, const std::vector<llama_token>& tokens, llama_pos startPos, bool logitsLast) {
    common_batch batch(ctx);
    const int n = (int)tokens.size();
    for (int off = 0; off < n; off += n_batch) {
        const int cur = std::min(n_batch, n - off);
        batch.clear();
        for (int j = 0; j < cur; j++) {
            const bool wantLogit = logitsLast && (off + j == n - 1);
            batch.add(tokens[off + j], startPos + off + j, 0, wantLogit);
        }
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            return false;
        }
    }
    return true;
}

std::string sampleLoop(llama_context* ctx,
                       const llama_vocab* vocab,
                       int n_batch,
                       llama_pos n_past,
                       int maxTokens,
                       float temperature,
                       float topP,
                       int& outGenerated,
                       double& outGenMs,
                       const coco::QwenTokenCallback* onToken = nullptr,
                       bool* outCancelled = nullptr) {
    common_params_sampling sp;
    sp.seed = 42;
    sp.temp = temperature;
    sp.top_p = topP;
    sp.top_k = 40;
    sp.min_p = 0.05f;
    sp.no_perf = true;
    common_sampler* smpl = common_sampler_init(g.model, sp);
    if (!smpl) {
        throw std::runtime_error("sampler init failed");
    }

    common_batch batch(ctx);
    std::vector<llama_token> generated;
    generated.reserve(maxTokens);
    std::string pendingUtf8;
    const auto t0 = ggml_time_us();
    int count = 0;

    for (int i = 0; i < maxTokens; i++) {
        llama_token id = common_sampler_sample(smpl, ctx, -1);
        common_sampler_accept(smpl, id, true);
        if (llama_vocab_is_eog(vocab, id)) break;
        generated.push_back(id);
        count++;

        if (onToken && *onToken) {
            pendingUtf8 += common_token_to_piece(vocab, id, false);
            const size_t cut = completeUtf8Len(pendingUtf8);
            if (cut > 0) {
                std::string delta = pendingUtf8.substr(0, cut);
                pendingUtf8.erase(0, cut);
                if (!(*onToken)(delta)) {
                    if (outCancelled) *outCancelled = true;
                    break;
                }
            }
        }

        batch.clear();
        batch.add(id, n_past++, 0, true);
        if (llama_process(ctx, LLAMA_PROCESS_TYPE_DECODE, batch.get()) != 0) {
            common_sampler_free(smpl);
            throw std::runtime_error("decode failed during generation");
        }
        if (i + 1 >= maxTokens) break;
    }
    if (onToken && *onToken && !pendingUtf8.empty()) {
        const bool wasCancelled = outCancelled && *outCancelled;
        if (!wasCancelled) (*onToken)(pendingUtf8);
    }
    outGenMs = (ggml_time_us() - t0) / 1000.0;
    outGenerated = count;
    std::string text = common_detokenize(vocab, generated, false);
    common_sampler_free(smpl);
    return text;
}

} // namespace

namespace coco {

QwenLoadResult qwenLoadEx(const std::string& modelPath,
                          const std::string& mmprojPath,
                          int nCtx,
                          int nThreads,
                          int nBatch,
                          int nGpuLayers,
                          const std::string& backendName) {
    std::lock_guard<std::mutex> lock(g.mu);
    QwenLoadResult res;

    if (modelPath.empty()) {
        res.error = "model path is empty";
        return res;
    }

    if (!g.initialized) {
        llama_log_set(logCallback, nullptr);
        llama_backend_init();
        g.initialized = true;
    }

    cleanupUnlocked();

    g.n_ctx = std::max(512, std::min(nCtx, 16384));
    g.n_batch = std::max(128, std::min(nBatch, 512));
    g.n_threads = std::max(1, std::min(nThreads, 16));
    g.n_gpu_layers = std::max(0, nGpuLayers);
    g.backend_name = backendName.empty() ? "cpu" : backendName;

    llama_model_params modelParams = llama_model_default_params();
    modelParams.n_gpu_layers = g.n_gpu_layers;

    g.model = llama_model_load_from_file(modelPath.c_str(), modelParams);
    if (!g.model) {
        res.error = "failed to load model: " + modelPath;
        cleanupUnlocked();
        return res;
    }
    g.vocab = llama_model_get_vocab(g.model);
    if (!g.vocab) {
        res.error = "model vocabulary unavailable";
        cleanupUnlocked();
        return res;
    }

    llama_context_params ctxParams = llama_context_default_params();
    ctxParams.n_ctx = g.n_ctx;
    ctxParams.n_batch = g.n_batch;
    ctxParams.n_ubatch = g.n_batch;
    ctxParams.n_threads = g.n_threads;
    ctxParams.n_threads_batch = g.n_threads;
    ctxParams.no_perf = true;
    g.ctx = llama_init_from_model(g.model, ctxParams);
    if (!g.ctx) {
        res.error = "failed to create llama context";
        cleanupUnlocked();
        return res;
    }

    g.tmpls = common_chat_templates_init(g.model, "");
    if (!g.tmpls) {
        res.error = "model has no chat template";
        cleanupUnlocked();
        return res;
    }

    if (!mmprojPath.empty()) {
        mtmd_context_params mp = mtmd_context_params_default();
        mp.use_gpu = g.n_gpu_layers > 0;
        mp.print_timings = false;
        mp.n_threads = g.n_threads;
        mp.warmup = false;
        mp.batch_max_tokens = std::min(1024, g.n_batch);
        g.mtmd = mtmd_init_from_file(mmprojPath.c_str(), g.model, mp);
        if (!g.mtmd) {
            res.error = "failed to load multimodal projector: " + mmprojPath;
            cleanupUnlocked();
            return res;
        }
        g.vision = mtmd_support_vision(g.mtmd);
        if (!g.vision) {
            res.error = "mmproj does not support vision";
            cleanupUnlocked();
            return res;
        }
    }

    char desc[256] = {0};
    llama_model_desc(g.model, desc, sizeof(desc));
    const double paramsB = double(llama_model_n_params(g.model)) / 1e9;
    std::ostringstream info;
    info << "{\"ok\":true,\"backend\":\"" << jsonEscape(g.backend_name) << "\",\"description\":\"" << jsonEscape(desc)
         << "\",\"params_b\":" << paramsB
         << ",\"n_ctx\":" << g.n_ctx
         << ",\"n_threads\":" << g.n_threads
         << ",\"vision\":" << (g.vision ? "true" : "false") << "}";
    res.ok = true;
    res.infoJson = info.str();
    QWEN_LOGI("loaded %s (%.3fB params), n_ctx=%d threads=%d vision=%d",
              desc, paramsB, g.n_ctx, g.n_threads, (int)g.vision);
    return res;
}

void qwenFree() {
    std::lock_guard<std::mutex> lock(g.mu);
    cleanupUnlocked();
}

std::string qwenGenerate(const std::string& prompt,
                         const std::string& systemPrompt,
                         int maxTokens,
                         float temperature,
                         float topP,
                         bool withImage,
                         const std::string& imagePath) {
    std::lock_guard<std::mutex> lock(g.mu);
    if (!g.model || !g.ctx || !g.vocab || !g.tmpls) {
        return formatJsonError("model not loaded");
    }
    if (withImage && !g.mtmd) {
        return formatJsonError("mmproj not loaded; load Qwen3.5-0.8B mmproj for vision");
    }

    maxTokens = std::max(1, std::min(maxTokens, 1024));
    temperature = std::max(0.0f, std::min(temperature, 2.0f));
    topP = std::max(0.05f, std::min(topP, 1.0f));

    try {
        std::string formatted;
        if (withImage) {
            formatted = buildChatPrompt(prompt, systemPrompt, true);
            const std::string marker = mtmd_default_marker();
            if (formatted.find(marker) == std::string::npos) {
                formatted = buildChatPrompt(marker + prompt, systemPrompt, false);
            }
        } else {
            formatted = buildChatPrompt(prompt, systemPrompt, false);
        }

        const int n_prompt_budget = std::max(64, g.n_ctx - maxTokens - 16);
        int promptTokens = 0;
        int generatedTokens = 0;
        double promptMs = 0.0, genMs = 0.0;
        llama_pos n_past = 0;

        const auto tStart = ggml_time_us();
        llama_memory_clear(llama_get_memory(g.ctx), true);

        if (withImage) {
            mtmd_helper_init_opt initOpt = mtmd_helper_init_opt_default();
            auto bitmapRes = mtmd_helper_bitmap_init_from_file(g.mtmd, imagePath.c_str(), false, initOpt);
            if (!bitmapRes.bitmap) {
                return formatJsonError("failed to decode image: " + imagePath);
            }

            const std::string marker = mtmd_default_marker();
            std::vector<std::string> segments;
            size_t start = 0, pos;
            while ((pos = formatted.find(marker, start)) != std::string::npos) {
                segments.push_back(formatted.substr(start, pos - start));
                start = pos + marker.size();
            }
            segments.push_back(formatted.substr(start));
            if (segments.size() - 1 != 1) {
                mtmd_bitmap_free(bitmapRes.bitmap);
                return formatJsonError("expected exactly one media marker in prompt");
            }

            std::vector<mtmd_input_text> texts(segments.size());
            std::vector<mtmd_input_part> parts;
            for (size_t i = 0; i < segments.size(); i++) {
                texts[i] = {segments[i].data(), segments[i].size(), false, true};
                parts.push_back({&texts[i], nullptr});
                if (i < 1) parts.push_back({nullptr, bitmapRes.bitmap});
            }
            std::vector<const mtmd_input_part*> partPtrs;
            for (const auto& p : parts) partPtrs.push_back(&p);

            mtmd_input_chunks* chunks = mtmd_input_chunks_init();
            if (!chunks) {
                mtmd_bitmap_free(bitmapRes.bitmap);
                return formatJsonError("mtmd chunks init failed");
            }
            int32_t tr = mtmd_tokenize_from_parts(g.mtmd, chunks, partPtrs.data(), partPtrs.size(), false);
            mtmd_bitmap_free(bitmapRes.bitmap);
            if (tr != 0) {
                mtmd_input_chunks_free(chunks);
                return formatJsonError("mtmd_tokenize_from_parts failed: " + std::to_string(tr));
            }

            const size_t nChunks = mtmd_input_chunks_size(chunks);
            if (nChunks == 0) {
                mtmd_input_chunks_free(chunks);
                return formatJsonError("empty multimodal prompt");
            }

            const auto tEval = ggml_time_us();
            for (size_t i = 0; i < nChunks; i++) {
                const mtmd_input_chunk* chunk = mtmd_input_chunks_get(chunks, i);
                llama_pos newPast = n_past;
                int32_t er = mtmd_helper_eval_chunk_single(
                    g.mtmd, g.ctx, chunk, n_past, 0, g.n_batch,
                    i == nChunks - 1, &newPast);
                if (er != 0) {
                    mtmd_input_chunks_free(chunks);
                    return formatJsonError("multimodal eval failed: " + std::to_string(er));
                }
                n_past = newPast;
            }
            promptMs = (ggml_time_us() - tEval) / 1000.0;
            promptTokens = (int)n_past;
            mtmd_input_chunks_free(chunks);
        } else {
            std::vector<llama_token> tokens = common_tokenize(g.ctx, formatted, false, true);
            if (tokens.empty()) {
                return formatJsonError("prompt tokenized to zero tokens");
            }
            if ((int)tokens.size() > n_prompt_budget) {
                tokens.erase(tokens.begin(), tokens.begin() + ((int)tokens.size() - n_prompt_budget));
            }
            promptTokens = (int)tokens.size();
            const auto tEval = ggml_time_us();
            if (!decodeTokens(g.ctx, g.n_batch, tokens, 0, true)) {
                return formatJsonError("prompt decode failed");
            }
            promptMs = (ggml_time_us() - tEval) / 1000.0;
            n_past = promptTokens;
        }

        std::string text = sampleLoop(g.ctx, g.vocab, g.n_batch, n_past, maxTokens,
                                      temperature, topP, generatedTokens, genMs);
        const double totalMs = (ggml_time_us() - tStart) / 1000.0;
        const double tps = genMs > 0.0 ? (generatedTokens / (genMs / 1000.0)) : 0.0;
        QWEN_LOGI("generated %d tokens (prompt %d) in %.1f ms (%.2f tok/s)",
                  generatedTokens, promptTokens, totalMs, tps);

        std::ostringstream out;
        out << "{\"ok\":true,\"text\":\"" << jsonEscape(text) << "\""
            << ",\"prompt_tokens\":" << promptTokens
            << ",\"generated_tokens\":" << generatedTokens
            << ",\"prompt_ms\":" << promptMs
            << ",\"gen_ms\":" << genMs
            << ",\"tokens_per_sec\":" << tps
            << ",\"backend\":\"" << jsonEscape(g.backend_name) << "\""
            << ",\"vision\":" << (withImage ? "true" : "false") << "}";
        return out.str();
    } catch (const std::exception& e) {
        return formatJsonError(std::string("generation error: ") + e.what());
    } catch (...) {
        return formatJsonError("generation error: unknown exception");
    }
}

QwenChatResult qwenChat(const std::vector<QwenChatMessage>& messages,
                        const QwenChatOptions& options,
                        const QwenTokenCallback& onToken) {
    QwenChatResult res;
    std::lock_guard<std::mutex> lock(g.mu);
    auto fail = [&](const std::string& e) {
        res.ok = false;
        res.error = e;
        res.statsJson = formatJsonError(e);
        return res;
    };
    if (!g.model || !g.ctx || !g.vocab || !g.tmpls) return fail("model not loaded");
    if (messages.empty()) return fail("no messages");
    const int maxTokens = std::max(1, std::min(options.maxTokens, 1024));
    const float temperature = std::max(0.0f, std::min(options.temperature, 2.0f));
    const float topP = std::max(0.05f, std::min(options.topP, 1.0f));
    try {
        const std::string formatted = buildChatPromptMessages(messages);
        std::vector<llama_token> tokens = common_tokenize(g.ctx, formatted, false, true);
        if (tokens.empty()) return fail("prompt tokenized to zero tokens");
        const int budget = std::max(64, g.n_ctx - maxTokens - 16);
        if ((int)tokens.size() > budget) {
            tokens.erase(tokens.begin(), tokens.begin() + ((int)tokens.size() - budget));
        }
        const auto tStart = ggml_time_us();
        llama_memory_clear(llama_get_memory(g.ctx), true);
        const auto tEval = ggml_time_us();
        if (!decodeTokens(g.ctx, g.n_batch, tokens, 0, true)) return fail("prompt decode failed");
        const double promptMs = (ggml_time_us() - tEval) / 1000.0;
        int generatedTokens = 0;
        double genMs = 0.0;
        bool cancelled = false;
        const QwenTokenCallback* cb = onToken ? &onToken : nullptr;
        const std::string text = sampleLoop(g.ctx, g.vocab, g.n_batch, (llama_pos)tokens.size(), maxTokens,
                                            temperature, topP, generatedTokens, genMs, cb, &cancelled);
        const double totalMs = (ggml_time_us() - tStart) / 1000.0;
        const double tps = genMs > 0.0 ? (generatedTokens / (genMs / 1000.0)) : 0.0;
        QWEN_LOGI("chat generated %d tokens (prompt %d) in %.1f ms (%.2f tok/s)%s",
                  generatedTokens, (int)tokens.size(), totalMs, tps, cancelled ? " [cancelled]" : "");
        res.ok = true;
        res.cancelled = cancelled;
        res.text = text;
        std::ostringstream out;
        out << "{\"ok\":true,\"text\":\"" << jsonEscape(text) << "\""
            << ",\"prompt_tokens\":" << tokens.size()
            << ",\"generated_tokens\":" << generatedTokens
            << ",\"prompt_ms\":" << promptMs
            << ",\"gen_ms\":" << genMs
            << ",\"tokens_per_sec\":" << tps
            << ",\"backend\":\"" << jsonEscape(g.backend_name) << "\""
            << ",\"cancelled\":" << (cancelled ? "true" : "false")
            << ",\"prompt_chars\":" << formatted.size() << "}";
        res.statsJson = out.str();
        return res;
    } catch (const std::exception& e) {
        return fail(std::string("generation error: ") + e.what());
    } catch (...) {
        return fail("generation error: unknown exception");
    }
}

std::string qwenBackend() {
    std::lock_guard<std::mutex> lock(g.mu);
    return g.backend_name;
}

bool qwenLoaded() {
    std::lock_guard<std::mutex> lock(g.mu);
    return g.model != nullptr && g.ctx != nullptr;
}

bool qwenVisionAvailable() {
    std::lock_guard<std::mutex> lock(g.mu);
    return g.mtmd != nullptr;
}

QwenLoadResult qwenLoad(const std::string& modelPath,
                        const std::string& mmprojPath,
                        int nCtx,
                        int nThreads,
                        int nBatch) {
    return qwenLoadEx(modelPath, mmprojPath, nCtx, nThreads, nBatch, 0, "cpu");
}

} // namespace coco
