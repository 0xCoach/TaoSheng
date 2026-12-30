// Single-threaded CPU encoder. No dynamic providers, inference queues or audio ownership.
#include <jni.h>
#define ORT_API_MANUAL_INIT
#include <onnxruntime_cxx_api.h>
#include "bridge.h"
#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>
#include <memory>
#include <stdexcept>

namespace {
constexpr int kHeader = 18;
constexpr int kFrames = 300;
constexpr int kModelBytes = 1889775;
constexpr const char* kInput = "logmel";
constexpr const char* kNames[] = {"scores", "adjusted", "projection", "ambience"};
constexpr int kSizes[] = {36, 4, 16, 7};
static_assert(TS_ROW == 36 + 4 + 16 + 7 && TS_MAX_ROWS == 6 && TS_WINDOW == 48000);

void require(bool condition) {
    if (!condition) throw std::runtime_error("invalid Tiny result");
}

void fail(JNIEnv* env, const char* reason) {
    if (env->ExceptionCheck()) return;
    auto type = env->FindClass("java/lang/IllegalStateException");
    if (type) env->ThrowNew(type, reason);
}

void initializeOrt() {
    static const bool ready = [] {
        const auto* base = OrtGetApiBase();
        const auto* api = base ? base->GetApi(ORT_API_VERSION) : nullptr;
        if (!api) return false;
        Ort::InitApi(api);
        return true;
    }();
    require(ready);
}

Ort::SessionOptions options() {
    Ort::SessionOptions opts;
    opts.SetExecutionMode(ORT_SEQUENTIAL);
    opts.SetIntraOpNumThreads(1).SetInterOpNumThreads(1);
    opts.DisableMemPattern();
    opts.AddConfigEntry("session.intra_op.allow_spinning", "0");
    opts.AddConfigEntry("session.inter_op.allow_spinning", "0");
    return opts;
}

class Engine {
    Ort::Env env{ORT_LOGGING_LEVEL_ERROR, "taosheng-tiny"};
    Ort::Session model;
    std::unique_ptr<void, decltype(&ts_destroy)> front{ts_open(), ts_destroy};
    Ort::MemoryInfo cpu = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    float mel[128 * kFrames];
    float output[TS_ROW];
    Ort::Value full = input(kFrames);
    Ort::Value outputs[4] = {nullptr, nullptr, nullptr, nullptr};

    Ort::Value input(int frames) {
        const int64_t shape[] = {1, 1, 128, frames};
        return Ort::Value::CreateTensor<float>(cpu, mel, 128 * frames, shape, 4);
    }

    void encode(const int16_t* pcm, int count, float* dst) {
        if (std::all_of(pcm + 1, pcm + count, [pcm](int16_t v) { return v == *pcm; })) {
            std::fill_n(dst, TS_ROW, 0.f);
            return;
        }
        const int frames = ts_mel(front.get(), pcm, count, mel, std::size(mel));
        require(frames == (std::max(count, 16000) + 159) / 160);
        // Only descriptors are reused. A short final window always uses its true mel length.
        Ort::Value tail = frames == kFrames ? Ort::Value(nullptr) : input(frames);
        auto& tensor = frames == kFrames ? full : tail;
        model.Run(Ort::RunOptions{nullptr}, &kInput, &tensor, 1, kNames, outputs, 4);
        for (int i = 0; i < TS_ROW; ++i) {
            const float v = output[i];
            require(std::isfinite(v));
            if (i >= 40 && i < 56) {
                require(std::abs(v) <= 1.e6f);
                dst[i] = v;
            } else {
                require(v >= -1.e-6f && v <= 1.000001f);
                dst[i] = std::clamp(v, 0.f, 1.f);
            }
        }
    }

public:
    explicit Engine(const void* data) : model(env, data, kModelBytes, options()) {
        require(front != nullptr && model.GetInputCount() == 1 && model.GetOutputCount() == 4);
        Ort::AllocatorWithDefaultOptions alloc;
        require(std::strcmp(kInput, model.GetInputNameAllocated(0, alloc).get()) == 0);
        auto inType = model.GetInputTypeInfo(0);
        auto spec = inType.GetTensorTypeAndShapeInfo();
        require(spec.GetElementType() == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT &&
                spec.GetShape() == std::vector<int64_t>({1, 1, 128, -1}));
        int pos = 0;
        for (size_t i = 0; i < std::size(kNames); ++i) {
            require(std::strcmp(kNames[i], model.GetOutputNameAllocated(i, alloc).get()) == 0);
            auto outType = model.GetOutputTypeInfo(i);
            auto info = outType.GetTensorTypeAndShapeInfo();
            const int64_t shape[] = {1, kSizes[i]};
            require(info.GetElementType() == ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT &&
                    info.GetShape() == std::vector<int64_t>({1, kSizes[i]}));
            outputs[i] = Ort::Value::CreateTensor<float>(cpu, output + pos, kSizes[i], shape, 2);
            pos += kSizes[i];
        }
    }

    int run(const int16_t* data, int count, bool inspect, float* result) {
        float* scores = result + kHeader;
        const int rows = (count + TS_WINDOW - 1) / TS_WINDOW;
        for (int i = 0; i < rows; ++i) {
            const int offset = i * TS_WINDOW;
            encode(data + offset, std::min<int>(count - offset, TS_WINDOW), scores + i * TS_ROW);
        }
        ts_report r{};
        ts_review d{-1, -1, -1};
        const int length = rows * TS_ROW;
        const int ok = inspect
            ? ts_inspect(front.get(), data, count, scores, length, &r, sizeof r, &d, sizeof d)
            : ts_labels(count, scores, length, &r, sizeof r);
        require(ok == 1 && r.abi == 1 && r.valid_samples == static_cast<unsigned>(count) &&
                r.rows == static_cast<unsigned>(rows) && r.child_cue <= 1 && r.reviewed <= 1);
        const int coverage = inspect && count >= 2 * TS_WINDOW ? count / TS_WINDOW * TS_WINDOW : 0;
        require(r.media_samples == static_cast<unsigned>(coverage) &&
                (coverage ? r.media == 0 || r.media == 1 : r.media == -1));
        require(d.focus_sample >= -1 && d.focus_sample < count && d.soft_sample >= -1 && d.soft_sample < count &&
                d.supported_media >= -1 && d.supported_media <= 1);
        if (r.media == 1 && count == TS_MAX_BLOCK) {
            require((r.interruption == 0 && r.check_row == -1 && d.focus_sample == -1) ||
                    (r.interruption == 1 && d.focus_sample >= 0 && r.check_row == d.focus_sample / TS_WINDOW));
        } else {
            require(r.interruption == -1 && r.check_row == -1 && d.focus_sample == -1 && d.soft_sample == -1);
        }
        // Integers are converted numerically, never reinterpreted as floating point.
        result[0] = r.abi; result[1] = r.valid_samples; result[2] = r.rows; result[3] = r.media_samples;
        result[4] = r.child_cue; result[5] = r.reviewed; result[6] = r.media;
        result[7] = r.interruption; result[8] = r.check_row;
        for (int i = 0; i < TS_MAX_ROWS; ++i) {
            require(r.labels[i] < (1u << 14) && (i < rows || r.labels[i] == 0));
            result[9 + i] = r.labels[i];
        }
        result[15] = d.focus_sample; result[16] = d.supported_media; result[17] = d.soft_sample;
        return kHeader + length;
    }
};
} // namespace

extern "C" JNIEXPORT jstring JNICALL
Java_app_resound_envsound_TinyEngine_modelDigest(JNIEnv* env, jobject) {
    return env->NewStringUTF(ts_expected_onnx_sha256());
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_resound_envsound_TinyEngine_openNative(JNIEnv* env, jobject, jbyteArray model) {
    try {
        require(model && env->GetArrayLength(model) == kModelBytes);
        initializeOrt();
        std::unique_ptr<jbyte[]> bytes(new jbyte[kModelBytes]);
        env->GetByteArrayRegion(model, 0, kModelBytes, bytes.get());
        if (env->ExceptionCheck()) return 0;
        return reinterpret_cast<jlong>(new Engine(bytes.get()));
    } catch (...) {
        fail(env, "Tiny initialization failed");
        return 0;
    }
}

extern "C" JNIEXPORT jfloatArray JNICALL
Java_app_resound_envsound_TinyEngine_inferNative(JNIEnv* env, jobject, jlong handle, jshortArray pcm,
                                                jint offset, jint count, jboolean full) {
    try {
        require(handle && pcm && offset >= 0 && count >= 1 && count <= TS_MAX_BLOCK &&
                offset <= env->GetArrayLength(pcm) - count);
        // Copy this block only. Never pin the recording or Java heap while ORT is running.
        std::unique_ptr<jshort[]> data(new jshort[count]);
        env->GetShortArrayRegion(pcm, offset, count, data.get());
        if (env->ExceptionCheck()) return nullptr;
        float result[kHeader + TS_ROW * TS_MAX_ROWS];
        const int n = reinterpret_cast<Engine*>(handle)->run(data.get(), count, full, result);
        auto out = env->NewFloatArray(n);
        if (out) env->SetFloatArrayRegion(out, 0, n, result);
        return out;
    } catch (...) {
        fail(env, "Tiny inference failed");
        return nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_app_resound_envsound_TinyEngine_closeNative(JNIEnv*, jobject, jlong handle) {
    delete reinterpret_cast<Engine*>(handle);
}
