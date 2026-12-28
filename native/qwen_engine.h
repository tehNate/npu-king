#pragma once

#include <functional>
#include <string>
#include <vector>

namespace coco {

struct QwenLoadResult {
    bool ok = false;
    std::string error;
    std::string infoJson;
};

struct QwenChatMessage {
    std::string role;    // "system" | "user" | "assistant"
    std::string content;
};

struct QwenChatOptions {
    int maxTokens = 512;
    float temperature = 0.3f;
    float topP = 0.9f;
};

// Called for each streamed text delta. Return false to cancel generation.
using QwenTokenCallback = std::function<bool(const std::string&)>;

struct QwenChatResult {
    bool ok = false;
    bool cancelled = false;
    std::string text;
    std::string error;
    std::string statsJson; // {ok,text,error,prompt_tokens,generated_tokens,prompt_ms,gen_ms,tokens_per_sec,backend,cancelled}
};

QwenLoadResult qwenLoadEx(const std::string& modelPath,
                          const std::string& mmprojPath,
                          int nCtx,
                          int nThreads,
                          int nBatch,
                          int nGpuLayers,
                          const std::string& backendName);
QwenLoadResult qwenLoad(const std::string& modelPath,
                        const std::string& mmprojPath,
                        int nCtx,
                        int nThreads,
                        int nBatch);
void qwenFree();

// Multi-turn chat completion over the loaded model with optional streaming and
// cancellation (callback returns false). Safe to call from a worker thread.
QwenChatResult qwenChat(const std::vector<QwenChatMessage>& messages,
                        const QwenChatOptions& options,
                        const QwenTokenCallback& onToken = nullptr);

// Returns a JSON object string:
// { ok, text, error, prompt_tokens, generated_tokens, prompt_ms, gen_ms,
//   tokens_per_sec, backend, vision }
std::string qwenGenerate(const std::string& prompt,
                         const std::string& systemPrompt,
                         int maxTokens,
                         float temperature,
                         float topP,
                         bool withImage,
                         const std::string& imagePath);

std::string qwenBackend();
bool qwenLoaded();
bool qwenVisionAvailable();

} // namespace coco
