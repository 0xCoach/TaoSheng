/*
 * #251 调试 / 后续上线：用 MindSpore Lite C API 直接尝试 NNRT(NPU) 构建 SenseVoice 静态模型。
 * ArkTS 的 mindSporeLite.Context(nnrt.deviceID) 在此机 Kirin8020A 上会走错设备前缀；
 * 这里直接按 C API 创建 NNRT 设备信息，便于验证 NPU 算子支持与耗时。
 */
#include <napi/native_api.h>
#include <hilog/log.h>
#include <mindspore/context.h>
#include <mindspore/model.h>
#include <mindspore/tensor.h>
#include <mindspore/types.h>

#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <string>

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_MS"

void LogI(const char *msg)
{
    OH_LOG_INFO(LOG_APP, "[%{public}s] %{public}s", LOG_TAG, msg);
}

long long NowMs()
{
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

std::string ShapeStr(const OH_AI_TensorHandle t)
{
    size_t n = 0;
    const int64_t *dims = OH_AI_TensorGetShape(t, &n);
    std::string s;
    char buf[32];
    for (size_t i = 0; i < n; i++) {
        snprintf(buf, sizeof(buf), "%s%lld", i == 0 ? "" : "x", static_cast<long long>(dims[i]));
        s += buf;
    }
    return s;
}

std::string RunModel(const char *modelPath, const std::string &mode)
{
    std::string out;
    char buf[512];
    // 1) 列出 NNRT 设备
    size_t num = 0;
    NNRTDeviceDesc *descs = OH_AI_GetAllNNRTDeviceDescs(&num);
    snprintf(buf, sizeof(buf), "devs=%zu", num);
    out += buf;
    for (size_t i = 0; i < num && descs != nullptr; i++) {
        NNRTDeviceDesc *d = OH_AI_GetElementOfNNRTDeviceDescs(descs, i);
        if (d == nullptr) {
            continue;
        }
        snprintf(buf, sizeof(buf), "|%zu:%s:id=%zu:type=%d", i, OH_AI_GetNameFromNNRTDeviceDesc(d),
                 OH_AI_GetDeviceIdFromNNRTDeviceDesc(d), static_cast<int>(OH_AI_GetTypeFromNNRTDeviceDesc(d)));
        out += buf;
    }
    if (descs != nullptr) {
        OH_AI_DestroyAllNNRTDeviceDescs(&descs);
    }

    OH_AI_ContextHandle ctx = OH_AI_ContextCreate();
    if (ctx == nullptr) {
        return out + "|ctx_fail";
    }
    OH_AI_DeviceInfoHandle dev = nullptr;
    if (mode == "bytype") {
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
    } else if (mode.rfind("byname:", 0) == 0) {
        dev = OH_AI_CreateNNRTDeviceInfoByName(mode.substr(7).c_str());
    } else if (mode == "hiai") {
        dev = OH_AI_CreateNNRTDeviceInfoByName("HIAI_F");
    } else if (mode == "kirin") {
        dev = OH_AI_CreateNNRTDeviceInfoByName("NPU_ohos.boot.hardware.Kirin8020A_v2_0");
    } else if (mode == "id0" || mode == "id1") {
        int idx = mode == "id0" ? 0 : 1;
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
        size_t want = 0;
        size_t n2 = 0;
        NNRTDeviceDesc *d2 = OH_AI_GetAllNNRTDeviceDescs(&n2);
        if (d2 != nullptr && static_cast<size_t>(idx) < n2) {
            want = OH_AI_GetDeviceIdFromNNRTDeviceDesc(OH_AI_GetElementOfNNRTDeviceDescs(d2, idx));
        }
        if (d2 != nullptr) {
            OH_AI_DestroyAllNNRTDeviceDescs(&d2);
        }
        if (dev != nullptr) {
            OH_AI_DeviceInfoSetDeviceId(dev, want);
        }
        out += "|setid=" + std::to_string(want);
    } else {
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
    }
    if (dev == nullptr) {
        out += "|dev_fail";
        OH_AI_ContextDestroy(&ctx);
        return out;
    }
    OH_AI_DeviceInfoSetPerformanceMode(dev, OH_AI_PERFORMANCE_HIGH);
    OH_AI_DeviceInfoSetPriority(dev, OH_AI_PRIORITY_HIGH);
    OH_AI_ContextAddDeviceInfo(ctx, dev);
    if (mode == "bytype_cpu") {
        OH_AI_DeviceInfoHandle cpu = OH_AI_DeviceInfoCreate(OH_AI_DEVICETYPE_CPU);
        if (cpu != nullptr) {
            OH_AI_ContextAddDeviceInfo(ctx, cpu);
            out += "|cpu_fallback";
        }
    }
    OH_AI_ModelHandle model = OH_AI_ModelCreate();
    if (model == nullptr) {
        out += "|model_create_fail";
        OH_AI_ContextDestroy(&ctx);
        return out;
    }
    long long t0 = NowMs();
    OH_AI_Status st = OH_AI_ModelBuildFromFile(model, modelPath, OH_AI_MODELTYPE_MINDIR, ctx);
    long long buildMs = NowMs() - t0;
    snprintf(buf, sizeof(buf), "|build=%d:%lldms", static_cast<int>(st), buildMs);
    out += buf;
    LogI(out.c_str());
    if (st != OH_AI_STATUS_SUCCESS) {
        OH_AI_ModelDestroy(&model);
        OH_AI_ContextDestroy(&ctx);
        return out;
    }

    OH_AI_TensorHandleArray ins = OH_AI_ModelGetInputs(model);
    for (size_t i = 0; i < ins.handle_num; i++) {
        OH_AI_TensorHandle t = ins.handle_list[i];
        const char *name = OH_AI_TensorGetName(t);
        void *data = OH_AI_TensorGetMutableData(t);
        size_t bytes = OH_AI_TensorGetDataSize(t);
        int dtype = static_cast<int>(OH_AI_TensorGetDataType(t));
        snprintf(buf, sizeof(buf), "|in[%zu]=%s:%s:dt=%d:bytes=%zu", i, name, ShapeStr(t).c_str(), dtype, bytes);
        out += buf;
        if (data != nullptr) {
            memset(data, 0, bytes);
            if (strcmp(name, "text_norm") == 0 && bytes >= 4) {
                *static_cast<int32_t *>(data) = 14;
            }
        }
    }
    OH_AI_TensorHandleArray outs;
    memset(&outs, 0, sizeof(outs));
    t0 = NowMs();
    st = OH_AI_ModelPredict(model, ins, &outs, nullptr, nullptr);
    long long run1 = NowMs() - t0;
    snprintf(buf, sizeof(buf), "|run1=%d:%lldms", static_cast<int>(st), run1);
    out += buf;
    if (st != OH_AI_STATUS_SUCCESS) {
        OH_AI_ModelDestroy(&model);
        OH_AI_ContextDestroy(&ctx);
        return out;
    }
    t0 = NowMs();
    OH_AI_TensorHandleArray outs2;
    memset(&outs2, 0, sizeof(outs2));
    st = OH_AI_ModelPredict(model, ins, &outs2, nullptr, nullptr);
    long long run2 = NowMs() - t0;
    snprintf(buf, sizeof(buf), "|run2=%d:%lldms", static_cast<int>(st), run2);
    out += buf;
    if (st == OH_AI_STATUS_SUCCESS && outs2.handle_num > 0) {
        OH_AI_TensorHandle o = outs2.handle_list[0];
        size_t elems = OH_AI_TensorGetElementNum(o);
        const float *arr = static_cast<const float *>(OH_AI_TensorGetData(o));
        int finite = 1;
        int nz = 0;
        float mx = -1e30f;
        if (arr != nullptr) {
            size_t step = elems / 4096;
            if (step == 0) {
                step = 1;
            }
            for (size_t i = 0; i < elems; i += step) {
                float v = arr[i];
                if (!std::isfinite(v)) {
                    finite = 0;
                }
                if (v != 0.0f) {
                    nz++;
                }
                if (v > mx) {
                    mx = v;
                }
            }
        }
        snprintf(buf, sizeof(buf), "|out=%s:elems=%zu:finite=%d:nz=%d:max=%.3f:first=%.3f", ShapeStr(o).c_str(), elems,
                 finite, nz, mx, arr != nullptr ? arr[0] : 0.0f);
        out += buf;
    }
    OH_AI_ModelDestroy(&model);
    OH_AI_ContextDestroy(&ctx);
    return out;
}

OH_AI_DeviceInfoHandle MakeNnrtDevice(const std::string &mode, std::string *note)
{
    OH_AI_DeviceInfoHandle dev = nullptr;
    if (mode == "bytype") {
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
    } else if (mode.rfind("byname:", 0) == 0) {
        dev = OH_AI_CreateNNRTDeviceInfoByName(mode.substr(7).c_str());
    } else if (mode == "hiai") {
        dev = OH_AI_CreateNNRTDeviceInfoByName("HIAI_F");
    } else if (mode == "kirin") {
        dev = OH_AI_CreateNNRTDeviceInfoByName("NPU_ohos.boot.hardware.Kirin8020A_v2_0");
    } else if (mode == "id0" || mode == "id1") {
        int idx = mode == "id0" ? 0 : 1;
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
        size_t want = 0;
        size_t n2 = 0;
        NNRTDeviceDesc *d2 = OH_AI_GetAllNNRTDeviceDescs(&n2);
        if (d2 != nullptr && static_cast<size_t>(idx) < n2) {
            want = OH_AI_GetDeviceIdFromNNRTDeviceDesc(OH_AI_GetElementOfNNRTDeviceDescs(d2, idx));
        }
        if (d2 != nullptr) {
            OH_AI_DestroyAllNNRTDeviceDescs(&d2);
        }
        if (dev != nullptr) {
            OH_AI_DeviceInfoSetDeviceId(dev, want);
        }
        if (note != nullptr) {
            *note += "|setid=" + std::to_string(want);
        }
    } else {
        dev = OH_AI_CreateNNRTDeviceInfoByType(OH_AI_NNRTDEVICE_ACCELERATOR);
    }
    if (dev != nullptr) {
        OH_AI_DeviceInfoSetPerformanceMode(dev, OH_AI_PERFORMANCE_HIGH);
        OH_AI_DeviceInfoSetPriority(dev, OH_AI_PRIORITY_HIGH);
    }
    return dev;
}

OH_AI_TensorHandle FindTensorByName(OH_AI_TensorHandleArray arr, const char *name)
{
    for (size_t i = 0; i < arr.handle_num; i++) {
        OH_AI_TensorHandle t = arr.handle_list[i];
        const char *n = OH_AI_TensorGetName(t);
        if (n != nullptr && strcmp(n, name) == 0) {
            return t;
        }
    }
    return nullptr;
}

std::string TensorDesc(const OH_AI_TensorHandle t)
{
    char buf[256];
    snprintf(buf, sizeof(buf), "%s:%s:dt=%d:elems=%zu:bytes=%zu",
             OH_AI_TensorGetName(t) != nullptr ? OH_AI_TensorGetName(t) : "?",
             ShapeStr(t).c_str(), static_cast<int>(OH_AI_TensorGetDataType(t)),
             OH_AI_TensorGetElementNum(t), OH_AI_TensorGetDataSize(t));
    return std::string(buf);
}

// Minimal IEEE-754 half <-> float helpers (used only if NNRT exposes fp16 I/O tensors).
float HalfToFloat(uint16_t h)
{
    uint32_t sign = (static_cast<uint32_t>(h & 0x8000u)) << 16;
    uint32_t exp = (h >> 10) & 0x1fu;
    uint32_t mant = h & 0x3ffu;
    uint32_t bits = 0;
    if (exp == 0) {
        if (mant == 0) {
            bits = sign;
        } else {
            int e = -14;
            while ((mant & 0x400u) == 0) {
                mant <<= 1;
                e--;
            }
            mant &= 0x3ffu;
            bits = sign | (static_cast<uint32_t>(e + 127) << 23) | (mant << 13);
        }
    } else if (exp == 31) {
        bits = sign | 0x7f800000u | (mant << 13);
    } else {
        bits = sign | ((exp + 112u) << 23) | (mant << 13);
    }
    float f = 0.0f;
    memcpy(&f, &bits, sizeof(f));
    return f;
}

uint16_t FloatToHalf(float f)
{
    uint32_t bits = 0;
    memcpy(&bits, &f, sizeof(bits));
    uint32_t sign = (bits >> 16) & 0x8000u;
    int exp = static_cast<int>((bits >> 23) & 0xffu) - 127 + 15;
    uint32_t mant = bits & 0x7fffffu;
    if (exp <= 0) {
        if (exp < -10) {
            return static_cast<uint16_t>(sign);
        }
        mant |= 0x800000u;
        uint32_t shift = static_cast<uint32_t>(14 - exp);
        uint32_t halfMant = mant >> shift;
        if ((mant >> (shift - 1)) & 1u) {
            halfMant += 1u;
        }
        return static_cast<uint16_t>(sign | halfMant);
    }
    if (exp >= 31) {
        return static_cast<uint16_t>(sign | 0x7c00u);
    }
    uint32_t halfMant = (mant + 0x1000u) >> 13;
    if (halfMant >= 0x400u) {
        halfMant = 0;
        exp++;
        if (exp >= 31) {
            return static_cast<uint16_t>(sign | 0x7c00u);
        }
    }
    return static_cast<uint16_t>(sign | (static_cast<uint32_t>(exp) << 10) | halfMant);
}

bool CopyTensorData(OH_AI_TensorHandle src, OH_AI_TensorHandle dst, std::string *err)
{
    int sdt = static_cast<int>(OH_AI_TensorGetDataType(src));
    int ddt = static_cast<int>(OH_AI_TensorGetDataType(dst));
    size_t sn = OH_AI_TensorGetElementNum(src);
    size_t dn = OH_AI_TensorGetElementNum(dst);
    const void *sdata = OH_AI_TensorGetData(src);
    void *ddata = OH_AI_TensorGetMutableData(dst);
    if (sdata == nullptr || ddata == nullptr) {
        *err = "tensor_data_null";
        return false;
    }
    if (sn != dn) {
        *err = "elem_mismatch:" + std::to_string(sn) + "!=" + std::to_string(dn);
        return false;
    }
    if (sdt == ddt && sdt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32)) {
        memcpy(ddata, sdata, dn * sizeof(float));
        return true;
    }
    if (sdt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32) &&
        ddt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT16)) {
        const float *s = static_cast<const float *>(sdata);
        uint16_t *d = static_cast<uint16_t *>(ddata);
        for (size_t i = 0; i < dn; i++) {
            d[i] = FloatToHalf(s[i]);
        }
        return true;
    }
    if (sdt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT16) &&
        ddt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32)) {
        const uint16_t *s = static_cast<const uint16_t *>(sdata);
        float *d = static_cast<float *>(ddata);
        for (size_t i = 0; i < dn; i++) {
            d[i] = HalfToFloat(s[i]);
        }
        return true;
    }
    if (sdt == ddt && sdt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT16)) {
        memcpy(ddata, sdata, dn * sizeof(uint16_t));
        return true;
    }
    *err = "dtype_unsupported:" + std::to_string(sdt) + "->" + std::to_string(ddt);
    return false;
}

bool FillFloatTensor(OH_AI_TensorHandle t, float v)
{
    int dt = static_cast<int>(OH_AI_TensorGetDataType(t));
    size_t n = OH_AI_TensorGetElementNum(t);
    void *d = OH_AI_TensorGetMutableData(t);
    if (d == nullptr) {
        return false;
    }
    if (dt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32)) {
        float *p = static_cast<float *>(d);
        for (size_t i = 0; i < n; i++) {
            p[i] = v;
        }
        return true;
    }
    if (dt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT16)) {
        uint16_t hv = FloatToHalf(v);
        uint16_t *p = static_cast<uint16_t *>(d);
        for (size_t i = 0; i < n; i++) {
            p[i] = hv;
        }
        return true;
    }
    if (dt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_INT32)) {
        int32_t *p = static_cast<int32_t *>(d);
        for (size_t i = 0; i < n; i++) {
            p[i] = static_cast<int32_t>(v);
        }
        return true;
    }
    return false;
}

std::string RunChain(const char *dir, const std::string &mode)
{
    std::string out;
    char buf[512];
    const int K = 7;
    snprintf(buf, sizeof(buf), "chain mode=%s dir=%s", mode.c_str(), dir);
    out += buf;
    LogI(out.c_str());

    OH_AI_ContextHandle ctxs[K] = {nullptr};
    OH_AI_ModelHandle models[K] = {nullptr};
    bool ok = true;
    for (int i = 0; i < K && ok; i++) {
        std::string path = std::string(dir) + "/sv_chunk" + std::to_string(i) + ".ms";
        OH_AI_ContextHandle ctx = OH_AI_ContextCreate();
        if (ctx == nullptr) {
            out += "|ctx_fail@" + std::to_string(i);
            ok = false;
            break;
        }
        OH_AI_DeviceInfoHandle dev = MakeNnrtDevice(mode, nullptr);
        if (dev == nullptr) {
            out += "|dev_fail@" + std::to_string(i);
            OH_AI_ContextDestroy(&ctx);
            ok = false;
            break;
        }
        OH_AI_ContextAddDeviceInfo(ctx, dev);
        OH_AI_ModelHandle model = OH_AI_ModelCreate();
        if (model == nullptr) {
            out += "|model_create_fail@" + std::to_string(i);
            OH_AI_ContextDestroy(&ctx);
            ok = false;
            break;
        }
        long long tb = NowMs();
        OH_AI_Status st = OH_AI_ModelBuildFromFile(model, path.c_str(), OH_AI_MODELTYPE_MINDIR, ctx);
        long long buildMs = NowMs() - tb;
        snprintf(buf, sizeof(buf), "|b%d=%d:%lldms", i, static_cast<int>(st), buildMs);
        out += buf;
        LogI(out.c_str());
        ctxs[i] = ctx;
        models[i] = model;
        if (st != OH_AI_STATUS_SUCCESS) {
            ok = false;
            break;
        }
        OH_AI_TensorHandleArray ins = OH_AI_ModelGetInputs(model);
        OH_AI_TensorHandleArray outs = OH_AI_ModelGetOutputs(model);
        std::string d = "|io" + std::to_string(i) + " in=";
        for (size_t k = 0; k < ins.handle_num; k++) {
            d += (k == 0 ? "" : ",") + TensorDesc(ins.handle_list[k]);
        }
        d += " out=";
        for (size_t k = 0; k < outs.handle_num; k++) {
            d += (k == 0 ? "" : ",") + TensorDesc(outs.handle_list[k]);
        }
        out += d;
        LogI(d.c_str());
        if (ins.handle_num == 0 || outs.handle_num == 0) {
            out += "|io_empty@" + std::to_string(i);
            ok = false;
            break;
        }
    }

    if (ok) {
        for (int pass = 0; pass < 2 && ok; pass++) {
            long long chainT0 = NowMs();
            OH_AI_TensorHandle hiddenSrc = nullptr;
            int chunkMs[K] = {0};
            for (int i = 0; i < K && ok; i++) {
                OH_AI_ModelHandle model = models[i];
                OH_AI_TensorHandleArray ins = OH_AI_ModelGetInputs(model);
                if (i == 0) {
                    OH_AI_TensorHandle tx = FindTensorByName(ins, "x");
                    OH_AI_TensorHandle tlang = FindTensorByName(ins, "language");
                    OH_AI_TensorHandle ttn = FindTensorByName(ins, "text_norm");
                    if (tx == nullptr || tlang == nullptr || ttn == nullptr) {
                        out += "|in0_name_fail";
                        ok = false;
                        break;
                    }
                    if (OH_AI_TensorGetDataType(tx) != static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32)) {
                        out += "|x_dtype_fail";
                        ok = false;
                        break;
                    }
                    size_t nx = OH_AI_TensorGetElementNum(tx);
                    float *px = static_cast<float *>(OH_AI_TensorGetMutableData(tx));
                    for (size_t k = 0; k < nx; k++) {
                        px[k] = 0.5f * sinf(0.001f * static_cast<float>(k));
                    }
                    if (!FillFloatTensor(tlang, 0.0f) || !FillFloatTensor(ttn, 14.0f)) {
                        out += "|in0_fill_fail";
                        ok = false;
                        break;
                    }
                } else {
                    OH_AI_TensorHandle th = FindTensorByName(ins, "hidden_in");
                    OH_AI_TensorHandle tm = FindTensorByName(ins, "mask1_in");
                    if (th == nullptr || tm == nullptr) {
                        out += "|in_missing@" + std::to_string(i);
                        ok = false;
                        break;
                    }
                    std::string cerr;
                    if (hiddenSrc == nullptr || !CopyTensorData(hiddenSrc, th, &cerr)) {
                        out += "|hidden_copy_fail@" + std::to_string(i) + ":" + cerr;
                        ok = false;
                        break;
                    }
                    if (!FillFloatTensor(tm, 1.0f)) {
                        out += "|mask_fill_fail@" + std::to_string(i);
                        ok = false;
                        break;
                    }
                }
                OH_AI_TensorHandleArray outs;
                memset(&outs, 0, sizeof(outs));
                long long tr = NowMs();
                OH_AI_Status st = OH_AI_ModelPredict(model, ins, &outs, nullptr, nullptr);
                int ms = static_cast<int>(NowMs() - tr);
                chunkMs[i] = ms;
                if (st != OH_AI_STATUS_SUCCESS) {
                    snprintf(buf, sizeof(buf), "|p%d_%lld=%d:%dms", i, static_cast<long long>(pass),
                             static_cast<int>(st), ms);
                    out += buf;
                    ok = false;
                    break;
                }
                if (i < K - 1) {
                    hiddenSrc = FindTensorByName(outs, "hidden_out");
                    if (hiddenSrc == nullptr) {
                        out += "|out_hidden_fail@" + std::to_string(i);
                        ok = false;
                        break;
                    }
                } else {
                    OH_AI_TensorHandle logits = FindTensorByName(outs, "logits");
                    if (logits == nullptr) {
                        out += "|out_logits_fail";
                        ok = false;
                        break;
                    }
                    int dt = static_cast<int>(OH_AI_TensorGetDataType(logits));
                    size_t n = OH_AI_TensorGetElementNum(logits);
                    double sum = 0.0;
                    float mx = -1e30f;
                    float mn = 1e30f;
                    int finite = 1;
                    int nz = 0;
                    size_t argmax = 0;
                    float best = -1e30f;
                    if (dt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT32)) {
                        const float *p = static_cast<const float *>(OH_AI_TensorGetData(logits));
                        size_t step = n > 4096 ? n / 4096 : 1;
                        for (size_t k = 0; k < n; k++) {
                            float v = p[k];
                            if (!std::isfinite(v)) {
                                finite = 0;
                            }
                            if (v != 0.0f) {
                                nz++;
                            }
                            if (v > best) {
                                best = v;
                                argmax = k;
                            }
                            if ((k % step) == 0) {
                                sum += v;
                                if (v > mx) mx = v;
                                if (v < mn) mn = v;
                            }
                        }
                    } else if (dt == static_cast<int>(OH_AI_DATATYPE_NUMBERTYPE_FLOAT16)) {
                        const uint16_t *p = static_cast<const uint16_t *>(OH_AI_TensorGetData(logits));
                        for (size_t k = 0; k < n; k++) {
                            float v = HalfToFloat(p[k]);
                            if (!std::isfinite(v)) {
                                finite = 0;
                            }
                            if (v != 0.0f) {
                                nz++;
                            }
                            if (v > best) {
                                best = v;
                                argmax = k;
                            }
                            sum += v;
                            if (v > mx) mx = v;
                            if (v < mn) mn = v;
                        }
                    } else {
                        out += "|logits_dtype_unknown:" + std::to_string(dt);
                        ok = false;
                        break;
                    }
                    snprintf(buf, sizeof(buf),
                             "|pass%d=%lldms chunks=%d,%d,%d,%d,%d,%d,%d logits=%s dt=%d sum=%.1f max=%.3f min=%.3f argmax=%zu val=%.3f finite=%d nz=%d",
                             pass, static_cast<long long>(NowMs() - chainT0),
                             chunkMs[0], chunkMs[1], chunkMs[2], chunkMs[3], chunkMs[4], chunkMs[5], chunkMs[6],
                             ShapeStr(logits).c_str(), dt, sum, mx, mn, argmax, best, finite, nz);
                    out += buf;
                    LogI(out.c_str());
                }
            }
        }
    }

    for (int i = 0; i < K; i++) {
        if (models[i] != nullptr) {
            OH_AI_ModelDestroy(&models[i]);
        }
        if (ctxs[i] != nullptr) {
            OH_AI_ContextDestroy(&ctxs[i]);
        }
    }
    out += ok ? "|CHAIN_OK" : "|CHAIN_FAIL";
    LogI(out.c_str());
    return out;
}

struct ChainAsyncWork {
    napi_env env;
    napi_async_work work;
    napi_deferred deferred;
    std::string dir;
    std::string mode;
    std::string result;
};

void ChainExecute(napi_env env, void *data)
{
    (void)env;
    ChainAsyncWork *w = static_cast<ChainAsyncWork *>(data);
    w->result = RunChain(w->dir.c_str(), w->mode);
}

void ChainComplete(napi_env env, napi_status status, void *data)
{
    ChainAsyncWork *w = static_cast<ChainAsyncWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "chain_async_status=" + std::to_string(static_cast<int>(status));
        napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    } else {
        napi_create_string_utf8(env, w->result.c_str(), w->result.size(), &res);
    }
    napi_resolve_deferred(env, w->deferred, res);
    napi_delete_async_work(env, w->work);
    delete w;
}

napi_value ChainNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char dir[1024] = {0};
    char mode[64] = {0};
    size_t len = 0;
    if (argc >= 1) {
        napi_get_value_string_utf8(env, args[0], dir, sizeof(dir), &len);
    }
    if (argc >= 2) {
        napi_get_value_string_utf8(env, args[1], mode, sizeof(mode), &len);
    }
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    ChainAsyncWork *w = new ChainAsyncWork();
    w->env = env;
    w->deferred = deferred;
    w->dir = std::string(dir);
    w->mode = std::string(mode);
    if (w->mode.empty()) {
        w->mode = "bytype";
    }
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengMsChain", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, ChainExecute, ChainComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

napi_value ProbeNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char path[1024] = {0};
    char mode[64] = {0};
    size_t len = 0;
    if (argc >= 1) {
        napi_get_value_string_utf8(env, args[0], path, sizeof(path), &len);
    }
    if (argc >= 2) {
        napi_get_value_string_utf8(env, args[1], mode, sizeof(mode), &len);
    }
    std::string res = RunModel(path, std::string(mode));
    LogI(res.c_str());
    napi_value ret;
    napi_create_string_utf8(env, res.c_str(), res.size(), &ret);
    return ret;
}

}  // namespace

// 本文件与 aac_export.cpp 共用 taoaac NAPI 模块：这里仅在导出对象上追加 msliteProbe。
extern "C" void RegisterTaoMslite(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"msliteProbe", nullptr, ProbeNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"msliteChain", nullptr, ChainNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}