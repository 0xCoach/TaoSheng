// 识别器由 :local_asr 串行调用。
#ifdef VOX_FAST
#include <sys/auxv.h>
#include <asm/hwcap.h>
#include "cpu/decoder.h"
#endif
#include <jni.h>
#include <sherpa-mnn/c-api/c-api.h>
#include <cstdint>
#include <cstring>
#include <memory>
#include <stdexcept>
#include <string>
#include <vector>
#ifdef VOX_HTP
#include "htp/vx_htp.hpp"
#endif

namespace {
constexpr int kRate = 16000;
constexpr int kMaxPacket = 512 * 1024;
void ensure(bool ok) {
    if (!ok) throw std::runtime_error("invalid inference result");
}
void fail(JNIEnv* env) {
    if (!env->ExceptionCheck())
        env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), "local engine unavailable");
}

struct Engine {
#ifdef VOX_FAST
    std::unique_ptr<vxfast::Decoder> decoder;
#endif
    const SherpaMnnOnlineRecognizer* rec = nullptr;
#ifdef VOX_HTP
    std::unique_ptr<VoxHtp> htp;
#endif
    ~Engine() { if (rec) SherpaMnnDestroyOnlineRecognizer(rec); }
};

struct Packet {
    std::vector<jbyte> bytes;
    void append(const void* p, size_t size) {
        ensure(p && size <= kMaxPacket && bytes.size() + size <= kMaxPacket);
        auto first = static_cast<const jbyte*>(p);
        bytes.insert(bytes.end(), first, first + size);
    }
    void number(int32_t value) { append(&value, sizeof(value)); }
    void string(const char* s) {
        ensure(s);
        auto n = strnlen(s, kMaxPacket);
        ensure(n < kMaxPacket);
        number(static_cast<int32_t>(n));
        append(s, n);
    }
};

jbyteArray decode(JNIEnv* env, Engine& engine, jfloatArray audio) {
    const int n = env->GetArrayLength(audio);
    ensure(n > 0 && n <= 30 * kRate);
    std::vector<float> input(n);
    env->GetFloatArrayRegion(audio, 0, n, input.data());
    if (env->ExceptionCheck()) return nullptr;
    std::unique_ptr<const SherpaMnnOnlineStream, decltype(&SherpaMnnDestroyOnlineStream)>
        s(SherpaMnnCreateOnlineStream(engine.rec), SherpaMnnDestroyOnlineStream);
    ensure(s != nullptr);
    SherpaMnnOnlineStreamAcceptWaveform(s.get(), kRate, input.data(), n);
    // 流式模型需要右侧上下文，补零仅供解码，原始时长不变。
    static const float tail[24000] = {};
    int pad = 24000;
#ifdef VOX_FAST
    // 96 帧一窗，保留 16 帧下文。最后一窗刚好可解码即可。
    constexpr int stride = 96 * 160;
    const int windows = (n + 16 * 320 + stride - 1) / stride;
    pad = std::clamp((windows - 1) * stride + 110 * 160 + 400 - n, 0, pad);
#endif
    SherpaMnnOnlineStreamAcceptWaveform(s.get(), kRate, tail, pad);
    SherpaMnnOnlineStreamInputFinished(s.get());
    int steps = 0, runs = 0;
    {
#ifdef VOX_HTP
        VoxHtp::Scope scope(engine.htp.get());
#endif
#ifdef VOX_FAST
        vxfast::Scope scope(engine.decoder.get());
#endif
        while (SherpaMnnIsOnlineStreamReady(engine.rec, s.get())) {
            ensure(++steps <= 40);
            SherpaMnnDecodeOnlineStream(engine.rec, s.get());
        }
#ifdef VOX_HTP
        if (engine.htp) {
            runs = engine.htp->steps();
            ensure(runs == steps);
        }
#endif
    }
    ensure(steps > 0);
    std::unique_ptr<const SherpaMnnOnlineRecognizerResult, decltype(&SherpaMnnDestroyOnlineRecognizerResult)>
        result(SherpaMnnGetOnlineStreamResult(engine.rec, s.get()), SherpaMnnDestroyOnlineRecognizerResult);
    ensure(result && result->count >= 0 && result->count <= 4096);
    ensure(!result->count || (result->timestamps && result->tokens_arr));
    // 使用标准 UTF-8，避免 JNI Modified UTF-8 改变字节回退词元。
    Packet packet;
    packet.number(0x31584f56);
    packet.number(runs);
    packet.number(result->count);
    packet.string(result->text);
    for (int i = 0; i < result->count; ++i) {
        packet.append(result->timestamps + i, sizeof(float));
        packet.string(result->tokens_arr[i]);
    }
    auto out = env->NewByteArray(static_cast<jsize>(packet.bytes.size()));
    if (out) env->SetByteArrayRegion(out, 0, static_cast<jsize>(packet.bytes.size()), packet.bytes.data());
    return out;
}
}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_app_resound_transcribe_local_VoxNative_supportsFastCpu(JNIEnv*, jobject) {
#ifdef VOX_FAST
    return (getauxval(AT_HWCAP) & HWCAP_ASIMDDP) != 0;
#else
    return false;
#endif
}

extern "C" JNIEXPORT jlong JNICALL
Java_app_resound_transcribe_local_VoxNative_open(JNIEnv* env, jobject, jstring path, jboolean useHtp) {
    try {
        ensure(path);
        auto raw = env->GetStringUTFChars(path, nullptr);
        if (!raw) return 0;
        std::string dir(raw);
        env->ReleaseStringUTFChars(path, raw);
        std::string enc=dir+"/encoder.mnn", dec=dir+"/decoder.mnn", join=dir+"/joiner.mnn", vocab=dir+"/tokens.txt";
        SherpaMnnOnlineRecognizerConfig c{};
        c.feat_config.sample_rate = kRate;
        c.feat_config.feature_dim = 80;
        c.model_config.transducer.encoder = enc.c_str();
        c.model_config.transducer.decoder = dec.c_str();
        c.model_config.transducer.joiner = join.c_str();
        c.model_config.tokens = vocab.c_str();
        c.model_config.model_type = "zipformer2";
        c.model_config.num_threads = 1;
        c.model_config.provider = "cpu";
        c.decoding_method = "modified_beam_search";
        c.max_active_paths = 4;
        c.blank_penalty = 0.6f;
        auto e = std::make_unique<Engine>();
#ifdef VOX_HTP
        if (useHtp) e->htp = std::make_unique<VoxHtp>((dir + "/encoder-v75.bin").c_str());
#else
        ensure(!useHtp);
#endif
#ifdef VOX_FAST
        ensure(getauxval(AT_HWCAP) & HWCAP_ASIMDDP);
        e->decoder = std::make_unique<vxfast::Decoder>();
        vxfast::Scope scope(e->decoder.get());
#endif
        e->rec = SherpaMnnCreateOnlineRecognizer(&c);
        ensure(e->rec);
        return reinterpret_cast<jlong>(e.release());
    } catch (...) { fail(env); return 0; }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_app_resound_transcribe_local_VoxNative_decode(JNIEnv* env, jobject, jlong id, jfloatArray audio) {
    try {
        ensure(id && audio);
        return decode(env, *reinterpret_cast<Engine*>(id), audio);
    } catch (...) { fail(env); return nullptr; }
}

extern "C" JNIEXPORT void JNICALL
Java_app_resound_transcribe_local_VoxNative_close(JNIEnv*, jobject, jlong id) {
    delete reinterpret_cast<Engine*>(id);
}
