/*
 * #251 CANN Kit 离线模型（.om）NPU 推理试验：
 * OMG(DDK-tools-next-5.1.1.1) 把 SenseVoice 7 段 ONNX 转成 .om；
 * 真机上用 NNRt OfflineModel + HIAI_F 设备编译/执行，链式跑完整模型。
 * 仅用于调试钩子（localtest cannprobe / cannchain），不改动生产 CPU 转写链路。
 */
#include <napi/native_api.h>
#include <hilog/log.h>
#include "neural_network_runtime/neural_network_core.h"
#include "CANNKit/hiai_options.h"
#include "CANNKit/hiai_helper.h"

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fstream>
#include <mutex>
#include <string>
#include <sys/stat.h>
#include <thread>
#include <vector>

#include "sv_frontend.h"

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_CANN"

void LogI(const std::string &s)
{
    OH_LOG_INFO(LOG_APP, "[%{public}s] %{public}s", LOG_TAG, s.c_str());
}

long long NowMs()
{
    using namespace std::chrono;
    return duration_cast<milliseconds>(steady_clock::now().time_since_epoch()).count();
}

// #259 真机内存观测：加载/推理后记录进程 RSS/HWM，用于评估 404+T128 双模型常驻的占用。
std::string ProcMem()
{
    std::ifstream f("/proc/self/status");
    std::string line;
    std::string rss = "?";
    std::string hwm = "?";
    while (std::getline(f, line)) {
        if (line.compare(0, 6, "VmRSS:") == 0) {
            rss = line.substr(6);
            while (!rss.empty() && (rss[0] == ' ' || rss[0] == '\t')) {
                rss.erase(rss.begin());
            }
        } else if (line.compare(0, 6, "VmHWM:") == 0) {
            hwm = line.substr(6);
            while (!hwm.empty() && (hwm[0] == ' ' || hwm[0] == '\t')) {
                hwm.erase(hwm.begin());
            }
        }
    }
    return " rss=" + rss + " hwm=" + hwm;
}

// #256 NPU 加载选项（由 npuInit 第三参传入；空串=生产默认 "nocompat,par"）。只影响加载方式，不改动模型数值：
//   nocompat=跳过 HMS_HiAICompatibility_CheckFromFile（它会整读 126MB×7，每段多 ~600ms；不兼容时 Build 自会失败回退 CPU）
//   par=7 段 OM 并行构造（IO/执行器构造重叠，8.3s→3.7s；失败自动退回串行）
//   f16=允许 FP16 推理（实测对本机离线 OM 无效）  extreme=OH_NN_PERFORMANCE_EXTREME（实测无变化）  buf=buffer 方式构造
std::string gFlags;

bool HasFlag(const char *f)
{
    return gFlags.find(f) != std::string::npos;
}

const char *DtName(int dt)
{
    switch (dt) {
        case OH_NN_FLOAT32: return "f32";
        case OH_NN_FLOAT16: return "f16";
        case OH_NN_INT32: return "i32";
        case OH_NN_INT64: return "i64";
        case OH_NN_UINT8: return "u8";
        case OH_NN_BOOL: return "bool";
        default: return "?";
    }
}

std::string DescStr(const NN_TensorDesc *desc)
{
    char buf[320];
    const char *name = "?";
    OH_NNTensorDesc_GetName(desc, &name);
    int32_t *shape = nullptr;
    size_t shapeLen = 0;
    OH_NNTensorDesc_GetShape(desc, &shape, &shapeLen);
    OH_NN_DataType dt = OH_NN_FLOAT32;
    OH_NNTensorDesc_GetDataType(desc, &dt);
    OH_NN_Format fmt = OH_NN_FORMAT_NCHW;
    OH_NNTensorDesc_GetFormat(desc, &fmt);
    size_t elems = 0;
    size_t bytes = 0;
    OH_NNTensorDesc_GetElementCount(desc, &elems);
    OH_NNTensorDesc_GetByteSize(desc, &bytes);
    std::string sh;
    for (size_t i = 0; i < shapeLen && shape != nullptr; i++) {
        sh += (i == 0 ? "" : "x") + std::to_string(shape[i]);
    }
    snprintf(buf, sizeof(buf), "%s:%s:%s(%d):elems=%zu:bytes=%zu:fmt=%d",
             name != nullptr ? name : "?", sh.c_str(), DtName(static_cast<int>(dt)), static_cast<int>(dt),
             elems, bytes, static_cast<int>(fmt));
    return std::string(buf);
}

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

bool FillScalar(NN_Tensor *t, int dt, float v)
{
    size_t bytes = 0;
    if (OH_NNTensor_GetSize(t, &bytes) != OH_NN_SUCCESS || bytes == 0) {
        return false;
    }
    void *data = OH_NNTensor_GetDataBuffer(t);
    if (data == nullptr) {
        return false;
    }
    if (dt == OH_NN_FLOAT32) {
        float *p = static_cast<float *>(data);
        size_t n = bytes / sizeof(float);
        for (size_t i = 0; i < n; i++) {
            p[i] = v;
        }
        return true;
    }
    if (dt == OH_NN_FLOAT16) {
        uint16_t hv = FloatToHalf(v);
        uint16_t *p = static_cast<uint16_t *>(data);
        size_t n = bytes / sizeof(uint16_t);
        for (size_t i = 0; i < n; i++) {
            p[i] = hv;
        }
        return true;
    }
    if (dt == OH_NN_INT32) {
        int32_t *p = static_cast<int32_t *>(data);
        size_t n = bytes / sizeof(int32_t);
        for (size_t i = 0; i < n; i++) {
            p[i] = static_cast<int32_t>(v);
        }
        return true;
    }
    if (dt == OH_NN_INT64) {
        int64_t *p = static_cast<int64_t *>(data);
        size_t n = bytes / sizeof(int64_t);
        for (size_t i = 0; i < n; i++) {
            p[i] = static_cast<int64_t>(v);
        }
        return true;
    }
    return false;
}

// 把 src 张量数据拷入 dst；允许 f32<->f16 转换（其余同类型 memcpy）。
bool CopyTensor(NN_Tensor *src, int sdt, NN_Tensor *dst, int ddt, std::string *err)
{
    size_t sbytes = 0;
    size_t dbytes = 0;
    OH_NNTensor_GetSize(src, &sbytes);
    OH_NNTensor_GetSize(dst, &dbytes);
    const void *sdata = OH_NNTensor_GetDataBuffer(src);
    void *ddata = OH_NNTensor_GetDataBuffer(dst);
    if (sdata == nullptr || ddata == nullptr) {
        *err = "buf_null";
        return false;
    }
    if (sdt == ddt) {
        if (sbytes != dbytes) {
            *err = "byte_mismatch:" + std::to_string(sbytes) + "!=" + std::to_string(dbytes);
            return false;
        }
        memcpy(ddata, sdata, sbytes);
        return true;
    }
    if (sdt == OH_NN_FLOAT32 && ddt == OH_NN_FLOAT16) {
        if (sbytes / 4 != dbytes / 2) {
            *err = "elem_mismatch_f32_f16";
            return false;
        }
        const float *s = static_cast<const float *>(sdata);
        uint16_t *d = static_cast<uint16_t *>(ddata);
        for (size_t i = 0; i < dbytes / 2; i++) {
            d[i] = FloatToHalf(s[i]);
        }
        return true;
    }
    if (sdt == OH_NN_FLOAT16 && ddt == OH_NN_FLOAT32) {
        if (sbytes / 2 != dbytes / 4) {
            *err = "elem_mismatch_f16_f32";
            return false;
        }
        const uint16_t *s = static_cast<const uint16_t *>(sdata);
        float *d = static_cast<float *>(ddata);
        for (size_t i = 0; i < dbytes / 4; i++) {
            d[i] = HalfToFloat(s[i]);
        }
        return true;
    }
    *err = std::string("dtype_unsupported:") + DtName(sdt) + "->" + DtName(ddt);
    return false;
}

struct ChunkRunner {
    OH_NNExecutor *exec = nullptr;
    size_t inCount = 0;
    size_t outCount = 0;
    NN_TensorDesc *inDesc[4] = {nullptr, nullptr, nullptr, nullptr};
    NN_Tensor *inT[4] = {nullptr, nullptr, nullptr, nullptr};
    NN_TensorDesc *outDesc[4] = {nullptr, nullptr, nullptr, nullptr};
    NN_Tensor *outT[4] = {nullptr, nullptr, nullptr, nullptr};
    int inDt[4] = {0, 0, 0, 0};
    int outDt[4] = {0, 0, 0, 0};
    std::string inName[4];
    std::string outName[4];
    std::vector<uint8_t> modelBuf;  // buffer 模式时保持模型内存存活
    std::string ioDesc;

    void Destroy()
    {
        for (size_t i = 0; i < inCount && i < 4; i++) {
            if (inT[i] != nullptr) OH_NNTensor_Destroy(&inT[i]);
            if (inDesc[i] != nullptr) OH_NNTensorDesc_Destroy(&inDesc[i]);
        }
        for (size_t i = 0; i < outCount && i < 4; i++) {
            if (outT[i] != nullptr) OH_NNTensor_Destroy(&outT[i]);
            if (outDesc[i] != nullptr) OH_NNTensorDesc_Destroy(&outDesc[i]);
        }
        if (exec != nullptr) OH_NNExecutor_Destroy(&exec);
        inCount = 0;
        outCount = 0;
        modelBuf.clear();
        modelBuf.shrink_to_fit();
    }

    int FindIn(const char *name) const
    {
        for (size_t i = 0; i < inCount && i < 4; i++) {
            if (inName[i] == name) return static_cast<int>(i);
        }
        return -1;
    }

    int FindOut(const char *name) const
    {
        for (size_t i = 0; i < outCount && i < 4; i++) {
            if (outName[i] == name) return static_cast<int>(i);
        }
        return -1;
    }
};

size_t FindHiaiDevice(std::string *names)
{
    const size_t *ids = nullptr;
    uint32_t cnt = 0;
    OH_NN_ReturnCode rc = OH_NNDevice_GetAllDevicesID(&ids, &cnt);
    if (rc != OH_NN_SUCCESS || ids == nullptr) {
        *names = "enum_fail:" + std::to_string(static_cast<int>(rc));
        return 0;
    }
    size_t found = 0;
    for (uint32_t i = 0; i < cnt; i++) {
        const char *name = nullptr;
        OH_NNDevice_GetName(ids[i], &name);
        *names += (i == 0 ? "" : "|") + std::to_string(i) + ":" + (name != nullptr ? name : "?") +
                  ":" + std::to_string(ids[i]);
        if (name != nullptr && strcmp(name, "HIAI_F") == 0) {
            found = ids[i];
        }
    }
    return found;
}

bool ReadFileBuf(const std::string &path, std::vector<uint8_t> *buf, std::string *err)
{
    std::ifstream f(path, std::ios::binary | std::ios::ate);
    if (!f) {
        *err = "open_fail";
        return false;
    }
    std::streamsize sz = f.tellg();
    if (sz <= 0) {
        *err = "size_zero";
        return false;
    }
    f.seekg(0, std::ios::beg);
    buf->resize(static_cast<size_t>(sz));
    if (!f.read(reinterpret_cast<char *>(buf->data()), sz)) {
        *err = "read_fail";
        return false;
    }
    return true;
}

bool LoadChunk(const std::string &path, const std::string &mode, size_t deviceId, ChunkRunner *r,
               std::string *log)
{
    char buf[512];
    memset(r, 0, 0);  // no-op; fields already initialized
    const bool useBuf = mode.find("buffer") != std::string::npos || HasFlag("buf");
    OH_NNCompilation *comp = nullptr;
    const long long t0 = NowMs();
    if (useBuf) {
        std::string rerr;
        if (!ReadFileBuf(path, &r->modelBuf, &rerr)) {
            *log += "|read_fail:" + rerr;
            return false;
        }
        HiAI_Compatibility compat = HMS_HiAICompatibility_CheckFromBuffer(r->modelBuf.data(), r->modelBuf.size());
        snprintf(buf, sizeof(buf), "|buf=%zu:compat=%d", r->modelBuf.size(), static_cast<int>(compat));
        *log += buf;
        comp = OH_NNCompilation_ConstructWithOfflineModelBuffer(r->modelBuf.data(), r->modelBuf.size());
    } else {
        if (!HasFlag("nocompat")) {
            HiAI_Compatibility compat = HMS_HiAICompatibility_CheckFromFile(path.c_str());
            snprintf(buf, sizeof(buf), "|compat=%d", static_cast<int>(compat));
            *log += buf;
        }
        comp = OH_NNCompilation_ConstructWithOfflineModelFile(path.c_str());
    }
    if (comp == nullptr) {
        *log += "|comp_null";
        return false;
    }
    OH_NN_ReturnCode rc = OH_NNCompilation_SetDevice(comp, deviceId);
    snprintf(buf, sizeof(buf), "|setdev=%d", static_cast<int>(rc));
    *log += buf;
    rc = OH_NNCompilation_SetPerformanceMode(comp,
        HasFlag("extreme") ? OH_NN_PERFORMANCE_EXTREME : OH_NN_PERFORMANCE_HIGH);
    snprintf(buf, sizeof(buf), "|perf=%d", static_cast<int>(rc));
    *log += buf;
    rc = OH_NNCompilation_EnableFloat16(comp, HasFlag("f16"));
    snprintf(buf, sizeof(buf), "|f16=%d", static_cast<int>(rc));
    *log += buf;
    if (mode.find("origin") != std::string::npos) {
        rc = HMS_HiAIOptions_SetFormatMode(comp, HIAI_FORMAT_MODE_ORIGIN);
        *log += "|fmt_origin=" + std::to_string(static_cast<int>(rc));
    }
    if (mode.find("nchw") != std::string::npos) {
        rc = HMS_HiAIOptions_SetFormatMode(comp, HIAI_FORMAT_MODE_NCHW);
        *log += "|fmt_nchw=" + std::to_string(static_cast<int>(rc));
    }
    if (mode.find("npuonly") != std::string::npos) {
        HiAI_ExecuteDevice devs[1] = {HIAI_EXECUTE_DEVICE_NPU};
        rc = HMS_HiAIOptions_SetModelDeviceOrder(comp, devs, 1);
        *log += "|devorder=" + std::to_string(static_cast<int>(rc));
    }
    if (mode.find("fb_off") != std::string::npos) {
        rc = HMS_HiAIOptions_SetFallbackMode(comp, HIAI_FALLBACK_DISABLED);
        *log += "|fb_off=" + std::to_string(static_cast<int>(rc));
    }
    if (mode.find("fb_on") != std::string::npos) {
        rc = HMS_HiAIOptions_SetFallbackMode(comp, HIAI_FALLBACK_ENABLED);
        *log += "|fb_on=" + std::to_string(static_cast<int>(rc));
    }
    if (HasFlag("dynstat")) {
        // #260 动态 shape 编译选项：OMG dynamic_dims 产出的多 profile OM 需要显式开启“编译前可变shape”，
        // 否则设备 FMK 走 StaticShapeBuildModel 并失败（graph_serializer dstAnchor null）。
        rc = HMS_HiAIOptions_SetDynamicShapeStatus(comp, HIAI_DYNAMIC_SHAPE_ENABLED);
        *log += "|dynstat=" + std::to_string(static_cast<int>(rc));
        rc = HMS_HiAIOptions_SetDynamicShapeMaxCache(comp, 8);
        *log += "|dynmax=" + std::to_string(static_cast<int>(rc));
        rc = HMS_HiAIOptions_SetDynamicShapeCacheMode(comp,
            HasFlag("dynloaded") ? HIAI_DYNAMIC_SHAPE_CACHE_LOADED_MODEL : HIAI_DYNAMIC_SHAPE_CACHE_BUILT_MODEL);
        *log += "|dyncache=" + std::to_string(static_cast<int>(rc));
        if (HasFlag("dynshapes")) {
            const int T = HasFlag("dt64") ? 64 : (HasFlag("dt128") ? 128 : (HasFlag("dt256") ? 256 : 404));
            const int32_t sh0[3] = {1, T, 512};
            const int32_t sh1[3] = {1, 1, T};
            NN_TensorDesc *ds[2] = {OH_NNTensorDesc_Create(), OH_NNTensorDesc_Create()};
            int r0 = -1, r1 = -1, r2 = -1, r3 = -1;
            if (ds[0] != nullptr && ds[1] != nullptr) {
                r0 = OH_NNTensorDesc_SetName(ds[0], "hidden_in");
                r1 = OH_NNTensorDesc_SetName(ds[1], "mask1_in");
                r2 = OH_NNTensorDesc_SetShape(ds[0], sh0, 3);
                r2 |= OH_NNTensorDesc_SetShape(ds[1], sh1, 3);
                r3 = OH_NNTensorDesc_SetDataType(ds[0], OH_NN_FLOAT32);
                r3 |= OH_NNTensorDesc_SetDataType(ds[1], OH_NN_FLOAT32);
                rc = HMS_HiAIOptions_SetInputTensorShapes(comp, ds, 2);
                *log += "|dynshapes(T=" + std::to_string(T) + ")=" + std::to_string(static_cast<int>(rc)) +
                        ":set=" + std::to_string(r0) + "," + std::to_string(r1) + "," +
                        std::to_string(r2) + "," + std::to_string(r3);
            } else {
                *log += "|dynshapes_desc_null";
            }
            for (int di = 0; di < 2; di++) if (ds[di] != nullptr) OH_NNTensorDesc_Destroy(&ds[di]);
        }
    }
    const long long tb = NowMs();
    snprintf(buf, sizeof(buf), "|ctor=%lldms", tb - t0);
    *log += buf;
    rc = OH_NNCompilation_Build(comp);
    snprintf(buf, sizeof(buf), "|build=%d:%lldms", static_cast<int>(rc), NowMs() - tb);
    *log += buf;
    if (rc != OH_NN_SUCCESS) {
        OH_NNCompilation_Destroy(&comp);
        return false;
    }
    const long long te = NowMs();
    r->exec = OH_NNExecutor_Construct(comp);
    OH_NNCompilation_Destroy(&comp);
    if (r->exec == nullptr) {
        *log += "|exec_null";
        return false;
    }
    snprintf(buf, sizeof(buf), "|exec=%lldms", NowMs() - te);
    *log += buf;
    OH_NNExecutor_GetInputCount(r->exec, &r->inCount);
    OH_NNExecutor_GetOutputCount(r->exec, &r->outCount);
    if (r->inCount > 4 || r->outCount > 4) {
        *log += "|count_over";
        return false;
    }
    r->ioDesc += "|in=";
    for (size_t i = 0; i < r->inCount; i++) {
        r->inDesc[i] = OH_NNExecutor_CreateInputTensorDesc(r->exec, i);
        if (r->inDesc[i] == nullptr) {
            *log += "|indesc_null";
            return false;
        }
        r->ioDesc += (i == 0 ? "" : ",") + DescStr(r->inDesc[i]);
        const char *nm = nullptr;
        OH_NNTensorDesc_GetName(r->inDesc[i], &nm);
        r->inName[i] = nm != nullptr ? nm : "";
        OH_NN_DataType dt = OH_NN_FLOAT32;
        OH_NNTensorDesc_GetDataType(r->inDesc[i], &dt);
        r->inDt[i] = static_cast<int>(dt);
        size_t bytes = 0;
        OH_NNTensorDesc_GetByteSize(r->inDesc[i], &bytes);
        r->inT[i] = OH_NNTensor_Create(deviceId, r->inDesc[i]);
        if (r->inT[i] == nullptr) {
            r->inT[i] = OH_NNTensor_CreateWithSize(deviceId, r->inDesc[i], bytes);
        }
        if (r->inT[i] == nullptr) {
            *log += "|intensor_null@" + std::to_string(i);
            return false;
        }
    }
    r->ioDesc += "|out=";
    for (size_t i = 0; i < r->outCount; i++) {
        r->outDesc[i] = OH_NNExecutor_CreateOutputTensorDesc(r->exec, i);
        if (r->outDesc[i] == nullptr) {
            *log += "|outdesc_null";
            return false;
        }
        r->ioDesc += (i == 0 ? "" : ",") + DescStr(r->outDesc[i]);
        const char *nm = nullptr;
        OH_NNTensorDesc_GetName(r->outDesc[i], &nm);
        r->outName[i] = nm != nullptr ? nm : "";
        OH_NN_DataType dt = OH_NN_FLOAT32;
        OH_NNTensorDesc_GetDataType(r->outDesc[i], &dt);
        r->outDt[i] = static_cast<int>(dt);
        size_t bytes = 0;
        OH_NNTensorDesc_GetByteSize(r->outDesc[i], &bytes);
        r->outT[i] = OH_NNTensor_Create(deviceId, r->outDesc[i]);
        if (r->outT[i] == nullptr) {
            r->outT[i] = OH_NNTensor_CreateWithSize(deviceId, r->outDesc[i], bytes);
        }
        if (r->outT[i] == nullptr) {
            *log += "|outtensor_null@" + std::to_string(i);
            return false;
        }
    }
    *log += "|total=" + std::to_string(NowMs() - t0) + "ms";
    return true;
}

bool RunSyncOnce(ChunkRunner *r, int *ms, std::string *err)
{
    NN_Tensor *ins[4] = {nullptr, nullptr, nullptr, nullptr};
    NN_Tensor *outs[4] = {nullptr, nullptr, nullptr, nullptr};
    for (size_t i = 0; i < r->inCount; i++) ins[i] = r->inT[i];
    for (size_t i = 0; i < r->outCount; i++) outs[i] = r->outT[i];
    const long long t0 = NowMs();
    OH_NN_ReturnCode rc = OH_NNExecutor_RunSync(r->exec, ins, r->inCount, outs, r->outCount);
    *ms = static_cast<int>(NowMs() - t0);
    if (rc != OH_NN_SUCCESS) {
        *err = "run_rc=" + std::to_string(static_cast<int>(rc));
        return false;
    }
    return true;
}

bool FillChunk0Inputs(ChunkRunner *r, std::string *err)
{
    int ix = r->FindIn("x");
    int ixc = r->FindIn("x_cat");
    if (ixc >= 0) {
        if (r->inDt[ixc] == OH_NN_FLOAT32) {
            size_t bytes = 0;
            OH_NNTensor_GetSize(r->inT[ixc], &bytes);
            float *px = static_cast<float *>(OH_NNTensor_GetDataBuffer(r->inT[ixc]));
            for (size_t k = 0; k < bytes / sizeof(float); k++) {
                px[k] = 0.5f * sinf(0.001f * static_cast<float>(k));
            }
        } else if (r->inDt[ixc] == OH_NN_FLOAT16) {
            size_t bytes = 0;
            OH_NNTensor_GetSize(r->inT[ixc], &bytes);
            uint16_t *px = static_cast<uint16_t *>(OH_NNTensor_GetDataBuffer(r->inT[ixc]));
            for (size_t k = 0; k < bytes / sizeof(uint16_t); k++) {
                px[k] = FloatToHalf(0.5f * sinf(0.001f * static_cast<float>(k)));
            }
        } else {
            *err = std::string("xcat_dtype=") + DtName(r->inDt[ixc]);
            return false;
        }
        return true;
    }
    int ilang = r->FindIn("language");
    int itn = r->FindIn("text_norm");
    if (ix < 0 || ilang < 0 || itn < 0) {
        *err = "in_names_missing";
        return false;
    }
    if (r->inDt[ix] == OH_NN_FLOAT32) {
        size_t bytes = 0;
        OH_NNTensor_GetSize(r->inT[ix], &bytes);
        float *px = static_cast<float *>(OH_NNTensor_GetDataBuffer(r->inT[ix]));
        for (size_t k = 0; k < bytes / sizeof(float); k++) {
            px[k] = 0.5f * sinf(0.001f * static_cast<float>(k));
        }
    } else if (r->inDt[ix] == OH_NN_FLOAT16) {
        size_t bytes = 0;
        OH_NNTensor_GetSize(r->inT[ix], &bytes);
        uint16_t *px = static_cast<uint16_t *>(OH_NNTensor_GetDataBuffer(r->inT[ix]));
        for (size_t k = 0; k < bytes / sizeof(uint16_t); k++) {
            px[k] = FloatToHalf(0.5f * sinf(0.001f * static_cast<float>(k)));
        }
    } else {
        *err = std::string("x_dtype=") + DtName(r->inDt[ix]);
        return false;
    }
    if (!FillScalar(r->inT[ilang], r->inDt[ilang], 0.0f) ||
        !FillScalar(r->inT[itn], r->inDt[itn], 14.0f)) {
        *err = "prompt_fill_fail";
        return false;
    }
    return true;
}

bool FeedChunkNext(ChunkRunner *prev, ChunkRunner *cur, std::string *err)
{
    int ph = prev->FindOut("hidden_out");
    int ch = cur->FindIn("hidden_in");
    int cm = cur->FindIn("mask1_in");
    if (ph < 0 || ch < 0 || cm < 0) {
        *err = "io_names_missing";
        return false;
    }
    if (!CopyTensor(prev->outT[ph], prev->outDt[ph], cur->inT[ch], cur->inDt[ch], err)) {
        return false;
    }
    if (!FillScalar(cur->inT[cm], cur->inDt[cm], 1.0f)) {
        *err = "mask_fill_fail";
        return false;
    }
    return true;
}

void LogitsStats(const ChunkRunner &r, std::string *out)
{
    int li = r.FindOut("logits");
    if (li < 0) {
        *out += "|no_logits";
        return;
    }
    NN_Tensor *t = r.outT[li];
    int dt = r.outDt[li];
    size_t bytes = 0;
    OH_NNTensor_GetSize(t, &bytes);
    const void *data = OH_NNTensor_GetDataBuffer(t);
    size_t elems = (dt == OH_NN_FLOAT32) ? bytes / 4 : ((dt == OH_NN_FLOAT16) ? bytes / 2 : 0);
    if (data == nullptr || elems == 0) {
        *out += "|logits_empty";
        return;
    }
    int finite = 1;
    int nz = 0;
    double sum = 0.0;
    float mx = -1e30f;
    float mn = 1e30f;
    float best = -1e30f;
    size_t argmax = 0;
    const float *pf = static_cast<const float *>(data);
    const uint16_t *ph = static_cast<const uint16_t *>(data);
    size_t step = elems > 8192 ? elems / 8192 : 1;
    for (size_t k = 0; k < elems; k++) {
        float v = (dt == OH_NN_FLOAT32) ? pf[k] : HalfToFloat(ph[k]);
        if (!std::isfinite(v)) finite = 0;
        if (v != 0.0f) nz++;
        if (v > best) { best = v; argmax = k; }
        if ((k % step) == 0) {
            sum += v;
            if (v > mx) mx = v;
            if (v < mn) mn = v;
        }
    }
    char buf[512];
    snprintf(buf, sizeof(buf), "|logits=%s:dt=%s:elems=%zu:finite=%d:nz=%d:sum=%.1f:max=%.3f:min=%.3f:argmax=%zu:val=%.3f",
             DescStr(r.outDesc[li]).c_str(), DtName(dt), elems, finite, nz, sum, mx, mn, argmax, best);
    *out += buf;
}

std::string RunProbe(const char *path, const char *mode)
{
    const char *ver = HMS_HiAI_GetVersion();
    std::string out = std::string("cannProbe mode=") + mode + "|ver=" + (ver != nullptr ? ver : "null");
    std::string names;
    size_t devId = FindHiaiDevice(&names);
    out += "|devs=" + names + "|hiai=" + std::to_string(devId);
    if (devId == 0) {
        out += "|no_hiai";
        LogI(out);
        return out;
    }
    ChunkRunner r;
    std::string log;
    if (!LoadChunk(path, mode, devId, &r, &log)) {
        out += log + "|LOAD_FAIL";
        r.Destroy();
        LogI(out);
        return out;
    }
    out += log + r.ioDesc;
    std::string err;
    if (!FillChunk0Inputs(&r, &err)) {
        out += "|fill_fail:" + err;
        r.Destroy();
        LogI(out);
        return out;
    }
    for (int p = 0; p < 2; p++) {
        int ms = 0;
        if (!RunSyncOnce(&r, &ms, &err)) {
            out += "|p" + std::to_string(p) + "_fail:" + err + ":" + std::to_string(ms) + "ms";
            r.Destroy();
            LogI(out);
            return out;
        }
        out += "|p" + std::to_string(p) + "=" + std::to_string(ms) + "ms";
    }
    LogitsStats(r, &out);
    r.Destroy();
    out += "|PROBE_OK";
    LogI(out);
    return out;
}

std::string RunChain(const char *dir, const char *mode)
{
    const int K = 7;
    const char *ver = HMS_HiAI_GetVersion();
    std::string out = std::string("cannChain mode=") + mode + " dir=" + dir + "|ver=" + (ver != nullptr ? ver : "null");
    std::string names;
    size_t devId = FindHiaiDevice(&names);
    out += "|devs=" + names + "|hiai=" + std::to_string(devId);
    LogI(out);
    if (devId == 0) {
        out += "|no_hiai";
        LogI(out);
        return out;
    }
    ChunkRunner chunks[K];
    bool ok = true;
    const long long tAll = NowMs();
    for (int i = 0; i < K && ok; i++) {
        std::string path = std::string(dir) + "/" +
                          (i == 0 ? std::string("sv_chunk0_cut.om") : ("sv_chunk" + std::to_string(i) + ".om"));
        std::string log;
        const long long t0 = NowMs();
        ok = LoadChunk(path, mode, devId, &chunks[i], &log);
        char buf[512];
        snprintf(buf, sizeof(buf), "|c%d:%lldms", i, NowMs() - t0);
        out += std::string(buf) + log;
        if (i == 0 || i == K - 1 || !ok) {
            out += chunks[i].ioDesc;
        }
        LogI(out);
        if (!ok) {
            out += "|LOAD_FAIL@" + std::to_string(i);
            break;
        }
    }
    out += "|loadTotal=" + std::to_string(NowMs() - tAll) + "ms";
    if (ok) {
        for (int pass = 0; pass < 2 && ok; pass++) {
            int cms[K] = {0};
            const long long tp = NowMs();
            for (int i = 0; i < K && ok; i++) {
                std::string err;
                if (i == 0) {
                    ok = FillChunk0Inputs(&chunks[0], &err);
                    if (!ok) out += "|fill0_fail:" + err;
                } else {
                    ok = FeedChunkNext(&chunks[i - 1], &chunks[i], &err);
                    if (!ok) out += "|feed" + std::to_string(i) + "_fail:" + err;
                }
                if (!ok) break;
                ok = RunSyncOnce(&chunks[i], &cms[i], &err);
                if (!ok) out += "|run" + std::to_string(i) + "_fail:" + err;
            }
            if (ok) {
                char buf[512];
                snprintf(buf, sizeof(buf), "|pass%d=%lldms chunks=%d,%d,%d,%d,%d,%d,%d", pass,
                         NowMs() - tp, cms[0], cms[1], cms[2], cms[3], cms[4], cms[5], cms[6]);
                out += buf;
                LogitsStats(chunks[K - 1], &out);
            }
            LogI(out);
        }
    }
    for (int i = 0; i < K; i++) {
        chunks[i].Destroy();
    }
    out += ok ? "|CHAIN_OK" : "|CHAIN_FAIL";
    LogI(out);
    return out;
}

// #256c 缩放探针：加载 dir 下 sv_chunk0..6.om（帧数由 OM 自身决定，不校验固定 404），
// 用合成常量输入跑 1 次热身 + 5 次计时，逐段返回毫秒，用来判断 NPU 耗时是否随帧数线性缩放。
std::string RunScale(const char *dir, const char *mode)
{
    for (int ci0 = 0; ci0 < 7; ci0++) {
        std::string cp0 = std::string(dir) + "/sv_chunk" + std::to_string(ci0) + ".om";
        chmod(cp0.c_str(), 0666);
    }
    const int K = 7;
    const int WARM = 1;
    const int PASS = 5;
    const char *ver = HMS_HiAI_GetVersion();
    std::string out = std::string("cannScale dir=") + dir + " mode=" + mode + "|ver=" + (ver != nullptr ? ver : "null");
    std::string names;
    size_t devId = FindHiaiDevice(&names);
    out += "|hiai=" + std::to_string(devId);
    if (devId == 0) {
        out += "|no_hiai";
        LogI(out);
        return out;
    }
    gFlags = (mode != nullptr && mode[0] != 0) ? std::string(mode) : std::string("nocompat,par");
    ChunkRunner chunks[K];
    bool ok = true;
    const long long tLoad = NowMs();
    for (int i = 0; i < K && ok; i++) {
        std::string path = std::string(dir) + "/sv_chunk" + std::to_string(i) + ".om";
        std::string log;
        const long long t0 = NowMs();
        ok = LoadChunk(path, "file", devId, &chunks[i], &log);
        out += "|c" + std::to_string(i) + ":" + std::to_string(NowMs() - t0) + "ms";
        LogI(out);
        if (i == 0 && ok) {
            int ix = chunks[0].FindIn("x_cat");
            int im = chunks[0].FindIn("mask1_in");
            int io = chunks[0].FindOut("hidden_out");
            out += "|" + chunks[0].ioDesc;
            if (ix < 0 || im < 0 || io < 0) {
                out += "|c0_io_missing";
                ok = false;
            }
        }
        if (!ok) {
            out += "|load_fail@" + std::to_string(i) + log;
            break;
        }
    }
    out += "|loadMs=" + std::to_string(NowMs() - tLoad);
    LogI(out + "|loaded");
    if (ok) {
        for (size_t i = 1; i < (size_t)K; i++) {
            if (chunks[i].FindIn("hidden_in") < 0 || chunks[i].FindIn("mask1_in") < 0) {
                out += "|c" + std::to_string(i) + "_io_missing";
                ok = false;
                break;
            }
            if (i < (size_t)K - 1 && chunks[i].FindOut("hidden_out") < 0) {
                out += "|c" + std::to_string(i) + "_hidden_out_missing";
                ok = false;
                break;
            }
        }
        if (ok && chunks[K - 1].FindOut("logits") < 0) {
            out += "|c6_logits_missing";
            ok = false;
        }
    }
    if (ok) {
        int passSum[K] = {0};
        for (int p = 0; p < WARM + PASS && ok; p++) {
            LogI("scale_pass_begin=" + std::to_string(p));
            std::string ps;
            int total = 0;
            for (int i = 0; i < K && ok; i++) {
                ChunkRunner &r = chunks[i];
                std::string err;
                if (i == 0) {
                    for (size_t j = 0; j < r.inCount; j++) {
                        bool isMask = r.inName[j].find("mask") != std::string::npos;
                        if (!FillScalar(r.inT[j], r.inDt[j], isMask ? 1.0f : 0.01f)) {
                            err = "fill_fail@" + r.inName[j];
                            ok = false;
                            break;
                        }
                    }
                } else {
                    if (!CopyTensor(chunks[i - 1].outT[chunks[i - 1].FindOut("hidden_out")],
                                    chunks[i - 1].outDt[chunks[i - 1].FindOut("hidden_out")],
                                    r.inT[r.FindIn("hidden_in")], r.inDt[r.FindIn("hidden_in")], &err) ||
                        !FillScalar(r.inT[r.FindIn("mask1_in")], r.inDt[r.FindIn("mask1_in")], 1.0f)) {
                        ok = false;
                    }
                }
                if (!ok) {
                    out += "|fill_fail@" + std::to_string(i) + ":" + err;
                    break;
                }
                int ms = 0;
                LogI("scale_chunk_begin=" + std::to_string(p) + ":" + std::to_string(i));
                if (!RunSyncOnce(&r, &ms, &err)) {
                    out += "|run_fail@" + std::to_string(i) + ":" + err;
                    ok = false;
                    break;
                }
                LogI("scale_chunk_end=" + std::to_string(p) + ":" + std::to_string(i) + "=" + std::to_string(ms) + "ms");
                if (p >= WARM) {
                    passSum[i] += ms;
                    total += ms;
                }
                ps += (i == 0 ? "" : ",") + std::to_string(ms);
            }
            LogI("scale_pass_done=" + std::to_string(p) + ":" + ps);
            if (p >= WARM) {
                char buf[256];
                snprintf(buf, sizeof(buf), "|p%d_total=%d:c=%s", p - WARM, total, ps.c_str());
                out += buf;
            } else if (ok) {
                out += "|warm=" + ps;
                LogI("scale_pass_end=" + std::to_string(p) + ":" + ps);
            }
        }
        if (ok) {
            char buf[256];
            std::string avg;
            int sum = 0;
            for (int i = 0; i < K; i++) {
                int a = passSum[i] / PASS;
                sum += a;
                avg += (i == 0 ? "" : ",") + std::to_string(a);
            }
            snprintf(buf, sizeof(buf), "|avgTotal=%d:avgC=%s", sum, avg.c_str());
            out += buf;
        }
    }
    for (int i = 0; i < K; i++) {
        chunks[i].Destroy();
    }
    out += ok ? "|SCALE_OK" : "|SCALE_FAIL";
    LogI(out);
    return out;
}

// #260 动态形状 OM 研究探针：验证 OMG --dynamic_dims 多 profile OM 的 NNRt 加载、shape 选择与数值一致性。
std::string DimsStr(const size_t *p, size_t n)
{
    std::string s;
    for (size_t i = 0; i < n && p != nullptr; i++) s += (i == 0 ? "" : "x") + std::to_string(p[i]);
    return s;
}

NN_Tensor *CreateTensorShape(ChunkRunner *r, bool isOut, size_t idx, size_t devId, int T, std::string *err)
{
    NN_TensorDesc *d = isOut ? r->outDesc[idx] : r->inDesc[idx];
    int32_t sh[3] = {1, T, 512};
    if (!isOut && r->inName[idx].find("mask") != std::string::npos) {
        sh[1] = 1;
        sh[2] = T;
    }
    OH_NN_ReturnCode rc = OH_NNTensorDesc_SetShape(d, sh, 3);
    if (rc != OH_NN_SUCCESS) {
        *err = "setshape_rc=" + std::to_string(static_cast<int>(rc));
        return nullptr;
    }
    NN_Tensor *t = OH_NNTensor_Create(devId, d);
    if (t == nullptr) {
        size_t bytes = 0;
        OH_NNTensorDesc_GetByteSize(d, &bytes);
        *err = "create_null_bytes=" + std::to_string(bytes);
    }
    return t;
}

void FillPatternTensor(NN_Tensor *t, int dt, const std::string &name)
{
    size_t bytes = 0;
    OH_NNTensor_GetSize(t, &bytes);
    void *data = OH_NNTensor_GetDataBuffer(t);
    if (data == nullptr) return;
    const bool isMask = name.find("mask") != std::string::npos;
    if (dt == OH_NN_FLOAT32) {
        float *p = static_cast<float *>(data);
        const size_t n = bytes / sizeof(float);
        for (size_t k = 0; k < n; k++) p[k] = isMask ? 1.0f : (0.05f * sinf(0.013f * static_cast<float>(k)));
    } else if (dt == OH_NN_FLOAT16) {
        uint16_t *p = static_cast<uint16_t *>(data);
        const size_t n = bytes / sizeof(uint16_t);
        for (size_t k = 0; k < n; k++) {
            p[k] = FloatToHalf(isMask ? 1.0f : (0.05f * sinf(0.013f * static_cast<float>(k))));
        }
    }
}

std::vector<float> ReadTensorFloats(NN_Tensor *t, int dt)
{
    std::vector<float> out;
    size_t bytes = 0;
    if (OH_NNTensor_GetSize(t, &bytes) != OH_NN_SUCCESS) return out;
    const void *data = OH_NNTensor_GetDataBuffer(t);
    if (data == nullptr) return out;
    if (dt == OH_NN_FLOAT32) {
        const float *p = static_cast<const float *>(data);
        out.assign(p, p + bytes / sizeof(float));
    } else if (dt == OH_NN_FLOAT16) {
        const uint16_t *p = static_cast<const uint16_t *>(data);
        out.resize(bytes / sizeof(uint16_t));
        for (size_t i = 0; i < out.size(); i++) out[i] = HalfToFloat(p[i]);
    }
    return out;
}

std::string RunDyn1(const char *dynDir, const char *s128Dir, const char *s404Dir, const char *mode)
{
    std::string dynPath = std::string(dynDir) + "/sv_chunk1.om";
    std::string p128 = std::string(s128Dir) + "/sv_chunk1.om";
    std::string p404 = std::string(s404Dir) + "/sv_chunk1.om";
    chmod(dynPath.c_str(), 0666);
    chmod(p128.c_str(), 0666);
    chmod(p404.c_str(), 0666);
    gFlags = (mode != nullptr && mode[0] != 0) ? std::string(mode) : std::string("nocompat");
    std::string out = "cannDyn1 dyn=" + dynPath + " s128=" + p128 + " s404=" + p404 + " flags=" + gFlags;
    std::string names;
    size_t devId = FindHiaiDevice(&names);
    out += "|hiai=" + std::to_string(devId);
    if (devId == 0) {
        out += "|no_hiai";
        LogI(out);
        return out;
    }

    ChunkRunner dyn;
    bool dynOk = false;
    const long long td0 = NowMs();
    struct DynTrial { const char *name; const char *flags; };
    const DynTrial trials[] = {
        {"stat_built", "nocompat,dynstat"},
        {"stat_loaded", "nocompat,dynstat,dynloaded"},
        {"stat_shapes404", "nocompat,dynstat,dynloaded,dynshapes,dt404"},
        {"stat_shapes128", "nocompat,dynstat,dynloaded,dynshapes,dt128"},
    };
    for (int ti = 0; ti < static_cast<int>(sizeof(trials) / sizeof(trials[0])); ti++) {
        std::string tlog;
        gFlags = trials[ti].flags;
        const long long t0 = NowMs();
        if (LoadChunk(dynPath, "file", devId, &dyn, &tlog)) {
            out += "|OK[" + std::string(trials[ti].name) + "]=" + std::to_string(NowMs() - t0) + "ms" + tlog;
            dynOk = true;
            break;
        }
        out += "|try[" + std::string(trials[ti].name) + "]" + tlog;
        dyn.Destroy();
        LogI(out);
    }
    gFlags = "nocompat";
    if (!dynOk) {
        out += "|DYN_LOAD_FAIL_ALL";
        LogI(out);
        return out;
    }
    out += "|dynLoad=" + std::to_string(NowMs() - td0) + "ms" + dyn.ioDesc;
    for (size_t i = 0; i < dyn.inCount; i++) {
        size_t *mins = nullptr;
        size_t *maxs = nullptr;
        size_t len = 0;
        OH_NN_ReturnCode rc = OH_NNExecutor_GetInputDimRange(dyn.exec, i, &mins, &maxs, &len);
        out += "|range" + std::to_string(i) + "=rc" + std::to_string(static_cast<int>(rc));
        if (rc == OH_NN_SUCCESS) {
            out += ":min=" + DimsStr(mins, len) + ":max=" + DimsStr(maxs, len);
        }
    }
    LogI(out + "|dyn_loaded");

    // 先不改变默认 desc shape，确认默认 profile 可执行（LoadChunk 已按默认 shape 建好 tensor）。
    for (size_t i = 0; i < dyn.inCount; i++) FillPatternTensor(dyn.inT[i], dyn.inDt[i], dyn.inName[i]);
    int defMs = 0;
    std::string derr;
    if (RunSyncOnce(&dyn, &defMs, &derr)) {
        out += "|default_run=ok:" + std::to_string(defMs) + "ms:outBytes=" +
               std::to_string(ReadTensorFloats(dyn.outT[0], dyn.outDt[0]).size());
    } else {
        out += "|default_run=fail:" + derr;
    }
    LogI(out);

    // 再试显式 shape 切换（64/128/256/404）。
    const int Ts[4] = {128, 64, 256, 404};
    std::vector<float> dynOut[4];
    for (int ti = 0; ti < 4; ti++) {
        const int T = Ts[ti];
        NN_Tensor *ins[4] = {nullptr, nullptr, nullptr, nullptr};
        NN_Tensor *outs[4] = {nullptr, nullptr, nullptr, nullptr};
        std::string e;
        bool ok = true;
        for (size_t i = 0; i < dyn.inCount && ok; i++) {
            ins[i] = CreateTensorShape(&dyn, false, i, devId, T, &e);
            if (ins[i] == nullptr) {
                out += "|T" + std::to_string(T) + "_in" + std::to_string(i) + "_fail:" + e;
                ok = false;
            } else {
                FillPatternTensor(ins[i], dyn.inDt[i], dyn.inName[i]);
            }
        }
        for (size_t i = 0; i < dyn.outCount && ok; i++) {
            outs[i] = CreateTensorShape(&dyn, true, i, devId, T, &e);
            if (outs[i] == nullptr) {
                out += "|T" + std::to_string(T) + "_out" + std::to_string(i) + "_fail:" + e;
                ok = false;
            }
        }
        if (ok) {
            for (int pass = 0; pass < 2; pass++) {
                const long long t0 = NowMs();
                OH_NN_ReturnCode rc = OH_NNExecutor_RunSync(dyn.exec, ins, dyn.inCount, outs, dyn.outCount);
                const int ms = static_cast<int>(NowMs() - t0);
                out += "|dynT" + std::to_string(T) + (pass == 0 ? "_p0=" : "_p1=") + "rc" +
                       std::to_string(static_cast<int>(rc)) + ":" + std::to_string(ms) + "ms";
                if (rc != OH_NN_SUCCESS) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                size_t inBytes = 0;
                size_t outBytes = 0;
                OH_NNTensor_GetSize(ins[0], &inBytes);
                OH_NNTensor_GetSize(outs[0], &outBytes);
                dynOut[ti] = ReadTensorFloats(outs[0], dyn.outDt[0]);
                out += ":inBytes=" + std::to_string(inBytes) + ":outBytes=" + std::to_string(outBytes) +
                       ":outElems=" + std::to_string(dynOut[ti].size());
            }
        }
        for (size_t i = 0; i < dyn.inCount; i++) if (ins[i] != nullptr) OH_NNTensor_Destroy(&ins[i]);
        for (size_t i = 0; i < dyn.outCount; i++) if (outs[i] != nullptr) OH_NNTensor_Destroy(&outs[i]);
        LogI(out);
    }

    // 与静态 T128 / T404 对照：同一合成输入，逐元素比较。
    for (int si = 0; si < 2; si++) {
        const int T = si == 0 ? 128 : 404;
        const std::string &p = si == 0 ? p128 : p404;
        ChunkRunner sr;
        std::string slog;
        if (!LoadChunk(p, "file", devId, &sr, &slog)) {
            out += "|static" + std::to_string(T) + "_load_fail" + slog;
            sr.Destroy();
            continue;
        }
        for (size_t i = 0; i < sr.inCount; i++) FillPatternTensor(sr.inT[i], sr.inDt[i], sr.inName[i]);
        int ms = 0;
        std::string serr;
        if (!RunSyncOnce(&sr, &ms, &serr)) {
            out += "|static" + std::to_string(T) + "_run_fail:" + serr;
            sr.Destroy();
            continue;
        }
        std::vector<float> sv = ReadTensorFloats(sr.outT[0], sr.outDt[0]);
        int di = T == 128 ? 0 : 3;
        std::vector<float> &dv = dynOut[di];
        double maxAbs = 0.0;
        int exact = 0;
        int finite = 0;
        double sum = 0.0;
        const size_t n = std::min(sv.size(), dv.size());
        for (size_t k = 0; k < n; k++) {
            float d = fabsf(dv[k] - sv[k]);
            if (d > maxAbs) maxAbs = d;
            if (dv[k] == sv[k]) exact++;
            if (std::isfinite(dv[k])) finite++;
            sum += dv[k];
        }
        char buf[320];
        snprintf(buf, sizeof(buf), "|cmp%d:s=%zu:d=%zu:maxdiff=%.8g:exact=%d:finite=%d:sum=%.3f",
                 T, sv.size(), dv.size(), maxAbs, exact, finite, sum);
        out += buf;
        sr.Destroy();
        LogI(out);
    }
    dyn.Destroy();
    out += "|DYN1_OK";
    LogI(out);
    return out;
}

// ============================================================================
// #252 生产链路：SenseVoice 7 段 bias-mask .om 链（HIAI_F NPU）+ 真实音频前端 + CTC 解码
// 进程级单例；仅在 ArkTS 本地转写 worker 中调用（npuInit / npuTranscribe / npuRelease）。
// ============================================================================

constexpr size_t kSvChunkCount = 7;
constexpr size_t kSvXcatElems = 404 * svfe::kFeatDim;      // 4 前缀行 + 400 LFR 帧
constexpr size_t kSvHiddenElems = 404 * 512;
constexpr size_t kSvMaskElems = 404;
constexpr size_t kSvLogitsElems = 404 * static_cast<size_t>(svfe::kVocab);

size_t TensorElems(NN_Tensor *t, int dt)
{
    size_t bytes = 0;
    if (OH_NNTensor_GetSize(t, &bytes) != OH_NN_SUCCESS) {
        return 0;
    }
    if (dt == OH_NN_FLOAT32) {
        return bytes / 4;
    }
    if (dt == OH_NN_FLOAT16) {
        return bytes / 2;
    }
    if (dt == OH_NN_INT32) {
        return bytes / 4;
    }
    return bytes;
}

bool WriteFloats(NN_Tensor *t, int dt, const float *src, size_t count, std::string *err)
{
    size_t bytes = 0;
    if (OH_NNTensor_GetSize(t, &bytes) != OH_NN_SUCCESS) {
        *err = "tensor_size_fail";
        return false;
    }
    void *data = OH_NNTensor_GetDataBuffer(t);
    if (data == nullptr) {
        *err = "tensor_buf_null";
        return false;
    }
    if (dt == OH_NN_FLOAT32) {
        if (bytes != count * 4) {
            *err = "f32_count_mismatch:" + std::to_string(bytes / 4) + "!=" + std::to_string(count);
            return false;
        }
        memcpy(data, src, count * 4);
        return true;
    }
    if (dt == OH_NN_FLOAT16) {
        if (bytes != count * 2) {
            *err = "f16_count_mismatch:" + std::to_string(bytes / 2) + "!=" + std::to_string(count);
            return false;
        }
        uint16_t *p = static_cast<uint16_t *>(data);
        for (size_t i = 0; i < count; i++) {
            p[i] = FloatToHalf(src[i]);
        }
        return true;
    }
    *err = std::string("dtype_unsupported:") + DtName(dt);
    return false;
}

struct NpuEngine {
    std::mutex mu;
    bool loaded = false;
    bool failed = false;
    std::string err;
    size_t devId = 0;
    ChunkRunner chunks[kSvChunkCount];
    std::vector<std::string> tokens;
    std::string ioSummary;
    std::string omDir;
    int maxFrames = 404;

    void DestroyLocked()
    {
        for (size_t i = 0; i < kSvChunkCount; i++) {
            chunks[i].Destroy();
        }
        loaded = false;
    }

    bool ValidateLocked(std::string *e)
    {
        int c0x = chunks[0].FindIn("x_cat");
        int c0m = chunks[0].FindIn("mask1_in");
        int c0o = chunks[0].FindOut("hidden_out");
        if (c0x < 0 || c0m < 0 || c0o < 0) {
            *e = "c0_io_missing:x_cat/mask1_in/hidden_out";
            return false;
        }
        const size_t xcatElems = TensorElems(chunks[0].inT[c0x], chunks[0].inDt[c0x]);
        if (xcatElems == 0 || xcatElems % static_cast<size_t>(svfe::kFeatDim) != 0) {
            *e = "c0_xcat_elems:" + std::to_string(xcatElems);
            return false;
        }
        maxFrames = static_cast<int>(xcatElems / static_cast<size_t>(svfe::kFeatDim));
        if (maxFrames <= 4 || maxFrames > 404) {
            *e = "c0_frames_invalid:" + std::to_string(maxFrames);
            return false;
        }
        const size_t hiddenElems = static_cast<size_t>(maxFrames) * 512;
        if (TensorElems(chunks[0].inT[c0m], chunks[0].inDt[c0m]) != static_cast<size_t>(maxFrames)) {
            *e = "c0_mask_elems";
            return false;
        }
        if (TensorElems(chunks[0].outT[c0o], chunks[0].outDt[c0o]) != hiddenElems) {
            *e = "c0_hidden_out_elems";
            return false;
        }
        for (size_t i = 1; i < kSvChunkCount; i++) {
            int hi = chunks[i].FindIn("hidden_in");
            int mi = chunks[i].FindIn("mask1_in");
            if (hi < 0 || mi < 0) {
                *e = "c" + std::to_string(i) + "_io_missing";
                return false;
            }
            if (TensorElems(chunks[i].inT[hi], chunks[i].inDt[hi]) != hiddenElems) {
                *e = "c" + std::to_string(i) + "_hidden_elems";
                return false;
            }
            if (TensorElems(chunks[i].inT[mi], chunks[i].inDt[mi]) != static_cast<size_t>(maxFrames)) {
                *e = "c" + std::to_string(i) + "_mask_elems";
                return false;
            }
            if (i < kSvChunkCount - 1) {
                int ho = chunks[i].FindOut("hidden_out");
                if (ho < 0 || TensorElems(chunks[i].outT[ho], chunks[i].outDt[ho]) != hiddenElems) {
                    *e = "c" + std::to_string(i) + "_hidden_out";
                    return false;
                }
            }
        }
        int lo = chunks[kSvChunkCount - 1].FindOut("logits");
        if (lo < 0) {
            *e = "c6_logits_missing";
            return false;
        }
        size_t logitsElems = TensorElems(chunks[6].outT[lo], chunks[6].outDt[lo]);
        if (logitsElems != static_cast<size_t>(maxFrames) * static_cast<size_t>(svfe::kVocab)) {
            *e = "c6_logits_elems:" + std::to_string(logitsElems);
            return false;
        }
        return true;
    }

    bool InitLocked(const std::string &omDir, const std::string &tokensText, std::string *e, long long *loadMs)
    {
        if (loaded) {
            *loadMs = 0;
            return true;
        }
        if (failed) {
            *e = err;
            return false;
        }
        const long long t0 = NowMs();
        svfe::ParseTokens(tokensText, &tokens);
        if (tokens.size() < 100 || tokens[0].empty()) {
            *e = "tokens_parse_fail:" + std::to_string(tokens.size());
            failed = true;
            err = *e;
            return false;
        }
        std::string names;
        size_t dev = FindHiaiDevice(&names);
        if (dev == 0) {
            *e = "no_hiai:" + names;
            failed = true;
            err = *e;
            return false;
        }
        devId = dev;
        this->omDir = omDir;
        std::string log = "sv_npu_load dir=" + omDir + " dev=" + std::to_string(devId) + " flags=" + gFlags;
        bool parOk = false;
        if (HasFlag("par")) {
            // #256：7 段 OM 互不依赖，并行构造编译/执行器把首句等待从 ~4.7s 压到 ~3.7s（设备侧编译在驱动内仍是串行的，
            // 收益来自 IO/执行器构造重叠）；任一段失败就整体销毁、退回串行重试，再失败才回退 CPU。
            std::vector<std::string> clogs(kSvChunkCount);
            std::vector<bool> oks(kSvChunkCount, false);
            std::vector<long long> cms(kSvChunkCount, 0);
            std::vector<std::thread> ths;
            for (size_t i = 0; i < kSvChunkCount; i++) {
                ths.emplace_back([this, i, &clogs, &oks, &cms]() {
                    std::string path = this->omDir + "/sv_chunk" + std::to_string(i) + ".om";
                    const long long tc = NowMs();
                    oks[i] = LoadChunk(path, "file", this->devId, &this->chunks[i], &clogs[i]);
                    cms[i] = NowMs() - tc;
                });
            }
            for (size_t i = 0; i < ths.size(); i++) {
                ths[i].join();
            }
            parOk = true;
            for (size_t i = 0; i < kSvChunkCount; i++) {
                log += "|c" + std::to_string(i) + "=" + std::to_string(cms[i]) + "ms";
                if (!oks[i]) {
                    parOk = false;
                    log += "_fail:" + clogs[i];
                }
            }
            if (!parOk) {
                LogI(log + "|par_fallback_serial");
                DestroyLocked();
            }
        }
        if (!parOk) {
            for (size_t i = 0; i < kSvChunkCount; i++) {
                std::string path = omDir + "/sv_chunk" + std::to_string(i) + ".om";
                std::string clog;
                const long long tc = NowMs();
                if (!LoadChunk(path, "file", devId, &chunks[i], &clog)) {
                    *e = "load_fail@" + std::to_string(i) + clog;
                    log += "|c" + std::to_string(i) + "_fail";
                    LogI(log);
                    DestroyLocked();
                    failed = true;
                    err = *e;
                    return false;
                }
                log += "|c" + std::to_string(i) + "=" + std::to_string(NowMs() - tc) + "ms" + clog;
            }
        }
        if (!ValidateLocked(e)) {
            LogI(log + "|validate_fail:" + *e);
            DestroyLocked();
            failed = true;
            err = *e;
            return false;
        }
        loaded = true;
        ioSummary = chunks[0].ioDesc;
        *loadMs = NowMs() - t0;
        log += "|ok loadMs=" + std::to_string(*loadMs) + ProcMem();
        LogI(log);
        return true;
    }

    bool TranscribeLocked(const float *samples, int numSamples, std::string *outLang, std::string *outText,
                          int *outLfr, int *outValid, int *chunkMs,
                          std::vector<int> *outToks = nullptr, std::vector<float> *outLogits = nullptr)
    {
        const long long t0 = NowMs();
        if (!loaded) {
            err = "not_loaded";
            return false;
        }
        std::vector<float> fbank;
        int nFrames = svfe::ComputeFbank(samples, numSamples, &fbank);
        if (nFrames <= 0) {
            err = "no_fbank_frames:" + std::to_string(numSamples);
            return false;
        }
        std::vector<float> feats;
        int nLfr = svfe::LfrCmvn(fbank, nFrames, &feats);
        if (nLfr <= 0) {
            err = "no_lfr_frames";
            return false;
        }
        if (nLfr > maxFrames - 4) {
            err = "too_long_lfr:" + std::to_string(nLfr) + ">" + std::to_string(maxFrames - 4);
            return false;
        }
        const long long tFe = NowMs();
        const int valid = nLfr + 4;
        *outLfr = nLfr;
        *outValid = valid;

        const size_t xcatElems = static_cast<size_t>(maxFrames) * svfe::kFeatDim;
        const size_t maskElems = static_cast<size_t>(maxFrames);
        std::vector<float> xcat(xcatElems, 0.0f);
        memcpy(xcat.data(), kSvPrefix, sizeof(float) * 4 * svfe::kFeatDim);
        memcpy(xcat.data() + 4 * svfe::kFeatDim, feats.data(), sizeof(float) * static_cast<size_t>(nLfr) * svfe::kFeatDim);
        std::vector<float> mask(maskElems, 0.0f);
        for (int i = 0; i < valid && i < maxFrames; i++) {
            mask[static_cast<size_t>(i)] = 1.0f;
        }

        // chunk 0: x_cat + mask → hidden
        {
            ChunkRunner &r = chunks[0];
            int ix = r.FindIn("x_cat");
            int im = r.FindIn("mask1_in");
            std::string we;
            if (!WriteFloats(r.inT[ix], r.inDt[ix], xcat.data(), xcatElems, &we) ||
                !WriteFloats(r.inT[im], r.inDt[im], mask.data(), maskElems, &we)) {
                err = "c0_fill:" + we;
                return false;
            }
            if (!RunSyncOnce(&r, &chunkMs[0], &we)) {
                err = "c0_run:" + we;
                return false;
            }
            }
        // chunk 1..6: hidden + mask → hidden（末段输出 logits）
        for (size_t i = 1; i < kSvChunkCount; i++) {
            ChunkRunner &prev = chunks[i - 1];
            ChunkRunner &cur = chunks[i];
            int ph = prev.FindOut("hidden_out");
            int ch = cur.FindIn("hidden_in");
            int cm = cur.FindIn("mask1_in");
            std::string ce;
            if (ph < 0 || ch < 0 || cm < 0) {
                err = "c" + std::to_string(i) + "_io_missing";
                return false;
            }
            if (!CopyTensor(prev.outT[ph], prev.outDt[ph], cur.inT[ch], cur.inDt[ch], &ce)) {
                err = "c" + std::to_string(i) + "_hidden:" + ce;
                return false;
            }
            if (!WriteFloats(cur.inT[cm], cur.inDt[cm], mask.data(), maskElems, &ce)) {
                err = "c" + std::to_string(i) + "_mask:" + ce;
                return false;
            }
            if (!RunSyncOnce(&cur, &chunkMs[i], &ce)) {
                err = "c" + std::to_string(i) + "_run:" + ce;
                return false;
            }
            }
        ChunkRunner &last = chunks[kSvChunkCount - 1];
        int li = last.FindOut("logits");
        size_t bytes = 0;
        OH_NNTensor_GetSize(last.outT[li], &bytes);
        const void *ldata = OH_NNTensor_GetDataBuffer(last.outT[li]);
        if (ldata == nullptr) {
            err = "logits_null";
            return false;
        }
        std::vector<int> toks;
        if (last.outDt[li] == OH_NN_FLOAT32) {
            if (outLogits != nullptr) {
                const size_t need = static_cast<size_t>(valid) * svfe::kVocab;
                outLogits->resize(need);
                memcpy(outLogits->data(), ldata, need * sizeof(float));
            }
            toks = svfe::CtcGreedy(static_cast<const float *>(ldata), valid, svfe::kVocab, 0);
        } else if (last.outDt[li] == OH_NN_FLOAT16) {
            // 只转换前 valid 行（贪心解码只读这些行），避免对 404×25055 全量做 f16→f32。
            const uint16_t *hp = static_cast<const uint16_t *>(ldata);
            const size_t need = static_cast<size_t>(valid) * svfe::kVocab;
            std::vector<float> lf(need);
            for (size_t k = 0; k < need; k++) {
                lf[k] = HalfToFloat(hp[k]);
            }
            if (outLogits != nullptr) {
                *outLogits = lf;
            }
            toks = svfe::CtcGreedy(lf.data(), valid, svfe::kVocab, 0);
        } else {
            err = std::string("logits_dtype:") + DtName(last.outDt[li]);
            return false;
        }
        if (outToks != nullptr) {
            *outToks = toks;
        }
        const long long tCtc = NowMs();
        *outText = svfe::SenseVoiceText(tokens, toks);
        *outLang = svfe::SenseVoiceLang(tokens, toks);
        const long long total = NowMs() - t0;
        char msbuf[320];
        snprintf(msbuf, sizeof(msbuf), "sv_npu_transcribe samples=%d frames=%d lfr=%d valid=%d ms=%lld fe=%lld ctc=%lld chunks=%d,%d,%d,%d,%d,%d,%d textLen=%zu lang=%s",
                 numSamples, nFrames, nLfr, valid, total, tFe - t0, tCtc - tFe, chunkMs[0], chunkMs[1], chunkMs[2], chunkMs[3],
                 chunkMs[4], chunkMs[5], chunkMs[6], outText->size(), outLang->c_str());
        LogI(msbuf);
        return true;
    }
};

NpuEngine gNpu;
// #259 T128 短帧桶：与 404 基线同时常驻（约多 0.9GB 宿主/设备内存已实测可承载），
// 输入 LFR 帧数 <=124（valid=nLfr+4<=128，约 8s 内短句）路由到这里；超长句仍走 404。
// 启动时先让 404 就绪并立即返回，T128 在后台线程加载，未就绪期间短句照常走 404（不会等 4s 预加载）。
NpuEngine gNpuShort;
std::thread gShortLoadThread;
std::atomic<bool> gShortReady{false};
std::atomic<bool> gShortLoading{false};

int LfrFromSamples(int numSamples)
{
    if (numSamples < svfe::kFrameLength) {
        return 0;
    }
    const int nFrames = 1 + (numSamples - svfe::kFrameLength) / svfe::kFrameShift;
    return 1 + (nFrames - 1) / svfe::kLfrShift;
}

std::string RunNpuEngine(NpuEngine &eng, const float *samples, int numSamples)
{
    std::lock_guard<std::mutex> lock(eng.mu);
    std::string lang;
    std::string text;
    int lfr = 0;
    int valid = 0;
    int chunkMs[7] = {0};
    eng.err.clear();
    if (!eng.TranscribeLocked(samples, numSamples, &lang, &text, &lfr, &valid, chunkMs)) {
        LogI("sv_npu_transcribe fail:" + eng.err);
        return "ERR\t" + eng.err;
    }
    return "OK\t" + lang + "\t" + text;
}

std::string NpuInit(const std::string &omDir, const std::string &tokensText, const std::string &flags,
                    const std::string &shortDir)
{
    gFlags = flags.empty() ? std::string("nocompat,par") : flags;
    gShortReady.store(false);
    if (gShortLoadThread.joinable()) {
        gShortLoadThread.join();
    }
    std::string e;
    long long ms = 0;
    {
        std::lock_guard<std::mutex> lock(gNpu.mu);
        if (!gNpu.InitLocked(omDir, tokensText, &e, &ms)) {
            LogI("sv_npu_init fail:" + e);
            return "ERR\t" + e;
        }
    }
    if (!shortDir.empty()) {
        gShortLoading.store(true);
        gShortLoadThread = std::thread([shortDir, tokensText]() {
            std::string se;
            long long sms = 0;
            bool ok = false;
            int frames = 0;
            {
                std::lock_guard<std::mutex> lk(gNpuShort.mu);
                ok = gNpuShort.InitLocked(shortDir, tokensText, &se, &sms);
                frames = gNpuShort.maxFrames;
                if (ok && frames != 128) {
                    se = "frames:" + std::to_string(frames);
                    gNpuShort.DestroyLocked();
                    gNpuShort.failed = true;
                    gNpuShort.err = se;
                    ok = false;
                }
            }
            if (ok) {
                gShortReady.store(true);
            }
            gShortLoading.store(false);
            LogI("sv_npu_bucket dir=" + shortDir + " frames=" + std::to_string(frames) +
                 (ok ? " ok loadMs=" + std::to_string(sms) : " fail:" + se) + ProcMem());
        });
    } else {
        LogI("sv_npu_bucket disabled shortDir=empty");
    }
    return "OK\t" + std::to_string(ms);
}

std::string NpuTranscribe(const float *samples, int numSamples)
{
    const int nLfr = LfrFromSamples(numSamples);
    std::string r;
    bool triedShort = false;
    if (gShortReady.load() && nLfr > 0 && nLfr <= gNpuShort.maxFrames - 4) {
        LogI("sv_npu_route bucket=128 lfr=" + std::to_string(nLfr));
        r = RunNpuEngine(gNpuShort, samples, numSamples);
        triedShort = true;
        if (r.compare(0, 3, "OK\t") != 0) {
            LogI("sv_npu_route short_fail_fallback_404:" + r.substr(r.find('\t') + 1));
            r.clear();
        }
    }
    if (r.empty()) {
        LogI("sv_npu_route bucket=404 lfr=" + std::to_string(nLfr));
        r = RunNpuEngine(gNpu, samples, numSamples);
    }
    return r;
}

std::string NpuStatus()
{
    std::lock_guard<std::mutex> lock(gNpu.mu);
    return std::string("loaded=") + (gNpu.loaded ? "1" : "0") + " failed=" + (gNpu.failed ? "1" : "0") +
           " tokens=" + std::to_string(gNpu.tokens.size()) + " shortReady=" + (gShortReady.load() ? "1" : "0") +
           " shortLoading=" + (gShortLoading.load() ? "1" : "0") +
           " shortFrames=" + (gShortReady.load() ? std::to_string(gNpuShort.maxFrames) : std::string("0")) +
           " err=" + gNpu.err;
}

void NpuRelease()
{
    gShortReady.store(false);
    if (gShortLoadThread.joinable()) {
        gShortLoadThread.join();
    }
    gShortLoading.store(false);
    {
        std::lock_guard<std::mutex> lock(gNpu.mu);
        gNpu.DestroyLocked();
        gNpu.failed = false;
        gNpu.err.clear();
        gNpu.tokens.clear();
    }
    {
        std::lock_guard<std::mutex> lock(gNpuShort.mu);
        gNpuShort.DestroyLocked();
        gNpuShort.failed = false;
        gNpuShort.err.clear();
        gNpuShort.tokens.clear();
    }
    LogI("sv_npu_release" + ProcMem());
}

// ============================================================================
// #259 短帧模型真实音频对齐探针：
// 对 wavDir/w0..w7.wav 同一批真实短句，先后用 404 基线与短帧 OM（当前 T=64）
// 各跑一遍，比较逐帧 logits、argmax、token 序列与最终文本。
// 探针入口先对占位文件 chmod 0666，文件未就绪时返回 ALIGN_PREP，供 shell 覆盖传输。
// ============================================================================
constexpr int kAlignMaxWavs = 8;

bool StatSizeGt(const std::string &path, long long minBytes, long long *outSize = nullptr)
{
    struct stat st;
    if (stat(path.c_str(), &st) != 0) {
        return false;
    }
    if (outSize != nullptr) {
        *outSize = static_cast<long long>(st.st_size);
    }
    return static_cast<long long>(st.st_size) > minBytes;
}

bool ReadWav16kMonoPcm16(const std::string &path, std::vector<float> *out)
{
    FILE *fp = fopen(path.c_str(), "rb");
    if (fp == nullptr) {
        return false;
    }
    fseek(fp, 0, SEEK_END);
    long sz = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    if (sz < 44) {
        fclose(fp);
        return false;
    }
    std::vector<uint8_t> buf(static_cast<size_t>(sz));
    size_t got = fread(buf.data(), 1, buf.size(), fp);
    fclose(fp);
    if (got != buf.size()) {
        return false;
    }
    auto u16 = [&](size_t o) { return static_cast<uint16_t>(buf[o] | (buf[o + 1] << 8)); };
    auto u32 = [&](size_t o) {
        return static_cast<uint32_t>(buf[o] | (buf[o + 1] << 8) | (buf[o + 2] << 16) | (buf[o + 3] << 24));
    };
    size_t off = 12, dataOff = 0, dataLen = 0;
    int ch = 1, sr = 16000, bits = 16, fmt = 1;
    while (off + 8 <= buf.size()) {
        uint32_t block = u32(off + 4);
        if (memcmp(&buf[off], "fmt ", 4) == 0 && off + 24 <= buf.size()) {
            fmt = u16(off + 8);
            ch = u16(off + 10);
            sr = static_cast<int>(u32(off + 12));
            bits = u16(off + 22);
        } else if (memcmp(&buf[off], "data", 4) == 0) {
            dataOff = off + 8;
            dataLen = block;
            if (dataLen > buf.size() - dataOff) {
                dataLen = buf.size() - dataOff;
            }
            break;
        }
        off += 8 + block + (block & 1);
    }
    if (fmt != 1 || ch != 1 || sr != 16000 || bits != 16 || dataOff == 0) {
        return false;
    }
    const size_t frames = dataLen / 2;
    if (frames == 0) {
        return false;
    }
    out->resize(frames);
    const int16_t *p = reinterpret_cast<const int16_t *>(buf.data() + dataOff);
    for (size_t i = 0; i < frames; i++) {
        (*out)[i] = static_cast<float>(p[i]) / 32768.0f;
    }
    return true;
}

struct AlignCapture {
    bool ok = false;
    std::string err;
    std::string lang;
    std::string text;
    int lfr = 0;
    int valid = 0;
    int chunks[7] = {0};
    long long ms = 0;
    std::vector<int> toks;
    std::vector<float> logits;
};

std::string RunRealAlign(const char *wavDir, const char *dir404, const char *dir64, const char *mode)
{
    const std::string wd(wavDir != nullptr ? wavDir : "");
    const std::string d404(dir404 != nullptr ? dir404 : "");
    const std::string d64(dir64 != nullptr ? dir64 : "");
    size_t slashPos = wd.rfind('/');
    if (slashPos != std::string::npos) {
        chmod(wd.substr(0, slashPos).c_str(), 0777);
    }
    chmod(wd.c_str(), 0777);
    chmod(d64.c_str(), 0777);
    for (int i = 0; i < 7; i++) {
        chmod((d64 + "/sv_chunk" + std::to_string(i) + ".om").c_str(), 0666);
    }
    chmod((wd + "/tokens.txt").c_str(), 0666);
    for (int i = 0; i < kAlignMaxWavs; i++) {
        chmod((wd + "/w" + std::to_string(i) + ".wav").c_str(), 0666);
    }
    bool omReady = true;
    std::string omSizes;
    for (int i = 0; i < 7; i++) {
        long long s = 0;
        if (!StatSizeGt(d64 + "/sv_chunk" + std::to_string(i) + ".om", 1000000, &s)) {
            omReady = false;
        }
        if (i > 0) {
            omSizes += ",";
        }
        omSizes += std::to_string(s);
    }
    long long tokSize = 0;
    bool tokReady = StatSizeGt(wd + "/tokens.txt", 1000, &tokSize);
    std::vector<std::string> wavPaths;
    for (int i = 0; i < kAlignMaxWavs; i++) {
        long long s = 0;
        std::string p = wd + "/w" + std::to_string(i) + ".wav";
        if (StatSizeGt(p, 44, &s)) {
            wavPaths.push_back(p);
        }
    }
    if (!omReady || !tokReady || wavPaths.empty()) {
        std::string prep = "ALIGN_PREP|omReady=" + std::to_string(omReady ? 1 : 0) + "|omSizes=" + omSizes +
                           "|tokReady=" + std::to_string(tokReady ? 1 : 0) + "|tokSize=" + std::to_string(tokSize) +
                           "|wavs=" + std::to_string(wavPaths.size()) + "|dir64=" + d64 + "|wavDir=" + wd;
        LogI(prep);
        return prep;
    }
    std::vector<uint8_t> tokBuf(static_cast<size_t>(tokSize));
    {
        FILE *tf = fopen((wd + "/tokens.txt").c_str(), "rb");
        if (tf == nullptr) {
            return "ALIGN_FAIL open_tokens";
        }
        size_t got = fread(tokBuf.data(), 1, tokBuf.size(), tf);
        fclose(tf);
        if (got != tokBuf.size()) {
            return "ALIGN_FAIL read_tokens";
        }
    }
    const std::string tokensText(reinterpret_cast<const char *>(tokBuf.data()), tokBuf.size());
    std::vector<std::string> names;
    std::vector<std::vector<float>> waves;
    for (size_t i = 0; i < wavPaths.size(); i++) {
        std::vector<float> samples;
        if (ReadWav16kMonoPcm16(wavPaths[i], &samples)) {
            size_t slash = wavPaths[i].rfind('/');
            names.push_back(slash == std::string::npos ? wavPaths[i] : wavPaths[i].substr(slash + 1));
            waves.push_back(std::move(samples));
        } else {
            std::string line = "SKIP_WAV " + wavPaths[i];
            LogI(line);
        }
    }
    if (waves.empty()) {
        return "ALIGN_FAIL no_valid_wav";
    }
    for (int i = 0; i < 7; i++) {
        chmod((d404 + "/sv_chunk" + std::to_string(i) + ".om").c_str(), 0666);
    }
    gFlags = (mode != nullptr && mode[0] != 0) ? std::string(mode) : std::string("nocompat,par");
    std::vector<AlignCapture> caps404(waves.size());
    {
        NpuEngine e;
        std::string e1;
        long long loadMs = 0;
        const long long tl = NowMs();
        if (!e.InitLocked(d404, tokensText, &e1, &loadMs)) {
            std::string msg = "ALIGN_FAIL load404:" + e1;
            LogI(msg);
            return msg;
        }
        LogI("ALIGN_LOAD_404 ms=" + std::to_string(NowMs() - tl));
        for (size_t i = 0; i < waves.size(); i++) {
            const long long t0 = NowMs();
            bool ok = e.TranscribeLocked(waves[i].data(), static_cast<int>(waves[i].size()),
                                         &caps404[i].lang, &caps404[i].text, &caps404[i].lfr, &caps404[i].valid,
                                         caps404[i].chunks, &caps404[i].toks, &caps404[i].logits);
            caps404[i].ms = NowMs() - t0;
            caps404[i].ok = ok;
            if (!ok) {
                caps404[i].err = e.err;
            }
        }
        e.DestroyLocked();
    }
    std::vector<AlignCapture> caps64(waves.size());
    {
        NpuEngine e;
        std::string e1;
        long long loadMs = 0;
        const long long tl = NowMs();
        const bool initOk = e.InitLocked(d64, tokensText, &e1, &loadMs);
        if (!initOk) {
            std::string msg = "ALIGN_FAIL load64:" + e1;
            LogI(msg);
            return msg;
        }
        LogI("ALIGN_LOAD_64 ms=" + std::to_string(NowMs() - tl));
        for (size_t i = 0; i < waves.size(); i++) {
            const long long t0 = NowMs();
            bool ok = e.TranscribeLocked(waves[i].data(), static_cast<int>(waves[i].size()),
                                         &caps64[i].lang, &caps64[i].text, &caps64[i].lfr, &caps64[i].valid,
                                         caps64[i].chunks, &caps64[i].toks, &caps64[i].logits);
            caps64[i].ms = NowMs() - t0;
            caps64[i].ok = ok;
            if (!ok) {
                caps64[i].err = e.err;
            }
        }
        e.DestroyLocked();
    }
    std::string out;
    int nPass = 0;
    for (size_t i = 0; i < waves.size(); i++) {
        const AlignCapture &a = caps404[i];
        const AlignCapture &b = caps64[i];
        bool tokEq = a.ok && b.ok && a.toks == b.toks;
        bool textEq = a.ok && b.ok && a.text == b.text && a.lang == b.lang;
        bool shapeEq = a.ok && b.ok && a.lfr == b.lfr && a.valid == b.valid;
        double maxd = -1.0, mean = -1.0, am = -1.0;
        if (a.ok && b.ok && !a.logits.empty() && a.logits.size() == b.logits.size()) {
            double sum = 0.0;
            const size_t n = a.logits.size();
            long long match = 0;
            const int vocab = svfe::kVocab;
            const int rows = a.valid;
            for (size_t k = 0; k < n; k++) {
                double d = static_cast<double>(a.logits[k]) - static_cast<double>(b.logits[k]);
                if (d < 0) {
                    d = -d;
                }
                if (d > maxd) {
                    maxd = d;
                }
                sum += d;
            }
            mean = sum / static_cast<double>(n);
            for (int r = 0; r < rows; r++) {
                const float *ra = a.logits.data() + static_cast<size_t>(r) * vocab;
                const float *rb = b.logits.data() + static_cast<size_t>(r) * vocab;
                int ba = 0, bb = 0;
                for (int v = 1; v < vocab; v++) {
                    if (ra[v] > ra[ba]) {
                        ba = v;
                    }
                    if (rb[v] > rb[bb]) {
                        bb = v;
                    }
                }
                if (ba == bb) {
                    match++;
                }
            }
            am = rows > 0 ? static_cast<double>(match) / static_cast<double>(rows) : 0.0;
        }
        bool pass = tokEq && textEq && shapeEq;
        if (pass) {
            nPass++;
        }
        char head[512];
        snprintf(head, sizeof(head),
                 "A%zu wav=%s ok404=%d ok64=%d lfr=%d valid=%d t404=%lldms t64=%lldms tokEq=%d textEq=%d "
                 "maxd=%.6g mean=%.6g am=%.4f",
                 i, names[i].c_str(), a.ok ? 1 : 0, b.ok ? 1 : 0, a.lfr, a.valid, a.ms, b.ms,
                 tokEq ? 1 : 0, textEq ? 1 : 0, maxd, mean, am);
        std::string line(head);
        if (!a.ok || !b.ok) {
            line += " err404=" + a.err + " err64=" + b.err;
        }
        line += " |404=" + a.text + "|64=" + b.text;
        LogI(line);
        if (!out.empty()) {
            out += "\n";
        }
        out += line;
    }
    char tail[128];
    snprintf(tail, sizeof(tail), "ALIGN_DONE total=%zu pass=%d fail=%d", waves.size(), nPass,
             static_cast<int>(waves.size()) - nPass);
    if (!out.empty()) {
        out += "\n";
    }
    out += tail;
    LogI(tail);
    return out;
}

struct CannProbeWork {
    napi_env env;
    napi_async_work work;
    napi_deferred deferred;
    std::string path;
    std::string mode;
    std::string result;
};

void ProbeExecute(napi_env env, void *data)
{
    (void)env;
    CannProbeWork *w = static_cast<CannProbeWork *>(data);
    w->result = RunProbe(w->path.c_str(), w->mode.c_str());
}

void ProbeComplete(napi_env env, napi_status status, void *data)
{
    CannProbeWork *w = static_cast<CannProbeWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "cannprobe_async_status=" + std::to_string(static_cast<int>(status));
        napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    } else {
        napi_create_string_utf8(env, w->result.c_str(), w->result.size(), &res);
    }
    napi_resolve_deferred(env, w->deferred, res);
    napi_delete_async_work(env, w->work);
    delete w;
}

napi_value ProbeNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char path[1024] = {0};
    char mode[128] = {0};
    size_t len = 0;
    if (argc >= 1) napi_get_value_string_utf8(env, args[0], path, sizeof(path), &len);
    if (argc >= 2) napi_get_value_string_utf8(env, args[1], mode, sizeof(mode), &len);
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    CannProbeWork *w = new CannProbeWork();
    w->env = env;
    w->deferred = deferred;
    w->path = std::string(path);
    w->mode = std::string(mode);
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengCannProbe", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, ProbeExecute, ProbeComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

struct CannChainWork {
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
    CannChainWork *w = static_cast<CannChainWork *>(data);
    w->result = RunChain(w->dir.c_str(), w->mode.c_str());
}

void ChainComplete(napi_env env, napi_status status, void *data)
{
    CannChainWork *w = static_cast<CannChainWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "cannchain_async_status=" + std::to_string(static_cast<int>(status));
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
    char mode[128] = {0};
    size_t len = 0;
    if (argc >= 1) napi_get_value_string_utf8(env, args[0], dir, sizeof(dir), &len);
    if (argc >= 2) napi_get_value_string_utf8(env, args[1], mode, sizeof(mode), &len);
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    CannChainWork *w = new CannChainWork();
    w->env = env;
    w->deferred = deferred;
    w->dir = std::string(dir);
    w->mode = std::string(mode);
    if (w->mode.empty() || w->mode == "auto") {
        w->mode = "file";
    }
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengCannChain", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, ChainExecute, ChainComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

void ScaleExecute(napi_env env, void *data)
{
    (void)env;
    CannChainWork *w = static_cast<CannChainWork *>(data);
    w->result = RunScale(w->dir.c_str(), w->mode.c_str());
}

void ScaleComplete(napi_env env, napi_status status, void *data)
{
    CannChainWork *w = static_cast<CannChainWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "cannscale_async_status=" + std::to_string(static_cast<int>(status));
        napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    } else {
        napi_create_string_utf8(env, w->result.c_str(), w->result.size(), &res);
    }
    napi_resolve_deferred(env, w->deferred, res);
    napi_delete_async_work(env, w->work);
    delete w;
}

napi_value ScaleNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 2;
    napi_value args[2] = {nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char dir[1024] = {0};
    char mode[128] = {0};
    size_t len = 0;
    if (argc >= 1) napi_get_value_string_utf8(env, args[0], dir, sizeof(dir), &len);
    if (argc >= 2) napi_get_value_string_utf8(env, args[1], mode, sizeof(mode), &len);
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    CannChainWork *w = new CannChainWork();
    w->env = env;
    w->deferred = deferred;
    w->dir = std::string(dir);
    w->mode = std::string(mode);
    if (w->mode.empty() || w->mode == "auto") {
        w->mode = "nocompat,par";
    }
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengCannScale", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, ScaleExecute, ScaleComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

struct CannAlignWork {
    napi_env env;
    napi_async_work work;
    napi_deferred deferred;
    std::string wavDir;
    std::string dir404;
    std::string dir64;
    std::string mode;
    std::string result;
};

void AlignExecute(napi_env env, void *data)
{
    (void)env;
    CannAlignWork *w = static_cast<CannAlignWork *>(data);
    w->result = RunRealAlign(w->wavDir.c_str(), w->dir404.c_str(), w->dir64.c_str(), w->mode.c_str());
}

void AlignComplete(napi_env env, napi_status status, void *data)
{
    CannAlignWork *w = static_cast<CannAlignWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "cannalign_async_status=" + std::to_string(static_cast<int>(status));
        napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    } else {
        napi_create_string_utf8(env, w->result.c_str(), w->result.size(), &res);
    }
    napi_resolve_deferred(env, w->deferred, res);
    napi_delete_async_work(env, w->work);
    delete w;
}

napi_value AlignNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 4;
    napi_value args[4] = {nullptr, nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char wavDir[1024] = {0};
    char dir404[1024] = {0};
    char dir64[1024] = {0};
    char mode[128] = {0};
    size_t len = 0;
    if (argc >= 1) napi_get_value_string_utf8(env, args[0], wavDir, sizeof(wavDir), &len);
    if (argc >= 2) napi_get_value_string_utf8(env, args[1], dir404, sizeof(dir404), &len);
    if (argc >= 3) napi_get_value_string_utf8(env, args[2], dir64, sizeof(dir64), &len);
    if (argc >= 4) napi_get_value_string_utf8(env, args[3], mode, sizeof(mode), &len);
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    CannAlignWork *w = new CannAlignWork();
    w->env = env;
    w->deferred = deferred;
    w->wavDir = std::string(wavDir);
    w->dir404 = std::string(dir404);
    w->dir64 = std::string(dir64);
    w->mode = std::string(mode);
    if (w->mode.empty() || w->mode == "auto") {
        w->mode = "nocompat,par";
    }
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengCannAlign", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, AlignExecute, AlignComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

struct CannDynWork {
    napi_env env;
    napi_async_work work;
    napi_deferred deferred;
    std::string dynDir;
    std::string dir128;
    std::string dir404;
    std::string mode;
    std::string result;
};

void DynExecute(napi_env env, void *data)
{
    (void)env;
    CannDynWork *w = static_cast<CannDynWork *>(data);
    w->result = RunDyn1(w->dynDir.c_str(), w->dir128.c_str(), w->dir404.c_str(), w->mode.c_str());
}

void DynComplete(napi_env env, napi_status status, void *data)
{
    CannDynWork *w = static_cast<CannDynWork *>(data);
    napi_value res;
    if (status != napi_ok) {
        std::string s = "canndyn_async_status=" + std::to_string(static_cast<int>(status));
        napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    } else {
        napi_create_string_utf8(env, w->result.c_str(), w->result.size(), &res);
    }
    napi_resolve_deferred(env, w->deferred, res);
    napi_delete_async_work(env, w->work);
    delete w;
}

napi_value Dyn1Napi(napi_env env, napi_callback_info info)
{
    size_t argc = 4;
    napi_value args[4] = {nullptr, nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    char dynDir[1024] = {0};
    char dir128[1024] = {0};
    char dir404[1024] = {0};
    char mode[128] = {0};
    size_t len = 0;
    if (argc >= 1) napi_get_value_string_utf8(env, args[0], dynDir, sizeof(dynDir), &len);
    if (argc >= 2) napi_get_value_string_utf8(env, args[1], dir128, sizeof(dir128), &len);
    if (argc >= 3) napi_get_value_string_utf8(env, args[2], dir404, sizeof(dir404), &len);
    if (argc >= 4) napi_get_value_string_utf8(env, args[3], mode, sizeof(mode), &len);
    napi_deferred deferred = nullptr;
    napi_value promise = nullptr;
    napi_create_promise(env, &deferred, &promise);
    CannDynWork *w = new CannDynWork();
    w->env = env;
    w->deferred = deferred;
    w->dynDir = std::string(dynDir);
    w->dir128 = std::string(dir128);
    w->dir404 = std::string(dir404);
    w->mode = std::string(mode);
    if (w->mode.empty() || w->mode == "auto") w->mode = "nocompat";
    napi_value name = nullptr;
    napi_create_string_utf8(env, "taoshengCannDyn1", NAPI_AUTO_LENGTH, &name);
    napi_create_async_work(env, nullptr, name, DynExecute, DynComplete, w, &w->work);
    napi_queue_async_work(env, w->work);
    return promise;
}

std::string GetUtf8Arg(napi_env env, napi_value v)
{
    size_t len = 0;
    if (napi_get_value_string_utf8(env, v, nullptr, 0, &len) != napi_ok || len == 0) {
        return std::string();
    }
    std::vector<char> buf(len + 1, 0);
    size_t copied = 0;
    if (napi_get_value_string_utf8(env, v, buf.data(), len + 1, &copied) != napi_ok) {
        return std::string();
    }
    return std::string(buf.data(), copied);
}

napi_value MakeString(napi_env env, const std::string &s)
{
    napi_value res = nullptr;
    napi_create_string_utf8(env, s.c_str(), s.size(), &res);
    return res;
}

napi_value NpuInitNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 4;
    napi_value args[4] = {nullptr, nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    std::string omDir = argc >= 1 ? GetUtf8Arg(env, args[0]) : std::string();
    std::string tokensText = argc >= 2 ? GetUtf8Arg(env, args[1]) : std::string();
    std::string flags = argc >= 3 ? GetUtf8Arg(env, args[2]) : std::string();
    std::string shortDir = argc >= 4 ? GetUtf8Arg(env, args[3]) : std::string();
    if (omDir.empty() || tokensText.empty()) {
        return MakeString(env, "ERR\tbad_args");
    }
    return MakeString(env, NpuInit(omDir, tokensText, flags, shortDir));
}

napi_value NpuTranscribeNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    if (argc < 1 || args[0] == nullptr) {
        return MakeString(env, "ERR\tno_samples");
    }
    bool isTa = false;
    if (napi_is_typedarray(env, args[0], &isTa) != napi_ok || !isTa) {
        return MakeString(env, "ERR\tnot_typedarray");
    }
    napi_typedarray_type type;
    size_t length = 0;
    void *data = nullptr;
    napi_value ab = nullptr;
    size_t byteOffset = 0;
    if (napi_get_typedarray_info(env, args[0], &type, &length, &data, &ab, &byteOffset) != napi_ok) {
        return MakeString(env, "ERR\ttypedarray_info");
    }
    if (type != napi_float32_array || data == nullptr) {
        return MakeString(env, "ERR\tsamples_not_float32");
    }
    // HarmonyOS napi_get_typedarray_info 返回的 length/byteOffset 语义按字节处理更稳妥：
    // 以底层 ArrayBuffer 的 byteLength 反推 Float32 元素个数，避免越界读入相邻内存。
    void *abData = nullptr;
    size_t abBytes = 0;
    if (ab == nullptr || napi_get_arraybuffer_info(env, ab, &abData, &abBytes) != napi_ok || abBytes <= byteOffset) {
        return MakeString(env, "ERR\tsamples_ab");
    }
    size_t count = (abBytes - byteOffset) / sizeof(float);
    if (count == 0) {
        return MakeString(env, "ERR\tempty_samples");
    }
    std::vector<float> samples(static_cast<const float *>(data), static_cast<const float *>(data) + count);
    return MakeString(env, NpuTranscribe(samples.data(), static_cast<int>(samples.size())));
}

napi_value NpuStatusNapi(napi_env env, napi_callback_info info)
{
    (void)info;
    return MakeString(env, NpuStatus());
}

napi_value NpuReleaseNapi(napi_env env, napi_callback_info info)
{
    (void)info;
    NpuRelease();
    napi_value undef = nullptr;
    napi_get_undefined(env, &undef);
    return undef;
}

}  // namespace

extern "C" void RegisterTaoCann(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"cannProbe", nullptr, ProbeNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"cannChain", nullptr, ChainNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"cannScale", nullptr, ScaleNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"cannRealAlign", nullptr, AlignNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"cannDyn1", nullptr, Dyn1Napi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"npuInit", nullptr, NpuInitNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"npuTranscribe", nullptr, NpuTranscribeNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"npuStatus", nullptr, NpuStatusNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"npuRelease", nullptr, NpuReleaseNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
}