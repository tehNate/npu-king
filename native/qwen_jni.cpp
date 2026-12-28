// JNI bridge for com.batchdaddy.llm.QwenEngine.
#include <jni.h>

#include <string>
#include <vector>

#include "qwen_engine.h"

namespace {

std::string jstringToUtf8(JNIEnv* env, jstring s) {
    if (!s) return {};
    const jsize len = env->GetStringLength(s);
    const jchar* chars = env->GetStringChars(s, nullptr);
    std::string out;
    out.reserve((size_t)len);
    for (jsize i = 0; i < len; i++) {
        uint32_t cp = chars[i];
        if (cp >= 0xD800 && cp <= 0xDBFF && i + 1 < len) {
            uint32_t lo = chars[i + 1];
            if (lo >= 0xDC00 && lo <= 0xDFFF) {
                cp = 0x10000 + ((cp - 0xD800) << 10) + (lo - 0xDC00);
                i++;
            }
        }
        if (cp < 0x80) {
            out.push_back((char)cp);
        } else if (cp < 0x800) {
            out.push_back((char)(0xC0 | (cp >> 6)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        } else if (cp < 0x10000) {
            out.push_back((char)(0xE0 | (cp >> 12)));
            out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        } else {
            out.push_back((char)(0xF0 | (cp >> 18)));
            out.push_back((char)(0x80 | ((cp >> 12) & 0x3F)));
            out.push_back((char)(0x80 | ((cp >> 6) & 0x3F)));
            out.push_back((char)(0x80 | (cp & 0x3F)));
        }
    }
    env->ReleaseStringChars(s, chars);
    return out;
}

jstring utf8ToJstring(JNIEnv* env, const std::string& s) {
    std::vector<jchar> out;
    out.reserve(s.size());
    size_t i = 0;
    while (i < s.size()) {
        uint32_t cp = 0;
        unsigned char c = (unsigned char)s[i];
        if (c < 0x80) { cp = c; i += 1; }
        else if ((c & 0xE0) == 0xC0 && i + 1 < s.size()) {
            cp = ((c & 0x1F) << 6) | ((unsigned char)s[i + 1] & 0x3F); i += 2;
        } else if ((c & 0xF0) == 0xE0 && i + 2 < s.size()) {
            cp = ((c & 0x0F) << 12) | (((unsigned char)s[i + 1] & 0x3F) << 6) | ((unsigned char)s[i + 2] & 0x3F); i += 3;
        } else if ((c & 0xF8) == 0xF0 && i + 3 < s.size()) {
            cp = ((c & 0x07) << 18) | (((unsigned char)s[i + 1] & 0x3F) << 12) |
                 (((unsigned char)s[i + 2] & 0x3F) << 6) | ((unsigned char)s[i + 3] & 0x3F); i += 4;
        } else {
            cp = 0xFFFD; i += 1;
        }
        if (cp <= 0xFFFF) {
            out.push_back((jchar)cp);
        } else {
            cp -= 0x10000;
            out.push_back((jchar)(0xD800 + (cp >> 10)));
            out.push_back((jchar)(0xDC00 + (cp & 0x3FF)));
        }
    }
    return env->NewString(out.data(), (jsize)out.size());
}

} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeLoad(JNIEnv* env, jobject, jstring jModel, jstring jMmproj,
                                              jint nCtx, jint nThreads, jint nBatch) {
    try {
        auto res = coco::qwenLoad(jstringToUtf8(env, jModel), jstringToUtf8(env, jMmproj), nCtx, nThreads, nBatch);
        return utf8ToJstring(env, res.infoJson.empty() ? res.error : res.infoJson);
    } catch (const std::exception& e) {
        return utf8ToJstring(env, std::string("{\"ok\":false,\"error\":\"") + e.what() + "\"}");
    } catch (...) {
        return utf8ToJstring(env, "{\"ok\":false,\"error\":\"native load failed\"}");
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeFree(JNIEnv*, jobject) {
    coco::qwenFree();
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeGenerate(JNIEnv* env, jobject, jstring jPrompt, jstring jSystem,
                                                  jint maxTokens, jfloat temperature, jfloat topP,
                                                  jboolean withImage, jstring jImage) {
    try {
        std::string json = coco::qwenGenerate(
            jstringToUtf8(env, jPrompt),
            jstringToUtf8(env, jSystem),
            maxTokens, temperature, topP,
            withImage == JNI_TRUE,
            jstringToUtf8(env, jImage));
        return utf8ToJstring(env, json);
    } catch (...) {
        return utf8ToJstring(env, "{\"ok\":false,\"error\":\"native generation failed\"}");
    }
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeBackend(JNIEnv* env, jobject) {
    return utf8ToJstring(env, coco::qwenBackend());
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeLoaded(JNIEnv*, jobject) {
    return coco::qwenLoaded() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jboolean JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeVisionAvailable(JNIEnv*, jobject) {
    return coco::qwenVisionAvailable() ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_batchdaddy_llm_QwenEngine_nativeChat(JNIEnv* env, jobject, jobjectArray jRoles, jobjectArray jContents,
                                              jint maxTokens, jfloat temperature, jfloat topP, jobject callback) {
    try {
        const jsize n = jRoles ? env->GetArrayLength(jRoles) : 0;
        std::vector<coco::QwenChatMessage> msgs;
        msgs.reserve((size_t)n);
        for (jsize i = 0; i < n; i++) {
            auto jr = (jstring)env->GetObjectArrayElement(jRoles, i);
            auto jc = (jstring)env->GetObjectArrayElement(jContents, i);
            coco::QwenChatMessage m;
            m.role = jstringToUtf8(env, jr);
            m.content = jstringToUtf8(env, jc);
            if (jr) env->DeleteLocalRef(jr);
            if (jc) env->DeleteLocalRef(jc);
            msgs.push_back(std::move(m));
        }
        coco::QwenChatOptions opts;
        opts.maxTokens = maxTokens;
        opts.temperature = temperature;
        opts.topP = topP;
        jmethodID onTokenMid = nullptr;
        if (callback) {
            jclass cls = env->GetObjectClass(callback);
            onTokenMid = env->GetMethodID(cls, "onToken", "(Ljava/lang/String;)Z");
            env->DeleteLocalRef(cls);
        }
        coco::QwenTokenCallback cb = nullptr;
        if (callback && onTokenMid) {
            cb = [env, callback, onTokenMid](const std::string& delta) -> bool {
                jstring js = utf8ToJstring(env, delta);
                jboolean keep = env->CallBooleanMethod(callback, onTokenMid, js);
                env->DeleteLocalRef(js);
                if (env->ExceptionCheck()) { env->ExceptionClear(); return false; }
                return keep == JNI_TRUE;
            };
        }
        auto res = coco::qwenChat(msgs, opts, cb);
        return utf8ToJstring(env, res.statsJson.empty()
            ? std::string("{\"ok\":false,\"error\":\"native chat failed\"}") : res.statsJson);
    } catch (const std::exception& e) {
        return utf8ToJstring(env, std::string("{\"ok\":false,\"error\":\"native chat exception\"}"));
    } catch (...) {
        return utf8ToJstring(env, "{\"ok\":false,\"error\":\"native chat failed\"}");
    }
}
