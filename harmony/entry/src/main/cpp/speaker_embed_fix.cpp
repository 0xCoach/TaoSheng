/*
 * 线程安全、用完即放的说话人声纹（campplus）NAPI 封装。
 *
 * 为什么自己包一层：sherpa_onnx 上游的 SpeakerEmbeddingExtractor.createStream() 每次创建
 * 原生 OnlineStream，但 JS 侧没有任何 release 接口，只能等 GC finalizer。声纹判别每段会按
 * 3s 窗多次提嵌入（Voiceprint.embed / EnvSoundWorker.embedOne），单流数 MB 原生内存，
 * ArkTS GC 看不到 native heap，长时间录音/睡眠监测不断累积，最终触发系统
 * ResourceLeak:Pss Kill（2026-12-23 01:56 实测 PID 11147 TotalPSS 3.79GB）。
 * 这里直接用 Sherpa C API，每次 compute 都在 finally 中 DestroyEmbedding +
 * DestroyOnlineStream；全局单 extractor 用 mutex 串行，避免 SpeakerWorker 与
 * EnvSoundWorker 各加载一份 28MB 模型。
 */
#include <napi/native_api.h>
#include <hilog/log.h>

#include "sherpa_c_api.h"

#include <cstring>
#include <mutex>
#include <string>
#include <vector>

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_SPK"

std::mutex gMu;
const SherpaOnnxSpeakerEmbeddingExtractor *gExtractor = nullptr;
int32_t gDim = 0;
std::string gModelPath;

std::string GetStrArg(napi_env env, napi_value v)
{
    size_t len = 0;
    if (v == nullptr || napi_get_value_string_utf8(env, v, nullptr, 0, &len) != napi_ok || len == 0) {
        return std::string();
    }
    std::vector<char> buf(len + 1, 0);
    size_t copied = 0;
    if (napi_get_value_string_utf8(env, v, buf.data(), buf.size(), &copied) != napi_ok) {
        return std::string();
    }
    return std::string(buf.data(), copied);
}

int32_t SpeakerInitLocked(const std::string &path)
{
    if (gExtractor != nullptr && gModelPath == path && gDim > 0) {
        return gDim;
    }
    if (gExtractor != nullptr) {
        SherpaOnnxDestroySpeakerEmbeddingExtractor(gExtractor);
        gExtractor = nullptr;
        gDim = 0;
    }
    SherpaOnnxSpeakerEmbeddingExtractorConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.model = path.c_str();
    cfg.num_threads = 1;
    cfg.debug = 0;
    cfg.provider = "cpu";
    gExtractor = SherpaOnnxCreateSpeakerEmbeddingExtractor(&cfg);
    if (gExtractor == nullptr) {
        OH_LOG_INFO(LOG_APP, "[%{public}s] speaker_embed_init_fail path=%{public}s", LOG_TAG, path.c_str());
        return -1;
    }
    gDim = SherpaOnnxSpeakerEmbeddingExtractorDim(gExtractor);
    gModelPath = path;
    OH_LOG_INFO(LOG_APP, "[%{public}s] speaker_embed_ready dim=%{public}d", LOG_TAG, gDim);
    return gDim;
}

napi_value SpeakerInitNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    std::string path = argc >= 1 ? GetStrArg(env, args[0]) : std::string();
    int32_t dim = -1;
    if (!path.empty()) {
        std::lock_guard<std::mutex> lock(gMu);
        dim = SpeakerInitLocked(path);
    }
    napi_value ret = nullptr;
    napi_create_int32(env, dim, &ret);
    return ret;
}

napi_value SpeakerEmbedNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    std::vector<float> out;
    if (argc >= 1 && args[0] != nullptr) {
        napi_typedarray_type type = napi_int8_array;
        size_t length = 0;
        void *data = nullptr;
        napi_value ab = nullptr;
        size_t byteOffset = 0;
        if (napi_get_typedarray_info(env, args[0], &type, &length, &data, &ab, &byteOffset) == napi_ok &&
            type == napi_float32_array && data != nullptr) {
            // 鸿蒙 napi_get_typedarray_info 的 length 在部分版本/机型上是字节数，
            // 读 JS 侧 .length 拿元素个数（与 audio_tagging_fix.cpp 同一坑）。
            napi_value jsLenVal = nullptr;
            uint32_t jsLen = 0;
            if (napi_get_named_property(env, args[0], "length", &jsLenVal) == napi_ok && jsLenVal != nullptr &&
                napi_get_value_uint32(env, jsLenVal, &jsLen) == napi_ok) {
                length = static_cast<size_t>(jsLen);
            } else {
                size_t abBytes = 0;
                void *abData = nullptr;
                if (ab != nullptr && napi_get_arraybuffer_info(env, ab, &abData, &abBytes) == napi_ok &&
                    abBytes > byteOffset) {
                    length = (abBytes - byteOffset) / sizeof(float);
                }
            }
            if (length > 0) {
                std::lock_guard<std::mutex> lock(gMu);
                if (gExtractor != nullptr && gDim > 0) {
                    const SherpaOnnxOnlineStream *stream = SherpaOnnxSpeakerEmbeddingExtractorCreateStream(gExtractor);
                    if (stream != nullptr) {
                        SherpaOnnxOnlineStreamAcceptWaveform(stream, 16000, static_cast<const float *>(data),
                                                             static_cast<int32_t>(length));
                        SherpaOnnxOnlineStreamInputFinished(stream);
                        if (SherpaOnnxSpeakerEmbeddingExtractorIsReady(gExtractor, stream)) {
                            const float *v = SherpaOnnxSpeakerEmbeddingExtractorComputeEmbedding(gExtractor, stream);
                            if (v != nullptr) {
                                out.assign(v, v + gDim);
                                SherpaOnnxSpeakerEmbeddingExtractorDestroyEmbedding(v);
                            }
                        }
                        // 关键：每个流用完立即销毁，不等 JS GC finalizer。
                        SherpaOnnxDestroyOnlineStream(stream);
                    }
                }
            }
        }
    }
    napi_value ab = nullptr;
    void *abData = nullptr;
    size_t bytes = out.size() * sizeof(float);
    if (napi_create_arraybuffer(env, bytes, &abData, &ab) != napi_ok || ab == nullptr) {
        return nullptr;
    }
    if (bytes > 0 && abData != nullptr) {
        memcpy(abData, out.data(), bytes);
    }
    napi_value ta = nullptr;
    napi_create_typedarray(env, napi_float32_array, out.size(), ab, 0, &ta);
    return ta;
}

napi_value SpeakerReleaseNapi(napi_env env, napi_callback_info info)
{
    (void)info;
    std::lock_guard<std::mutex> lock(gMu);
    if (gExtractor != nullptr) {
        SherpaOnnxDestroySpeakerEmbeddingExtractor(gExtractor);
        gExtractor = nullptr;
    }
    gDim = 0;
    gModelPath.clear();
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

}  // namespace

extern "C" void RegisterTaoSpeakerEmbed(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"speakerEmbedInit", nullptr, SpeakerInitNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"speakerEmbedSamples", nullptr, SpeakerEmbedNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"speakerEmbedRelease", nullptr, SpeakerReleaseNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}