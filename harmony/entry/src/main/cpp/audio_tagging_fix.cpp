/*
 * 线程/生命周期可控的 AudioTagging NAPI 封装。
 *
 * 为什么自己包一层：上游 sherpa_onnx 包的 audioTaggingCreateOfflineStream 返回
 * Napi::External，只在 JS GC 时由 finalizer 释放。睡眠监测每 2 秒建一个流，
 * 单流约 1~3MB 原生内存，ArkTS GC 看不到这笔外部内存，几十秒就攒出 1GB+，
 * 被系统 NativeLeakDetector 以 ResourceLeak:Pss Kill 强杀（2026-12-23 01:56 实锤）。
 * 这里改为显式 audioTaggingDestroyOfflineStream()，并在 finally 中立即释放。
 */
#include <napi/native_api.h>
#include <hilog/log.h>

#include "sherpa_c_api.h"

#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_TAG"

struct TaggerHandle {
    const SherpaOnnxAudioTagging *tagger;
    explicit TaggerHandle(const SherpaOnnxAudioTagging *p) : tagger(p) {}
};

struct TagStreamHandle {
    const SherpaOnnxOfflineStream *stream;
    explicit TagStreamHandle(const SherpaOnnxOfflineStream *p) : stream(p) {}
};

void FinalizeTagger(napi_env env, void *data, void *hint)
{
    (void)env;
    (void)hint;
    auto *h = static_cast<TaggerHandle *>(data);
    if (h != nullptr) {
        if (h->tagger != nullptr) {
            SherpaOnnxDestroyAudioTagging(h->tagger);
            h->tagger = nullptr;
        }
        delete h;
    }
}

void FinalizeStream(napi_env env, void *data, void *hint)
{
    (void)env;
    (void)hint;
    auto *h = static_cast<TagStreamHandle *>(data);
    if (h != nullptr) {
        if (h->stream != nullptr) {
            SherpaOnnxDestroyOfflineStream(h->stream);
            h->stream = nullptr;
        }
        delete h;
    }
}

bool GetObjectProp(napi_env env, napi_value obj, const char *key, napi_value *out)
{
    if (obj == nullptr || out == nullptr) {
        return false;
    }
    bool has = false;
    if (napi_has_named_property(env, obj, key, &has) != napi_ok || !has) {
        return false;
    }
    napi_value val = nullptr;
    if (napi_get_named_property(env, obj, key, &val) != napi_ok || val == nullptr) {
        return false;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, val, &t) != napi_ok || t != napi_object) {
        return false;
    }
    *out = val;
    return true;
}

std::string GetStringProp(napi_env env, napi_value obj, const char *key, bool *found)
{
    if (found != nullptr) {
        *found = false;
    }
    if (obj == nullptr) {
        return "";
    }
    bool has = false;
    if (napi_has_named_property(env, obj, key, &has) != napi_ok || !has) {
        return "";
    }
    napi_value val = nullptr;
    if (napi_get_named_property(env, obj, key, &val) != napi_ok || val == nullptr) {
        return "";
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, val, &t) != napi_ok || t != napi_string) {
        return "";
    }
    size_t len = 0;
    if (napi_get_value_string_utf8(env, val, nullptr, 0, &len) != napi_ok) {
        return "";
    }
    std::vector<char> buf(len + 1, '\0');
    size_t copied = 0;
    if (napi_get_value_string_utf8(env, val, buf.data(), buf.size(), &copied) != napi_ok) {
        return "";
    }
    if (found != nullptr) {
        *found = true;
    }
    return std::string(buf.data(), copied);
}

int32_t GetInt32Prop(napi_env env, napi_value obj, const char *key, int32_t def)
{
    if (obj == nullptr) {
        return def;
    }
    bool has = false;
    if (napi_has_named_property(env, obj, key, &has) != napi_ok || !has) {
        return def;
    }
    napi_value val = nullptr;
    if (napi_get_named_property(env, obj, key, &val) != napi_ok || val == nullptr) {
        return def;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, val, &t) != napi_ok || t != napi_number) {
        return def;
    }
    int32_t out = def;
    if (napi_get_value_int32(env, val, &out) != napi_ok) {
        return def;
    }
    return out;
}

int32_t GetBoolOrIntProp(napi_env env, napi_value obj, const char *key, int32_t def)
{
    if (obj == nullptr) {
        return def;
    }
    bool has = false;
    if (napi_has_named_property(env, obj, key, &has) != napi_ok || !has) {
        return def;
    }
    napi_value val = nullptr;
    if (napi_get_named_property(env, obj, key, &val) != napi_ok || val == nullptr) {
        return def;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, val, &t) != napi_ok) {
        return def;
    }
    if (t == napi_boolean) {
        bool b = false;
        if (napi_get_value_bool(env, val, &b) == napi_ok) {
            return b ? 1 : 0;
        }
    } else if (t == napi_number) {
        int32_t n = def;
        if (napi_get_value_int32(env, val, &n) == napi_ok) {
            return n;
        }
    }
    return def;
}

char *DupStr(const std::string &s)
{
    char *p = static_cast<char *>(std::malloc(s.size() + 1));
    if (p != nullptr) {
        std::memcpy(p, s.c_str(), s.size() + 1);
    }
    return p;
}

void FreeIfSet(const char **p)
{
    if (p != nullptr && *p != nullptr) {
        std::free(const_cast<char *>(*p));
        *p = nullptr;
    }
}

TaggerHandle *UnwrapTagger(napi_env env, napi_value value)
{
    if (value == nullptr) {
        return nullptr;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, value, &t) != napi_ok || t != napi_external) {
        return nullptr;
    }
    void *data = nullptr;
    if (napi_get_value_external(env, value, &data) != napi_ok) {
        return nullptr;
    }
    return static_cast<TaggerHandle *>(data);
}

TagStreamHandle *UnwrapStream(napi_env env, napi_value value)
{
    if (value == nullptr) {
        return nullptr;
    }
    napi_valuetype t = napi_undefined;
    if (napi_typeof(env, value, &t) != napi_ok || t != napi_external) {
        return nullptr;
    }
    void *data = nullptr;
    if (napi_get_value_external(env, value, &data) != napi_ok) {
        return nullptr;
    }
    return static_cast<TagStreamHandle *>(data);
}

napi_value CreateAudioTaggingNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 1) {
        napi_throw_error(env, "E_ARGS", "createAudioTagging expects a config object");
        return nullptr;
    }
    napi_valuetype argType = napi_undefined;
    napi_typeof(env, args[0], &argType);
    if (argType != napi_object) {
        napi_throw_error(env, "E_ARGS", "createAudioTagging config must be an object");
        return nullptr;
    }

    napi_value modelObj = nullptr;
    napi_value zipObj = nullptr;
    if (GetObjectProp(env, args[0], "model", &modelObj)) {
        GetObjectProp(env, modelObj, "zipformer", &zipObj);
    }

    bool hasZipModel = false;
    std::string zipModel = GetStringProp(env, zipObj, "model", &hasZipModel);
    bool hasCed = false;
    std::string ced = GetStringProp(env, modelObj, "ced", &hasCed);
    bool hasProvider = false;
    std::string provider = GetStringProp(env, modelObj, "provider", &hasProvider);
    bool hasLabels = false;
    std::string labels = GetStringProp(env, args[0], "labels", &hasLabels);

    SherpaOnnxAudioTaggingConfig c;
    std::memset(&c, 0, sizeof(c));
    if (hasZipModel) {
        c.model.zipformer.model = DupStr(zipModel);
    }
    if (hasCed) {
        c.model.ced = DupStr(ced);
    }
    c.model.num_threads = GetInt32Prop(env, modelObj, "numThreads", 0);
    c.model.debug = GetBoolOrIntProp(env, modelObj, "debug", 0);
    if (hasProvider) {
        c.model.provider = DupStr(provider);
    }
    if (hasLabels) {
        c.labels = DupStr(labels);
    }
    c.top_k = GetInt32Prop(env, args[0], "topK", 5);

    const SherpaOnnxAudioTagging *at = SherpaOnnxCreateAudioTagging(&c);
    FreeIfSet(&c.model.zipformer.model);
    FreeIfSet(&c.model.ced);
    FreeIfSet(&c.model.provider);
    FreeIfSet(&c.labels);

    if (at == nullptr) {
        napi_throw_error(env, "E_TAGGER", "SherpaOnnxCreateAudioTagging failed");
        return nullptr;
    }
    auto *handle = new TaggerHandle(at);
    napi_value ext = nullptr;
    napi_status st = napi_create_external(env, handle, FinalizeTagger, nullptr, &ext);
    if (st != napi_ok) {
        delete handle;
        napi_throw_error(env, "E_NAPI", "napi_create_external failed");
        return nullptr;
    }
    return ext;
}

napi_value AudioTaggingCreateOfflineStreamNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 1) {
        napi_throw_error(env, "E_ARGS", "audioTaggingCreateOfflineStream expects a tagger");
        return nullptr;
    }
    TaggerHandle *tagger = UnwrapTagger(env, args[0]);
    if (tagger == nullptr || tagger->tagger == nullptr) {
        napi_throw_error(env, "E_TAGGER", "invalid tagger handle");
        return nullptr;
    }
    const SherpaOnnxOfflineStream *stream = SherpaOnnxAudioTaggingCreateOfflineStream(tagger->tagger);
    if (stream == nullptr) {
        napi_throw_error(env, "E_STREAM", "SherpaOnnxAudioTaggingCreateOfflineStream failed");
        return nullptr;
    }
    auto *handle = new TagStreamHandle(stream);
    napi_value ext = nullptr;
    napi_status st = napi_create_external(env, handle, FinalizeStream, nullptr, &ext);
    if (st != napi_ok) {
        delete handle;
        napi_throw_error(env, "E_NAPI", "napi_create_external failed");
        return nullptr;
    }
    return ext;
}

napi_value AudioTaggingAcceptWaveformNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 2) {
        napi_throw_error(env, "E_ARGS", "audioTaggingAcceptWaveform expects (stream, audio)");
        return nullptr;
    }
    TagStreamHandle *stream = UnwrapStream(env, args[0]);
    if (stream == nullptr || stream->stream == nullptr) {
        napi_throw_error(env, "E_STREAM", "invalid stream handle");
        return nullptr;
    }
    napi_valuetype audioType = napi_undefined;
    napi_typeof(env, args[1], &audioType);
    if (audioType != napi_object) {
        napi_throw_error(env, "E_ARGS", "audio must be an object {samples, sampleRate}");
        return nullptr;
    }
    napi_value samplesVal = nullptr;
    if (napi_get_named_property(env, args[1], "samples", &samplesVal) != napi_ok || samplesVal == nullptr) {
        napi_throw_error(env, "E_ARGS", "audio.samples is required");
        return nullptr;
    }
    napi_typedarray_type taType = napi_int8_array;
    size_t length = 0;
    void *data = nullptr;
    napi_value arraybuffer = nullptr;
    size_t byteOffset = 0;
    if (napi_get_typedarray_info(env, samplesVal, &taType, &length, &data, &arraybuffer, &byteOffset) != napi_ok ||
        taType != napi_float32_array) {
        napi_throw_error(env, "E_ARGS", "audio.samples must be a Float32Array");
        return nullptr;
    }
    // 鸿蒙 ArkTS 的 napi_get_typedarray_info 返回的 length 在部分版本上是字节数，
    // 而 C API 要的是 float 元素个数（2026-12-23 实测 32000 点被当成 128000 点，
    // Sherpa 拷贝输入时越过 Float32Array 末尾触发 SIGSEGV）。直接读 JS 侧 length 最稳。
    napi_value jsLenVal = nullptr;
    uint32_t jsLen = 0;
    if (napi_get_named_property(env, samplesVal, "length", &jsLenVal) == napi_ok && jsLenVal != nullptr &&
        napi_get_value_uint32(env, jsLenVal, &jsLen) == napi_ok) {
        length = static_cast<size_t>(jsLen);
    } else if (length > 0 && data != nullptr) {
        // 极端兜底：读不到 JS length 时按 NAPI 文档口径；若长度明显超过 ArrayBuffer 字节数则按字节换算。
        size_t abBytes = 0;
        void *abData = nullptr;
        if (arraybuffer != nullptr &&
            napi_get_arraybuffer_info(env, arraybuffer, &abData, &abBytes) == napi_ok &&
            abBytes > byteOffset && length * sizeof(float) > abBytes - byteOffset) {
            length = (abBytes - byteOffset) / sizeof(float);
        }
    }
    napi_value srVal = nullptr;
    if (napi_get_named_property(env, args[1], "sampleRate", &srVal) != napi_ok || srVal == nullptr) {
        napi_throw_error(env, "E_ARGS", "audio.sampleRate is required");
        return nullptr;
    }
    double sr = 16000.0;
    if (napi_get_value_double(env, srVal, &sr) != napi_ok || sr <= 0) {
        napi_throw_error(env, "E_ARGS", "audio.sampleRate must be a positive number");
        return nullptr;
    }
    SherpaOnnxAcceptWaveformOffline(stream->stream, static_cast<int32_t>(sr),
                                    static_cast<const float *>(data), static_cast<int32_t>(length));
    napi_value undefined = nullptr;
    napi_get_undefined(env, &undefined);
    return undefined;
}

napi_value AudioTaggingComputeNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 3;
    napi_value args[3] = {nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 3) {
        napi_throw_error(env, "E_ARGS", "audioTaggingCompute expects (tagger, stream, topK)");
        return nullptr;
    }
    TaggerHandle *tagger = UnwrapTagger(env, args[0]);
    TagStreamHandle *stream = UnwrapStream(env, args[1]);
    if (tagger == nullptr || tagger->tagger == nullptr) {
        napi_throw_error(env, "E_TAGGER", "invalid tagger handle");
        return nullptr;
    }
    if (stream == nullptr || stream->stream == nullptr) {
        napi_throw_error(env, "E_STREAM", "invalid stream handle");
        return nullptr;
    }
    int32_t topK = 5;
    if (napi_get_value_int32(env, args[2], &topK) != napi_ok) {
        napi_throw_error(env, "E_ARGS", "topK must be an integer");
        return nullptr;
    }
    const SherpaOnnxAudioEvent *const *events =
        SherpaOnnxAudioTaggingCompute(tagger->tagger, stream->stream, topK);
    if (events == nullptr) {
        napi_throw_error(env, "E_COMPUTE", "SherpaOnnxAudioTaggingCompute failed");
        return nullptr;
    }
    int32_t count = 0;
    for (const SherpaOnnxAudioEvent *const *p = events; *p != nullptr; ++p) {
        ++count;
    }
    napi_value arr = nullptr;
    napi_create_array_with_length(env, static_cast<size_t>(count), &arr);
    for (int32_t i = 0; i < count; ++i) {
        napi_value obj = nullptr;
        napi_create_object(env, &obj);
        napi_value name = nullptr;
        napi_value index = nullptr;
        napi_value prob = nullptr;
        napi_create_string_utf8(env, events[i]->name == nullptr ? "" : events[i]->name, NAPI_AUTO_LENGTH, &name);
        napi_create_int32(env, events[i]->index, &index);
        napi_create_double(env, static_cast<double>(events[i]->prob), &prob);
        napi_set_named_property(env, obj, "name", name);
        napi_set_named_property(env, obj, "index", index);
        napi_set_named_property(env, obj, "prob", prob);
        napi_set_element(env, arr, static_cast<uint32_t>(i), obj);
    }
    SherpaOnnxAudioTaggingFreeResults(events);
    return arr;
}

napi_value AudioTaggingDestroyOfflineStreamNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc >= 1) {
        TagStreamHandle *stream = UnwrapStream(env, args[0]);
        if (stream != nullptr && stream->stream != nullptr) {
            SherpaOnnxDestroyOfflineStream(stream->stream);
            stream->stream = nullptr;
        }
    }
    napi_value undefined = nullptr;
    napi_get_undefined(env, &undefined);
    return undefined;
}

napi_value AudioTaggingDestroyTaggerNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc >= 1) {
        TaggerHandle *tagger = UnwrapTagger(env, args[0]);
        if (tagger != nullptr && tagger->tagger != nullptr) {
            SherpaOnnxDestroyAudioTagging(tagger->tagger);
            tagger->tagger = nullptr;
        }
    }
    napi_value undefined = nullptr;
    napi_get_undefined(env, &undefined);
    return undefined;
}

} // namespace

extern "C" void RegisterTaoAudioTagging(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"createAudioTagging", nullptr, CreateAudioTaggingNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"audioTaggingCreateOfflineStream", nullptr, AudioTaggingCreateOfflineStreamNapi, nullptr, nullptr, nullptr,
         napi_default, nullptr},
        {"audioTaggingAcceptWaveform", nullptr, AudioTaggingAcceptWaveformNapi, nullptr, nullptr, nullptr,
         napi_default, nullptr},
        {"audioTaggingCompute", nullptr, AudioTaggingComputeNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"audioTaggingDestroyOfflineStream", nullptr, AudioTaggingDestroyOfflineStreamNapi, nullptr, nullptr,
         nullptr, napi_default, nullptr},
        {"audioTaggingDestroyTagger", nullptr, AudioTaggingDestroyTaggerNapi, nullptr, nullptr, nullptr,
         napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}