#pragma once

#include <string>

namespace coco {

struct QwenLoadResult {
    bool ok = false;
    std::string error;
    std::string infoJson;
};

QwenLoadResult qwenLoad(const std::string& modelPath,
                        const std::string& mmprojPath,
                        int nCtx,
                        int nThreads,
                        int nBatch);
void qwenFree();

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
