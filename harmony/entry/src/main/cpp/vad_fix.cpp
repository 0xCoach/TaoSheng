/*
 * 显式生命周期、用完即放的 VAD（Silero）NAPI 封装。
 *
 * 为什么自己包一层：sherpa_onnx 上游 `new Vad(..., 60, mgr)` 在 ArkTS 里没有 destroy 接口，
 * 内部 60 秒 ring buffer 约 3.84MB 原生内存只能等 JS GC finalizer；睡眠监测、环境声分析反复
 * 创建/喂帧后 native heap 持续上涨（2026-12-23 白天实测睡眠监测期间约 +2MB/s），最终触发
 * 系统 ResourceLeak:Pss Kill。这里直接用 Sherpa C API，create/destroy 与 front 返回的
 * SpeechSegment 都由调用方显式释放（VadNative.release()）。
 */
#include <napi/native_api.h>
#include <hilog/log.h>

#include "sherpa_c_api.h"

#include <cstring>
#include <string>
#include <vector>

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_VAD"

struct VadHandle {
    const SherpaOnnxVoiceActivityDetector *vad;
    explicit VadHandle(const SherpaOnnxVoiceActivityDetector *p) : vad(p) {}
};

void FinalizeVad(napi_env env, void *data, void *hint)
{
    (void)env;
    (void)hint;
    auto *h = static_cast<VadHandle *>(data);
    if (h != nullptr) {
        if (h->vad != nullptr) {
            SherpaOnnxDestroyVoiceActivityDetector(h->vad);
            h->vad = nullptr;
        }
        delete h;
    }
}

VadHandle *UnwrapVad(napi_env env, napi_value v)
{
    if (v == nullptr) {
        return nullptr;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, v, &t) != napi_ok || t != napi_external) {
        return nullptr;
    }
    void *data = nullptr;
    if (napi_get_value_external(env, v, &data) != napi_ok) {
        return nullptr;
    }
    return static_cast<VadHandle *>(data);
}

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

bool GetFloat32Array(napi_env env, napi_value v, const float **dataOut, size_t *lenOut)
{
    if (v == nullptr) {
        return false;
    }
    napi_typedarray_type type = napi_int8_array;
    size_t length = 0;
    void *data = nullptr;
    napi_value ab = nullptr;
    size_t byteOffset = 0;
    if (napi_get_typedarray_info(env, v, &type, &length, &data, &ab, &byteOffset) != napi_ok ||
        type != napi_float32_array || data == nullptr) {
        return false;
    }
    // 鸿蒙 napi_get_typedarray_info 的 length 可能是字节数，统一读 JS 侧 .length。
    napi_value jsLenVal = nullptr;
    uint32_t jsLen = 0;
    if (napi_get_named_property(env, v, "length", &jsLenVal) == napi_ok && jsLenVal != nullptr &&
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
    *dataOut = static_cast<const float *>(data);
    *lenOut = length;
    return true;
}

napi_value VadCreateNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 6;
    napi_value args[6] = {nullptr, nullptr, nullptr, nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 6) {
        napi_throw_error(env, "E_ARGS", "vadCreate expects (modelPath, threshold, minSpeech, minSilence, windowSize, bufSec)");
        return nullptr;
    }
    std::string modelPath = GetStrArg(env, args[0]);
    double threshold = 0.5;
    double minSpeech = 0.25;
    double minSilence = 0.5;
    int32_t windowSize = 512;
    double bufSec = 60.0;
    napi_get_value_double(env, args[1], &threshold);
    napi_get_value_double(env, args[2], &minSpeech);
    napi_get_value_double(env, args[3], &minSilence);
    napi_get_value_int32(env, args[4], &windowSize);
    napi_get_value_double(env, args[5], &bufSec);
    if (modelPath.empty() || windowSize <= 0 || bufSec <= 0.0) {
        napi_throw_error(env, "E_ARGS", "invalid VAD config");
        return nullptr;
    }
    SherpaOnnxVadModelConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.silero_vad.model = modelPath.c_str();
    cfg.silero_vad.threshold = static_cast<float>(threshold);
    cfg.silero_vad.min_speech_duration = static_cast<float>(minSpeech);
    cfg.silero_vad.min_silence_duration = static_cast<float>(minSilence);
    cfg.silero_vad.window_size = windowSize;
    cfg.silero_vad.max_speech_duration = 20.0f;
    cfg.sample_rate = 16000;
    cfg.num_threads = 1;
    cfg.provider = "cpu";
    cfg.debug = 0;
    const SherpaOnnxVoiceActivityDetector *vad =
        SherpaOnnxCreateVoiceActivityDetector(&cfg, static_cast<float>(bufSec));
    if (vad == nullptr) {
        OH_LOG_INFO(LOG_APP, "[%{public}s] vad_create_fail path=%{public}s", LOG_TAG, modelPath.c_str());
        napi_throw_error(env, "E_VAD", "SherpaOnnxCreateVoiceActivityDetector failed");
        return nullptr;
    }
    auto *handle = new VadHandle(vad);
    napi_value out = nullptr;
    napi_create_external(env, handle, FinalizeVad, nullptr, &out);
    return out;
}

napi_value VadAcceptNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    if (argc < 2) {
        return undef;
    }
    VadHandle *h = UnwrapVad(env, args[0]);
    const float *data = nullptr;
    size_t n = 0;
    if (h != nullptr && h->vad != nullptr && GetFloat32Array(env, args[1], &data, &n) && n > 0) {
        SherpaOnnxVoiceActivityDetectorAcceptWaveform(h->vad, data, static_cast<int32_t>(n));
    }
    return undef;
}

napi_value VadEmptyNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    VadHandle *h = argc >= 1 ? UnwrapVad(env, args[0]) : nullptr;
    bool empty = true;
    if (h != nullptr && h->vad != nullptr) {
        empty = SherpaOnnxVoiceActivityDetectorEmpty(h->vad) != 0;
    }
    napi_value ret = nullptr;
    napi_get_boolean(env, empty, &ret);
    return ret;
}

napi_value VadFrontNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    VadHandle *h = argc >= 1 ? UnwrapVad(env, args[0]) : nullptr;
    if (h == nullptr || h->vad == nullptr) {
        return undef;
    }
    const SherpaOnnxSpeechSegment *seg = SherpaOnnxVoiceActivityDetectorFront(h->vad);
    if (seg == nullptr) {
        return undef;
    }
    int32_t n = seg->n > 0 ? seg->n : 0;
    napi_value obj = nullptr;
    napi_create_object(env, &obj);
    napi_value startVal = nullptr;
    napi_create_double(env, static_cast<double>(seg->start), &startVal);
    napi_set_named_property(env, obj, "start", startVal);
    napi_value ab = nullptr;
    void *abData = nullptr;
    size_t bytes = static_cast<size_t>(n) * sizeof(float);
    napi_create_arraybuffer(env, bytes, &abData, &ab);
    if (bytes > 0 && abData != nullptr && seg->samples != nullptr) {
        memcpy(abData, seg->samples, bytes);
    }
    napi_value ta = nullptr;
    napi_create_typedarray(env, napi_float32_array, static_cast<size_t>(n), ab, 0, &ta);
    napi_set_named_property(env, obj, "samples", ta);
    // 关键：原生段拷贝成 JS 数组后立即销毁，不等 GC finalizer。
    SherpaOnnxDestroySpeechSegment(seg);
    return obj;
}

napi_value VadPopNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    VadHandle *h = argc >= 1 ? UnwrapVad(env, args[0]) : nullptr;
    if (h != nullptr && h->vad != nullptr) {
        SherpaOnnxVoiceActivityDetectorPop(h->vad);
    }
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

napi_value VadFlushNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    VadHandle *h = argc >= 1 ? UnwrapVad(env, args[0]) : nullptr;
    if (h != nullptr && h->vad != nullptr) {
        SherpaOnnxVoiceActivityDetectorFlush(h->vad);
    }
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

napi_value VadDestroyNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    VadHandle *h = argc >= 1 ? UnwrapVad(env, args[0]) : nullptr;
    if (h != nullptr && h->vad != nullptr) {
        SherpaOnnxDestroyVoiceActivityDetector(h->vad);
        h->vad = nullptr;
    }
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

}  // namespace

extern "C" void RegisterTaoVad(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"vadCreate", nullptr, VadCreateNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadAccept", nullptr, VadAcceptNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadEmpty", nullptr, VadEmptyNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadFront", nullptr, VadFrontNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadPop", nullptr, VadPopNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadFlush", nullptr, VadFlushNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"vadDestroy", nullptr, VadDestroyNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}