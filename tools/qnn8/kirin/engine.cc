#include "HiAiModelManagerService.h"
#include "kirin_q8.h"
#include "fft.h"
#include "android_frontend.h"
static_assert(svfe::kFftSize == 512);
#include "token.h"
#include <algorithm>
#include <android/log.h>
#include <array>
#include <chrono>
#include <fcntl.h>
#include <fstream>
#include <jni.h>
#include <numeric>
#include <sstream>
#include <stdexcept>
#include <sys/resource.h>
#include <sys/system_properties.h>

using namespace std;
using V = vector<float>;
using Dim = hiai::TensorDimension;
using Tensor = shared_ptr<hiai::AiTensor>;
static void require(bool v, string s) {
  if (!v)
    throw runtime_error(s);
}
static void ok(int code, const string &api) {
  if (code)
    throw runtime_error(api + " rc=" + to_string(code));
}
struct Reporter {
  JNIEnv *e;
  jobject self;
  jmethodID hash;
  Reporter(JNIEnv *env, jobject s) : e(env), self(s) {
    auto c = e->GetObjectClass(s);
    hash = e->GetMethodID(c, "sha", "(Ljava/nio/ByteBuffer;)[B");
    e->DeleteLocalRef(c);
  }
  void operator()(const string &s) {
    __android_log_print(ANDROID_LOG_DEBUG, "TaoKirin", "%s", s.c_str());
  }
  bool digest(void *p, size_t n, uint8_t *h) {
    auto b = e->NewDirectByteBuffer(p, n);
    if (!b)
      return false;
    auto a = (jbyteArray)e->CallObjectMethod(self, hash, b);
    e->DeleteLocalRef(b);
    if (e->ExceptionCheck()) {
      e->ExceptionClear();
      return false;
    }
    if (!a || e->GetArrayLength(a) != 32)
      return false;
    e->GetByteArrayRegion(a, 0, 32, (jbyte *)h);
    e->DeleteLocalRef(a);
    return true;
  }
};
struct Shard {
  shared_ptr<hiai::AiModelMngerClient> client;
  string name;
  vector<Tensor> in, out;
  size_t feature = 2, mask = 2;
  bool loaded = false;
  ~Shard() {
    if (loaded)
      client->UnLoadModel();
  }
  static size_t volume(const Dim &d, string &fmt) {
    auto ds = d.GetDims();
    if (ds.empty())
      ds = {d.GetNumber(), d.GetChannel(), d.GetHeight(), d.GetWidth()};
    size_t n = 1;
    for (auto i : ds) {
      require(i > 0 && n <= 16000000 / i, "invalid tensor");
      n *= i;
      fmt += "x" + to_string(i);
    }
    return n;
  }
  static Tensor alloc(Dim &dim, size_t n) {
    auto t = make_shared<hiai::AiTensor>();
    ok(t->Init(&dim, hiai::HIAI_DATATYPE_FLOAT32), "AiTensor.Init FP32");
    require(t->GetBuffer() && t->GetSize() == n * 4, "FP32 IO size");
    return t;
  }
  void open(int T, int i, void *data, int size, Reporter &log) {
    using namespace hiai;
    name = "sv" + to_string(T) + "c" + to_string(i);
    client = make_shared<AiModelMngerClient>();
    ok(client->Init(nullptr), "Init");
    char *v = client->GetVersion();
    if (!i)
      log("HiAI GetVersion=" + string(v ? v : "null") +
          " device=NPU DDK 6.0.1.0");
    require(v && *v, "GetVersion empty");
    auto desc = make_shared<AiModelDescription>(
        name, AiModelDescription_Frequency_MEDIUM, HIAI_FRAMEWORK_NONE,
        HIAI_MODELTYPE_OFFLINE, AiModelDescription_DeviceType_NPU);
    require(desc->GetDeviceType() == AiModelDescription_DeviceType_NPU,
            "wrong DDK device");
    AiModelBuilder builder(client);
    auto destroy = [&](MemBuffer *m) { builder.MemBufferDestroy(m); };
    unique_ptr<MemBuffer, decltype(destroy)> mem(
        builder.InputMemBufferCreate(data, size), destroy);
    require(mem && mem->GetMemBufferData() &&
                mem->GetMemBufferSize() == size_t(size),
            "InputMemBufferCreate");
    ok(desc->SetModelBuffer(mem->GetMemBufferData(), size), "SetModelBuffer");
    bool compatible = false;
    int rc = client->CheckModelCompatibility(*desc, compatible);
    log(name + " CheckModelCompatibility rc=" + to_string(rc) +
        " compatible=" + to_string(compatible));
    ok(rc, "CheckModelCompatibility");
    require(compatible, "incompatible OM");
    vector<shared_ptr<AiModelDescription>> list{desc};
    rc = client->Load(list);
    ok(rc, "Load");
    loaded = true;
    vector<Dim> src, dst;
    ok(client->GetModelIOTensorDim(name, src, dst), "GetModelIOTensorDim");
    require(src.size() == 2 && dst.size() == 1, "expected 2->1");
    string fmt = "";
    for (size_t j = 0; j < 2; j++) {
      string shape;
      size_t n = volume(src[j], shape);
      if (n == size_t(T)) {
        mask = j;
        fmt += " mask1_in";
      } else if (n == size_t(T) * (i ? 512 : 560)) {
        feature = j;
        fmt += (i ? " hidden_in" : " x_cat");
      } else
        throw runtime_error("unexpected input " + shape);
      fmt += shape;
      in.push_back(alloc(src[j], n));
    }
    require(mask != 2 && feature != 2, "IO ambiguity");
    string shape;
    size_t n = volume(dst[0], shape);
    require(n == size_t(T) * (i == 6 ? svfe::kVocab : 512),
            "wrong output" + shape);
    out.push_back(alloc(dst[0], n));
    log(name + " Load=0 FP32 logical" + fmt + " -> " +
        (i == 6 ? "logits" : "hidden_out") + shape);
  }
  float *execute(const float *x, const float *m) {
    memcpy(in[feature]->GetBuffer(), x, in[feature]->GetSize());
    memcpy(in[mask]->GetBuffer(), m, in[mask]->GetSize());
    hiai::AiContext c;
    c.AddPara("model_name", name);
    int stamp = -1;
    ok(client->Process(c, in, out, 30000, stamp), "Process " + name);
    return (float *)out[0]->GetBuffer();
  }
};
struct Graph {
  array<Shard, 7> chunks;
  int T;
  Graph(int t, kirin::q8::Base b, Reporter &log) : T(t) {
    for (int i = 0; i < 7; i++) {
      unique_ptr<uint8_t[]> om;
      try {
        require(kirin::q8::Load("", T == 128, i, b, om,
                                [&](void *p, size_t n, uint8_t *h) {
                                  return log.digest(p, n, h);
                                }),
                "K8S1 SHA");
        require(!memcmp(om.get(), "IMOD", 4), "OM header");
        chunks[i].open(T, i, om.get(), kirin::q8::models[T == 128][i].decoded,
                       log);
      } catch (exception &x) {
        throw runtime_error("T" + to_string(T) + "/" + to_string(i) + " " +
                            x.what());
      }
    }
  }
  const float *run(const V &f, int n) {
    require(n > 0 && n + 4 <= T && f.size() == size_t(n) * 560, "LFR capacity");
    V x(T * 560, 0), mask(T, 0);
    copy_n(kSvPrefix, 2240, x.begin());
    copy(f.begin(), f.end(), x.begin() + 2240);
    fill_n(mask.begin(), n + 4, 1.f);
    const float *p = x.data();
    for (auto &shard : chunks)
      p = shard.execute(p, mask.data());
    return p;
  }
};
namespace {
void fail(JNIEnv *env, const char *msg) {
  if (!env->ExceptionCheck())
    env->ThrowNew(env->FindClass("java/lang/IllegalStateException"), msg);
}
struct Path {
  JNIEnv *env;
  jstring value;
  const char *name;
  Path(JNIEnv *e, jstring s)
      : env(e), value(s), name(e->GetStringUTFChars(s, nullptr)) {
    require(name, "path");
  }
  ~Path() { env->ReleaseStringUTFChars(value, name); }
};
struct Files {
  kirin::q8::Base b;
  ~Files() {
    if (b.fd >= 0)
      close(b.fd);
    if (b.packFd >= 0)
      close(b.packFd);
  }
};
} // namespace
#define JNI(name) extern "C" JNIEXPORT name JNICALL
JNI(jlong)
Java_app_resound_transcribe_local_KirinNative_open(JNIEnv *e, jobject self,
                                                   jstring cpu, jstring pack,
                                                   jint t) {
  try {
    require(t == 128 || t == 404, "graph size");
    Path src(e, cpu), extra(e, pack);
    Files f;
    f.b.fd = open(src.name, O_RDONLY | O_CLOEXEC);
    f.b.packFd = open(extra.name, O_RDONLY | O_CLOEXEC);
    require(f.b.fd >= 0 && f.b.packFd >= 0, "missing files");
    Reporter reporter(e, self);
    return reinterpret_cast<jlong>(new Graph(t, f.b, reporter));
  } catch (const exception &x) {
    fail(e, x.what());
  } catch (...) {
    fail(e, "HiAI load");
  }
  return 0;
}
JNI(void)
Java_app_resound_transcribe_local_KirinNative_close(JNIEnv *, jobject,
                                                    jlong h) {
  delete reinterpret_cast<Graph *>(h);
}
JNI(jintArray)
Java_app_resound_transcribe_local_KirinNative_decode(JNIEnv *e, jobject,
                                                     jlong h,
                                                     jfloatArray samples) {
  try {
    auto g = reinterpret_cast<Graph *>(h);
    int n = e->GetArrayLength(samples);
    require(g && n >= 400 && n <= 384400, "PCM length");
    V pcm(n), fb, features;
    e->GetFloatArrayRegion(samples, 0, n, pcm.data());
    if (e->ExceptionCheck())
      return nullptr;
    int count = svfe::ComputeFbank(pcm.data(), n, &fb);
    int frames = svfe::LfrCmvn(fb, count, &features);
    require(frames > 0 && frames <= (g->T == 128 ? 107 : 400), "capacity");
    const float *logits = g->run(features, frames);
    vector<jint> result;
    int prev = -1;
    for (int i = 0; i < frames + 4; i++) {
      auto row = logits + i * svfe::kVocab;
      int best = kirin::bestToken(row, svfe::kVocab);
      if (best < 0 || best >= svfe::kVocab)
        throw runtime_error("invalid logits");
      if (best && best != prev) {
        result.push_back(best);
        result.push_back(i);
      }
      prev = best;
    }
    require(result.size() >= 8, "CTC prompt missing");
    auto a = e->NewIntArray(result.size());
    if (a)
      e->SetIntArrayRegion(a, 0, result.size(), result.data());
    return a;
  } catch (const exception &x) {
    fail(e, x.what());
  } catch (...) {
    fail(e, "HiAI decode");
  }
  return nullptr;
}
