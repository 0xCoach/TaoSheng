#include <QnnInterface.h>
#include <System/QnnSystemInterface.h>
#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <dlfcn.h>
#include <fcntl.h>
#include <string>
#include <sys/mman.h>
#include <sys/resource.h>
#include <unistd.h>
#include <vector>
using namespace std;
#include "features.h"
#include "token.h"
#include <android/log.h>
#include <jni.h>
#include <memory>
#define REQUIRE(cond)                                                          \
  do {                                                                         \
    if (!(cond))                                                               \
      throw __LINE__;                                                          \
  } while (0)
#define OK(cmd) REQUIRE((cmd) == QNN_SUCCESS)
namespace {
struct G {
  Qnn_GraphHandle_t handle{};
  array<Qnn_Tensor_t, 2> in{};
  Qnn_Tensor_t out{};
  unsigned len = 0;
};
struct Engine {
  void *qh = nullptr;
  void *sh = nullptr;
  QNN_INTERFACE_VER_TYPE api{};
  QNN_SYSTEM_INTERFACE_VER_TYPE sys{};
  Qnn_BackendHandle_t backend{};
  Qnn_DeviceHandle_t device{};
  G shortG, longG, envG;
  bool environment = false;
  Qnn_ContextHandle_t c{};
  QnnSystemContext_Handle_t sc{};
  ~Engine() {
    if (c)
      api.contextFree(c, nullptr);
    if (sc)
      sys.systemContextFree(sc);
    if (device)
      api.deviceFree(device);
    if (backend)
      api.backendFree(backend);
    if (sh)
      dlclose(sh);
    if (qh)
      dlclose(qh);
  }
  void start() {
    qh = dlopen("libQnnHtp.so", RTLD_NOW | RTLD_LOCAL);
    sh = dlopen("libQnnSystem.so", RTLD_NOW | RTLD_LOCAL);
    REQUIRE(qh && sh);
    const QnnInterface_t **a = nullptr;
    uint32_t n = 0;
    auto get = (decltype(&QnnInterface_getProviders))dlsym(
        qh, "QnnInterface_getProviders");
    REQUIRE(get);
    OK(get(&a, &n));
    REQUIRE(n == 1);
    api = a[0]->QNN_INTERFACE_VER_NAME;
    const QnnSystemInterface_t **b = nullptr;
    auto getSys = (decltype(&QnnSystemInterface_getProviders))dlsym(
        sh, "QnnSystemInterface_getProviders");
    REQUIRE(getSys);
    OK(getSys(&b, &n));
    REQUIRE(n == 1);
    sys = b[0]->QNN_SYSTEM_INTERFACE_VER_NAME;
    OK(api.backendCreate(nullptr, nullptr, &backend));
    OK(api.deviceCreate(nullptr, nullptr, &device));
  }
  unsigned elems(Qnn_Tensor_t t) {
    auto &v = t.v1;
    REQUIRE(v.rank <= 4);
    unsigned m = 1;
    for (unsigned i = 0; i < v.rank; i++) {
      REQUIRE(v.dimensions[i] > 0 && v.dimensions[i] <= sensevoice::kVocab &&
              m <= 13000000 / v.dimensions[i]);
      m *= v.dimensions[i];
    }
    return m;
  }
  template <class Info> void add(Info x, Qnn_ContextHandle_t ctx) {
    if (environment) {
      REQUIRE(!envG.handle && x.numGraphInputs == 1 && x.numGraphOutputs == 1);
      REQUIRE(x.graphName && string(x.graphName) == "zstable");
      auto &in = envG.in[0] = x.graphInputs[0];
      auto &out = envG.out = x.graphOutputs[0];
      REQUIRE(in.v1.dataType == QNN_DATATYPE_FLOAT_16 &&
              out.v1.dataType == QNN_DATATYPE_FLOAT_16);
      REQUIRE(in.v1.rank == 3 && in.v1.dimensions[0] == 1 &&
              in.v1.dimensions[1] == 1000 && in.v1.dimensions[2] == 80 &&
              out.v1.rank == 2 && out.v1.dimensions[0] == 1 &&
              out.v1.dimensions[1] == 527);
      OK(api.graphRetrieve(ctx, x.graphName, &envG.handle));
      return;
    }
    REQUIRE(x.numGraphInputs == 2 && x.numGraphOutputs == 1);
    auto ti = x.graphInputs[0];
    REQUIRE(string(ti.v1.name) == "x" && ti.v1.rank == 3 &&
            ti.v1.dimensions[0] == 1 && ti.v1.dimensions[2] == 560);
    unsigned len = ti.v1.dimensions[1];
    REQUIRE(len == 133 || len == 500);
    G &g = len == 133 ? shortG : longG;
    REQUIRE(!g.handle);
    g.len = len;
    g.in = {ti, x.graphInputs[1]};
    g.out = x.graphOutputs[0];
    REQUIRE(string(g.in[1].v1.name) == "prompt" && elems(g.in[1]) == 4 &&
            g.in[1].v1.dataType == QNN_DATATYPE_INT_32);
    REQUIRE(string(g.out.v1.name) == "logits" &&
            elems(g.out) == (len + 4) * sensevoice::kVocab);
    OK(api.graphRetrieve(ctx, x.graphName, &g.handle));
  }
  template <class Info> void parse(Info b, Qnn_ContextHandle_t c) {
    REQUIRE(b.numGraphs >= 1 && b.numGraphs <= 2);
    for (unsigned i = 0; i < b.numGraphs; i++) {
      auto &g = b.graphs[i];
      switch (g.version) {
      case 1:
        add(g.graphInfoV1, c);
        break;
      case 2:
        add(g.graphInfoV2, c);
        break;
      case 3:
        add(g.graphInfoV3, c);
        break;
      default:
        throw __LINE__;
      }
    }
  }
  void load(const char *file, bool envSound = false) {
    environment = envSound;
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    REQUIRE(fd >= 0);
    off_t n = lseek(fd, 0, SEEK_END);
    void *ptr = n == (environment ? 67952640 : 280879104) ? mmap(nullptr, n, PROT_READ | PROT_WRITE,
                                      MAP_PRIVATE, fd, 0)
                               : MAP_FAILED;
    close(fd);
    REQUIRE(ptr != MAP_FAILED);
    auto cleanup = [n](void *p) { munmap(p, n); };
    unique_ptr<void, decltype(cleanup)> mapping(ptr, cleanup);
    OK(sys.systemContextCreate(&sc));
    const QnnSystemContext_BinaryInfo_t *b = nullptr;
    Qnn_ContextBinarySize_t size = 0;
    OK(sys.systemContextGetBinaryInfo(sc, ptr, n, &b, &size));
    REQUIRE(b);
    OK(api.contextCreateFromBinary(backend, device, nullptr, ptr, n, &c,
                                   nullptr));
    switch (b->version) {
    case 1:
      parse(b->contextBinaryInfoV1, c);
      break;
    case 2:
      parse(b->contextBinaryInfoV2, c);
      break;
    case 3:
      parse(b->contextBinaryInfoV3, c);
      break;
    default:
      throw __LINE__;
    }
    if (environment) {
      REQUIRE(envG.handle);
      return;
    }
    REQUIRE(shortG.handle && longG.handle);
    __android_log_print(ANDROID_LOG_INFO, "TaoDual", "loaded contexts=1 graphs=133,500");
  }
  void attachBuffer(Qnn_Tensor_t &t, void *p, unsigned size) {
    t.v1.memType = QNN_TENSORMEMTYPE_RAW;
    t.v1.clientBuf.data = p;
    t.v1.clientBuf.dataSize = size;
  }

  vector<jint> run(vector<float> x, int lang, bool useShort) {
    auto &g = useShort ? shortG : longG;
    unsigned frames = x.size() / 560;
    REQUIRE(x.size() == frames * 560 && frames > 0 && frames <= g.len &&
            (!useShort || frames <= 116));
    unsigned total = g.len * 560;
    vector<uint16_t> xq, out((g.len + 4) * sensevoice::kVocab);
    int32_t prompt[] = {lang, 1, 2, 14};
    if (g.in[0].v1.dataType == QNN_DATATYPE_FLOAT_32) {
      x.resize(total);
      attachBuffer(g.in[0], x.data(), total * 4);
    } else {
      REQUIRE(g.in[0].v1.dataType == QNN_DATATYPE_UFIXED_POINT_16);
      auto q = g.in[0].v1.quantizeParams.scaleOffsetEncoding;
      REQUIRE(q.scale > 0);
      xq.resize(total);
      sensevoice::quantize(x, xq, q.scale, q.offset);
      attachBuffer(g.in[0], xq.data(), total * 2);
    }
    attachBuffer(g.in[1], prompt, 16);

    REQUIRE(g.out.v1.dataType == QNN_DATATYPE_UFIXED_POINT_16 &&
            g.out.v1.quantizeParams.quantizationEncoding ==
                QNN_QUANTIZATION_ENCODING_SCALE_OFFSET &&
            g.out.v1.quantizeParams.scaleOffsetEncoding.scale > 0);
    attachBuffer(g.out, out.data(), 2 * (g.len + 4) * sensevoice::kVocab);

    OK(api.graphExecute(g.handle, g.in.data(), 2, &g.out, 1, nullptr, nullptr));
    __android_log_print(ANDROID_LOG_INFO, "TaoDual",
                        "HTP frames=%u graph=%u", frames, g.len);
    vector<jint> ids;
    int old = -1;
    for (unsigned j = 0; j < g.len + 4; j++) {
      auto a = out.data() + sensevoice::kVocab * j;
      int best = sensevoice::bestToken(a);
      if (best && old != best) {
        ids.push_back(best);
        ids.push_back(j);
      }
      old = best;
    }
    return ids;
  }
};
void fail(JNIEnv *env, int line) {
  if (!env->ExceptionCheck())
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"),
                  ("QNN dual failure " + to_string(line)).c_str());
}
} // namespace
#define JNI(name) extern "C" JNIEXPORT name JNICALL
JNI(jlong)
Java_app_resound_transcribe_local_DualNative_open(JNIEnv *env, jobject,
                                                  jstring file) {
  auto path = env->GetStringUTFChars(file, nullptr);
  if (!path)
    return 0;
  try {
    auto e = make_unique<Engine>();
    e->start();
    e->load(path);
    env->ReleaseStringUTFChars(file, path);
    return reinterpret_cast<jlong>(e.release());
  } catch (int line) {
    fail(env, line);
  } catch (...) {
    fail(env, -1);
  }
  env->ReleaseStringUTFChars(file, path);
  return 0;
}
JNI(void)
Java_app_resound_transcribe_local_DualNative_close(JNIEnv *, jobject,
                                                   jlong handle) {
  delete reinterpret_cast<Engine *>(handle);
}
JNI(jintArray)
Java_app_resound_transcribe_local_DualNative_decode(JNIEnv *env, jobject,
                                                    jlong handle,
                                                    jfloatArray pcm, jint lang,
                                                    jboolean useShort) {
  try {
    int n = env->GetArrayLength(pcm);
    REQUIRE(handle && n >= 400 && n <= 481000);
    vector<float> samples(n);
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());
    if (env->ExceptionCheck())
      return nullptr;
    for (auto &x : samples)
      x *= 32768.f;
    auto ids = reinterpret_cast<Engine *>(handle)->run(features(samples), lang,
                                                       useShort);
    auto result = env->NewIntArray(ids.size());
    if (result && !ids.empty())
      env->SetIntArrayRegion(result, 0, ids.size(), ids.data());
    return result;
  } catch (int line) {
    fail(env, line);
  } catch (...) {
    fail(env, -1);
  }
  return nullptr;
}


// Zipformer 的归一化 PCM 和帧参数与转写模型不同，不能复用 SenseVoice 的拼帧。
JNI(jlong)
Java_app_resound_envsound_EnvHtpNative_open(JNIEnv *env, jobject, jstring file) {
  auto path = env->GetStringUTFChars(file, nullptr);
  if (!path) return 0;
  unique_ptr<Engine> e;
  try {
    e = make_unique<Engine>();
    e->start();
    e->load(path, true);
  } catch (...) {
    e.reset();
  }
  env->ReleaseStringUTFChars(file, path);
  return reinterpret_cast<jlong>(e.release());
}

JNI(void)
Java_app_resound_envsound_EnvHtpNative_close(JNIEnv *, jobject, jlong handle) {
  delete reinterpret_cast<Engine *>(handle);
}

JNI(jfloatArray)
Java_app_resound_envsound_EnvHtpNative_infer(JNIEnv *env, jobject, jlong handle,
                                           jshortArray pcm) {
  try {
    auto *e = reinterpret_cast<Engine *>(handle);
    REQUIRE(e && e->environment && pcm && env->GetArrayLength(pcm) == 160000);
    vector<jshort> raw(160000);
    env->GetShortArrayRegion(pcm, 0, raw.size(), raw.data());
    if (env->ExceptionCheck()) return nullptr;
    vector<float> samples(raw.size());
    transform(raw.begin(), raw.end(), samples.begin(),
              [](jshort v) { return v / 32768.0f; });
    knf::FbankOptions options;
    options.frame_opts.dither = 0;
    options.frame_opts.snip_edges = false;
    options.mel_opts.num_bins = 80;
    options.mel_opts.high_freq = -400;
    knf::OnlineFbank bank(options);
    bank.AcceptWaveform(16000, samples.data(), samples.size());
    bank.InputFinished();
    REQUIRE(bank.NumFramesReady() == 1000);
    vector<_Float16> x(80000), y(527);
    for (int i = 0; i < 1000; ++i)
      copy_n(bank.GetFrame(i), 80, x.begin() + i * 80);
    auto in = e->envG.in[0], out = e->envG.out;
    e->attachBuffer(in, x.data(), x.size() * sizeof(_Float16));
    e->attachBuffer(out, y.data(), y.size() * sizeof(_Float16));
    OK(e->api.graphExecute(e->envG.handle, &in, 1, &out, 1, nullptr, nullptr));
    vector<float> scores(y.begin(), y.end());
    for (float v : scores) REQUIRE(isfinite(v) && v >= 0 && v <= 1);
    auto result = env->NewFloatArray(scores.size());
    if (result) env->SetFloatArrayRegion(result, 0, scores.size(), scores.data());
    return result;
  } catch (...) {
    return nullptr;
  }
}
