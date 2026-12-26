/*
 * 线程安全、用完即放的离线说话人分人（pyannote segmentation + campplus 聚类）NAPI 封装。
 *
 * 为什么自己包一层：sherpa_onnx 上游 OfflineSpeakerDiarization.processAsync 每次调用后
 * 原生结果/内部缓冲要等 JS GC finalizer 才释放，ArkTS GC 看不到 native heap；实测每段
 * 20s 音频分人后 native heap 增加约 30~50MB，长时间录音/睡眠监测会累积到 1GB+，
 * 被系统 NativeLeakDetector 以 ResourceLeak:Pss Kill 强杀（2026-12-23）。
 * 这里走 Sherpa C API，同步 process 在 SpeakerWorker 线程执行（不占主线程），
 * 拿到段后立即 DestroySegment + DestroyResult，原生内存零累积。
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
#define LOG_TAG "TAOSHENG_DIAR"

std::mutex gDiarMu;
const SherpaOnnxOfflineSpeakerDiarization *gDiar = nullptr;
int32_t gDiarRate = 0;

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

int32_t DiarInitLocked(const std::string &segPath, const std::string &embPath, int32_t threads)
{
    if (gDiar != nullptr && gDiarRate > 0) {
        return gDiarRate;
    }
    SherpaOnnxOfflineSpeakerDiarizationConfig cfg;
    memset(&cfg, 0, sizeof(cfg));
    cfg.segmentation.pyannote.model = segPath.c_str();
    cfg.segmentation.num_threads = threads > 0 ? threads : 2;
    cfg.segmentation.debug = 0;
    cfg.segmentation.provider = "cpu";
    cfg.embedding.model = embPath.c_str();
    cfg.embedding.num_threads = threads > 0 ? threads : 2;
    cfg.embedding.debug = 0;
    cfg.embedding.provider = "cpu";
    cfg.clustering.num_clusters = -1;
    cfg.clustering.threshold = 0.7f;
    cfg.min_duration_on = 0.3f;
    cfg.min_duration_off = 0.3f;
    gDiar = SherpaOnnxCreateOfflineSpeakerDiarization(&cfg);
    if (gDiar == nullptr) {
        OH_LOG_INFO(LOG_APP, "[%{public}s] diar_init_fail seg=%{public}s emb=%{public}s", LOG_TAG, segPath.c_str(),
                    embPath.c_str());
        return -1;
    }
    gDiarRate = SherpaOnnxOfflineSpeakerDiarizationGetSampleRate(gDiar);
    OH_LOG_INFO(LOG_APP, "[%{public}s] diar_native_ready rate=%{public}d", LOG_TAG, gDiarRate);
    return gDiarRate;
}

napi_value DiarInitNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 3;
    napi_value args[3] = {nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    int32_t rate = -1;
    if (argc >= 2) {
        std::string segPath = GetStrArg(env, args[0]);
        std::string embPath = GetStrArg(env, args[1]);
        int32_t threads = 2;
        if (argc >= 3) {
            napi_get_value_int32(env, args[2], &threads);
        }
        if (!segPath.empty() && !embPath.empty()) {
            std::lock_guard<std::mutex> lock(gDiarMu);
            rate = DiarInitLocked(segPath, embPath, threads);
        }
    }
    napi_value ret = nullptr;
    napi_create_int32(env, rate, &ret);
    return ret;
}

napi_value DiarProcessNapi(napi_env env, napi_callback_info info)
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
            // 鸿蒙 napi_get_typedarray_info 的 length 可能是字节数，统一读 JS 侧 .length。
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
                std::lock_guard<std::mutex> lock(gDiarMu);
                if (gDiar != nullptr) {
                    const SherpaOnnxOfflineSpeakerDiarizationResult *r =
                        SherpaOnnxOfflineSpeakerDiarizationProcess(gDiar, static_cast<const float *>(data),
                                                                   static_cast<int32_t>(length));
                    if (r != nullptr) {
                        int32_t n = SherpaOnnxOfflineSpeakerDiarizationResultGetNumSegments(r);
                        if (n > 0) {
                            const SherpaOnnxOfflineSpeakerDiarizationSegment *segs =
                                SherpaOnnxOfflineSpeakerDiarizationResultSortByStartTime(r);
                            if (segs != nullptr) {
                                out.reserve(static_cast<size_t>(n) * 3);
                                for (int32_t i = 0; i < n; i++) {
                                    out.push_back(segs[i].start);
                                    out.push_back(segs[i].end);
                                    out.push_back(static_cast<float>(segs[i].speaker));
                                }
                                SherpaOnnxOfflineSpeakerDiarizationDestroySegment(segs);
                            }
                        }
                        // 关键：结果立即销毁，不等 JS GC finalizer。
                        SherpaOnnxOfflineSpeakerDiarizationDestroyResult(r);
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

napi_value DiarReleaseNapi(napi_env env, napi_callback_info info)
{
    (void)info;
    std::lock_guard<std::mutex> lock(gDiarMu);
    if (gDiar != nullptr) {
        SherpaOnnxDestroyOfflineSpeakerDiarization(gDiar);
        gDiar = nullptr;
    }
    gDiarRate = 0;
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

}  // namespace

extern "C" void RegisterTaoDiarize(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"diarizeInit", nullptr, DiarInitNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"diarizeProcess", nullptr, DiarProcessNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"diarizeRelease", nullptr, DiarReleaseNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}