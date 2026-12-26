/*
 * 涛声鸿蒙版 · WAV(PCM16 mono) → M4A(AAC-LC) 离线转码。
 *
 * 为什么要有这个模块：WAV 一天八小时接近 900MB，微信/飞书传不动，等于导出了也没法用；
 * 原版 TaoSheng 走的就是 M4A。系统没有 ArkTS 侧的转码接口，只有 native 的
 * OH_AudioCodec（同步模式）+ OH_AVMuxer，所以这里用 NAPI 包一层。
 *
 * 设计要点：
 * 1. 全同步：Query/Get/Push/Free 由本模块顺序调用，不起回调线程，转码在一个 napi 调用里跑完。
 * 2. 段与段的拼接由 ArkTS 侧先写成一条 WAV，这里只认「标准 WAV，PCM16 单声道」，
 *    不猜格式；sampleRate 从 fmt 读，不写死 16000。
 * 3. 最后一帧不足 1024 samples 必须补零再送，AAC 编码器按 1024 一帧，短帧会丢尾。
 * 4. 任何一步失败都把错误码返回给 ArkTS，由它决定退回 WAV —— 不做「静默产出半成品」。
 */
#include <napi/native_api.h>
#include <multimedia/player_framework/native_avcodec_audiocodec.h>
#include <multimedia/player_framework/native_avcodec_base.h>
#include <multimedia/player_framework/native_avbuffer.h>
#include <multimedia/player_framework/native_avformat.h>
#include <multimedia/player_framework/native_avmuxer.h>
#include <multimedia/player_framework/native_avcapability.h>
#include <hilog/log.h>

#include <fcntl.h>
#include <unistd.h>
#include <sys/stat.h>

#include <cstdio>
#include <cstring>
#include <cstdint>

extern "C" void RegisterTaoMslite(napi_env env, napi_value exports);
extern "C" void RegisterTaoCann(napi_env env, napi_value exports);
extern "C" void RegisterTaoAudioTagging(napi_env env, napi_value exports);
extern "C" void RegisterTaoSpeakerEmbed(napi_env env, napi_value exports);
extern "C" void RegisterTaoDiarize(napi_env env, napi_value exports);
extern "C" void RegisterTaoVad(napi_env env, napi_value exports);

namespace {

#undef LOG_DOMAIN
#undef LOG_TAG
#define LOG_DOMAIN 0x0001
#define LOG_TAG "TAOSHENG_AAC"

constexpr int32_t kFrameSamples = 1024;
constexpr int32_t kPcmBytesPerFrame = kFrameSamples * 2;   // mono s16le

// 错误码：负数返回给 ArkTS，-1..-9 是参数/文件层，-10..-19 是编码器层，-20..-29 是封装层。
constexpr int32_t E_INPUT_OPEN = -1;
constexpr int32_t E_INPUT_FORMAT = -2;
constexpr int32_t E_NO_DATA = -3;
constexpr int32_t E_OUTPUT_OPEN = -4;
constexpr int32_t E_CODEC_CREATE = -10;
constexpr int32_t E_CODEC_CONFIG = -11;
constexpr int32_t E_CODEC_PREPARE = -12;
constexpr int32_t E_CODEC_START = -13;
constexpr int32_t E_ENCODE_LOOP = -14;
constexpr int32_t E_MUXER_CREATE = -20;
constexpr int32_t E_MUXER_TRACK = -21;
constexpr int32_t E_MUXER_START = -22;
constexpr int32_t E_MUXER_WRITE = -23;

struct WavInfo {
    int32_t sampleRate = 0;
    int32_t channels = 0;
    int32_t bits = 0;
    int64_t dataOff = 0;
    int64_t dataBytes = 0;
};

void LogI(const char *msg, int64_t a, int64_t b)
{
    OH_LOG_INFO(LOG_APP, "[%{public}s] %{public}s a=%{public}ld b=%{public}ld", LOG_TAG, msg,
                static_cast<long>(a), static_cast<long>(b));
}

void LogS(const char *msg, const char *s, int64_t v)
{
    OH_LOG_INFO(LOG_APP, "[%{public}s] %{public}s s=%{public}s v=%{public}ld", LOG_TAG, msg, s,
                static_cast<long>(v));
}

/** 列出本机所有音频编码器：判断「能不能真的压到 32k」要靠这张表，不靠猜。 */
void LogAudioEncoders()
{
    uint32_t n = 0;
    OH_AVCapability **list = OH_AVCodec_GetCapabilityList(OH_AVCODEC_TYPE_AUDIO_ENCODER, &n);
    LogI("audio_encoder_count", static_cast<int64_t>(n), 0);
    if (list == nullptr) {
        return;
    }
    for (uint32_t i = 0; i < n; i++) {
        const char *name = OH_AVCapability_GetName(list[i]);
        const char *mime = OH_AVCapability_GetMimeType(list[i]);
        int64_t hw = OH_AVCapability_IsHardware(list[i]) ? 1 : 0;
        LogS("audio_encoder", name == nullptr ? "?" : name, hw);
        if (mime != nullptr && strstr(mime, "aac") != nullptr) {
            OH_AVRange br;
            br.minVal = 0;
            br.maxVal = 0;
            if (OH_AVCapability_GetEncoderBitrateRange(list[i], &br) == AV_ERR_OK) {
                LogS("aac_encoder_range", name == nullptr ? "?" : name, br.minVal);
                LogI("aac_range_max", br.maxVal, hw);
            }
        }
    }
}

/**
 * 把期望码率夹进编码器真实能力区间。
 *
 * 为什么必须有这一步：这台机器的 AAC 编码器并不接受 32kbps，直接给 32000 会被它按自己的下限编，
 * 实测落成 96kbps —— 预估 11MB、到手 35MB，用户会认定「假压缩」。所以码率只认能力区间，
 * 夹完的值同时用于 Configure 和 UI 预估，保证「看到的体积」= 「导出的体积」。
 */
int32_t ClampBitrate(int32_t want)
{
    static int32_t cachedMin = -1;
    static int32_t cachedMax = -1;
    if (cachedMin >= 0) {
        if (cachedMin > 0 && want < cachedMin) {
            return cachedMin;
        }
        if (cachedMax > 0 && want > cachedMax) {
            return cachedMax;
        }
        return want;
    }
    OH_AVCapability *cap = OH_AVCodec_GetCapability(OH_AVCODEC_MIMETYPE_AUDIO_AAC, true);
    if (cap == nullptr) {
        LogI("capability_null", want, 0);
        cachedMin = 0;
        cachedMax = 0;
        return want;
    }
    OH_AVRange range;
    range.minVal = 0;
    range.maxVal = 0;
    if (OH_AVCapability_GetEncoderBitrateRange(cap, &range) != AV_ERR_OK) {
        cachedMin = 0;
        cachedMax = 0;
        return want;
    }
    LogI("codec_bitrate_range", range.minVal, range.maxVal);
    LogAudioEncoders();
    cachedMin = range.minVal;
    cachedMax = range.maxVal;
    int32_t got = want;
    if (cachedMin > 0 && got < cachedMin) {
        got = cachedMin;
    }
    if (cachedMax > 0 && got > cachedMax) {
        got = cachedMax;
    }
    return got;
}

uint32_t RdU32(const unsigned char *p)
{
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

bool ParseWav(FILE *f, WavInfo &info)
{
    unsigned char hdr[12];
    if (fread(hdr, 1, 12, f) != 12) {
        return false;
    }
    if (memcmp(hdr, "RIFF", 4) != 0 || memcmp(hdr + 8, "WAVE", 4) != 0) {
        return false;
    }
    if (fseek(f, 0, SEEK_END) != 0) {
        return false;
    }
    int64_t total = ftell(f);
    if (total <= 12) {
        return false;
    }
    if (fseek(f, 12, SEEK_SET) != 0) {
        return false;
    }
    bool hasFmt = false;
    int64_t dataOff = -1;
    int64_t dataBytes = 0;
    while (ftell(f) + 8 <= total) {
        unsigned char ch[8];
        if (fread(ch, 1, 8, f) != 8) {
            break;
        }
        uint32_t sz = RdU32(ch + 4);
        long here = ftell(f);
        if (memcmp(ch, "fmt ", 4) == 0) {
            unsigned char fmt[16];
            if (sz < 16 || fread(fmt, 1, 16, f) != 16) {
                return false;
            }
            info.channels = fmt[2] | (fmt[3] << 8);
            info.sampleRate = static_cast<int32_t>(RdU32(fmt + 4));
            info.bits = fmt[14] | (fmt[15] << 8);
            hasFmt = true;
            if (fseek(f, static_cast<long>(here + sz), SEEK_SET) != 0) {
                return false;
            }
        } else if (memcmp(ch, "data", 4) == 0) {
            dataOff = here;
            int64_t remain = total - here;
            dataBytes = (static_cast<int64_t>(sz) <= remain) ? static_cast<int64_t>(sz) : remain;
            if (fseek(f, static_cast<long>(here + sz), SEEK_SET) != 0) {
                return false;
            }
        } else {
            if (fseek(f, static_cast<long>(here + sz + (sz & 1)), SEEK_SET) != 0) {
                return false;
            }
        }
    }
    if (!hasFmt || dataOff < 0 || dataBytes <= 0) {
        return false;
    }
    info.dataOff = dataOff;
    info.dataBytes = dataBytes;
    return true;
}

struct EncodeCtx {
    FILE *fin = nullptr;
    int32_t outFd = -1;
    OH_AVCodec *codec = nullptr;
    OH_AVMuxer *muxer = nullptr;
    int32_t track = -1;
    int64_t sampleRate = 0;
};

void Released(EncodeCtx &c)
{
    if (c.muxer != nullptr) {
        OH_AVMuxer_Stop(c.muxer);
        OH_AVMuxer_Destroy(c.muxer);
        c.muxer = nullptr;
    }
    if (c.codec != nullptr) {
        OH_AudioCodec_Stop(c.codec);
        OH_AudioCodec_Destroy(c.codec);
        c.codec = nullptr;
    }
    if (c.outFd >= 0) {
        close(c.outFd);
        c.outFd = -1;
    }
    if (c.fin != nullptr) {
        fclose(c.fin);
        c.fin = nullptr;
    }
}

/** 第一次拿到有效输出时再建 muxer：需要编码器给出的实际输出 format（含 AAC 配置）。 */
int32_t EnsureMuxer(EncodeCtx &c)
{
    if (c.muxer != nullptr) {
        return 0;
    }
    OH_AVFormat *of = OH_AudioCodec_GetOutputDescription(c.codec);
    if (of == nullptr) {
        LogI("get_output_desc_null", 0, 0);
        return E_MUXER_CREATE;
    }
    // 音轨必须显式声明是音频，否则 AVMuxer 按视频轨处理。
    OH_AVFormat_SetIntValue(of, OH_MD_KEY_TRACK_TYPE, MEDIA_TYPE_AUD);
    // 打一次编码器自报的码率/采样率，用来核对「预估体积」和「落盘体积」是不是同一口径。
    int32_t br = 0;
    int32_t sr = 0;
    OH_AVFormat_GetIntValue(of, OH_MD_KEY_BITRATE, &br);
    OH_AVFormat_GetIntValue(of, OH_MD_KEY_AUD_SAMPLE_RATE, &sr);
    LogI("out_desc_bitrate", br, sr);
    c.muxer = OH_AVMuxer_Create(c.outFd, AV_OUTPUT_FORMAT_M4A);
    if (c.muxer == nullptr) {
        LogI("muxer_create_fail", 0, 0);
        OH_AVFormat_Destroy(of);
        return E_MUXER_CREATE;
    }
    OH_AVErrCode r = OH_AVMuxer_AddTrack(c.muxer, &c.track, of);
    OH_AVFormat_Destroy(of);
    if (r != AV_ERR_OK) {
        LogI("muxer_add_track_fail", static_cast<int64_t>(r), 0);
        return E_MUXER_TRACK;
    }
    r = OH_AVMuxer_Start(c.muxer);
    if (r != AV_ERR_OK) {
        LogI("muxer_start_fail", static_cast<int64_t>(r), 0);
        return E_MUXER_START;
    }
    LogI("muxer_ready", c.track, 0);
    return 0;
}

int32_t EncodeWavToM4a(const char *inPath, const char *outPath, int32_t bitrate)
{
    EncodeCtx c;
    c.fin = fopen(inPath, "rb");
    if (c.fin == nullptr) {
        return E_INPUT_OPEN;
    }
    struct stat st;
    WavInfo info;
    if (!ParseWav(c.fin, info)) {
        Released(c);
        return E_INPUT_FORMAT;
    }
    if (info.channels != 1 || info.bits != 16) {
        LogI("unsupported_wav", info.channels, info.bits);
        Released(c);
        return E_INPUT_FORMAT;
    }
    // 码率只认编码器能力区间：给不进去的值会被静默回落，体积就和预估对不上了。
    bitrate = ClampBitrate(bitrate);
    c.sampleRate = info.sampleRate > 0 ? info.sampleRate : 16000;

    c.outFd = open(outPath, O_CREAT | O_RDWR | O_TRUNC, 0644);
    if (c.outFd < 0) {
        Released(c);
        return E_OUTPUT_OPEN;
    }

    // 本机有两个 AAC 编码器：Vendor.AAC（华为定制，实测忽略 BITRATE、固定 96kbps）与标准 AAC。
    // 优先用标准那个，它能按我们给的码率编；拿不到再退回按 mime 取默认。
    c.codec = OH_AudioCodec_CreateByName("OH.Media.Codec.Encoder.Audio.AAC");
    if (c.codec != nullptr) {
        LogI("codec_by_name", 1, 0);
    } else {
        LogI("codec_by_name", 0, 0);
        c.codec = OH_AudioCodec_CreateByMime("audio/mp4a-latm", true);
    }
    if (c.codec == nullptr) {
        LogI("codec_create_null", 0, 0);
        Released(c);
        return E_CODEC_CREATE;
    }
    OH_AVFormat *fmt = OH_AVFormat_Create();
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_AUD_SAMPLE_RATE, static_cast<int32_t>(c.sampleRate));
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_AUD_CHANNEL_COUNT, info.channels);
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_BITRATE, bitrate);
    // 部分编码器只认 MAX_BITRATE：只给 BITRATE 时会被静默忽略，实测按 96kbps 编。
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_MAX_BITRATE, bitrate);
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_AUDIO_SAMPLE_FORMAT, SAMPLE_S16LE);
    // 同步模式：只有开了它，QueryInputBuffer/QueryOutputBuffer 这套才可用（API 20+）。
    OH_AVFormat_SetIntValue(fmt, OH_MD_KEY_ENABLE_SYNC_MODE, 1);
    OH_AVErrCode r = OH_AudioCodec_Configure(c.codec, fmt);
    OH_AVFormat_Destroy(fmt);
    if (r != AV_ERR_OK) {
        LogI("codec_configure_fail", static_cast<int64_t>(r), 0);
        Released(c);
        return E_CODEC_CONFIG;
    }
    r = OH_AudioCodec_Prepare(c.codec);
    if (r != AV_ERR_OK) {
        LogI("codec_prepare_fail", static_cast<int64_t>(r), 0);
        Released(c);
        return E_CODEC_PREPARE;
    }
    r = OH_AudioCodec_Start(c.codec);
    if (r != AV_ERR_OK) {
        LogI("codec_start_fail", static_cast<int64_t>(r), 0);
        Released(c);
        return E_CODEC_START;
    }
    LogI("codec_started", c.sampleRate, bitrate);

    if (fseek(c.fin, static_cast<long>(info.dataOff), SEEK_SET) != 0) {
        Released(c);
        return E_INPUT_FORMAT;
    }

    unsigned char pcm[kPcmBytesPerFrame];
    int64_t samplesDone = 0;
    bool eosPushed = false;
    bool done = false;
    int32_t result = 0;
    int32_t guard = 0;

    while (!done) {
        if (++guard > 20000000) {   // 防死循环：正常一小时音频也就 6 万次
            LogI("loop_guard", guard, 0);
            result = E_ENCODE_LOOP;
            break;
        }
        if (!eosPushed) {
            uint32_t iidx = 0;
            OH_AVErrCode qr = OH_AudioCodec_QueryInputBuffer(c.codec, &iidx, 5000);
            if (qr == AV_ERR_OK) {
                OH_AVBuffer *ib = OH_AudioCodec_GetInputBuffer(c.codec, iidx);
                if (ib == nullptr) {
                    result = E_ENCODE_LOOP;
                    break;
                }
                size_t got = fread(pcm, 1, kPcmBytesPerFrame, c.fin);
                bool last = got < static_cast<size_t>(kPcmBytesPerFrame);
                if (last && got > 0) {
                    // 补零到整帧，否则尾音会被编码器丢掉。
                    memset(pcm + got, 0, kPcmBytesPerFrame - got);
                }
                uint8_t *dst = OH_AVBuffer_GetAddr(ib);
                if (dst == nullptr) {
                    result = E_ENCODE_LOOP;
                    break;
                }
                memcpy(dst, pcm, kPcmBytesPerFrame);
                OH_AVCodecBufferAttr attr;
                attr.pts = static_cast<int64_t>(samplesDone * 1000000LL / c.sampleRate);
                attr.size = kPcmBytesPerFrame;
                attr.offset = 0;
                attr.flags = last ? AVCODEC_BUFFER_FLAGS_EOS : AVCODEC_BUFFER_FLAGS_NONE;
                OH_AVBuffer_SetBufferAttr(ib, &attr);
                OH_AVErrCode pr = OH_AudioCodec_PushInputBuffer(c.codec, iidx);
                if (pr != AV_ERR_OK) {
                    LogI("push_fail", static_cast<int64_t>(pr), samplesDone);
                    result = E_ENCODE_LOOP;
                    break;
                }
                samplesDone += kFrameSamples;
                if (last) {
                    eosPushed = true;
                }
            } else if (qr != AV_ERR_TRY_AGAIN_LATER) {
                LogI("query_in_fail", static_cast<int64_t>(qr), samplesDone);
                result = E_ENCODE_LOOP;
                break;
            }
        }

        uint32_t oidx = 0;
        OH_AVErrCode qo = OH_AudioCodec_QueryOutputBuffer(c.codec, &oidx, 10000);
        if (qo == AV_ERR_OK) {
            OH_AVBuffer *ob = OH_AudioCodec_GetOutputBuffer(c.codec, oidx);
            if (ob == nullptr) {
                result = E_ENCODE_LOOP;
                break;
            }
            OH_AVCodecBufferAttr oa;
            OH_AVBuffer_GetBufferAttr(ob, &oa);
            if (oa.size > 0) {
                int32_t mr = EnsureMuxer(c);
                if (mr != 0) {
                    OH_AudioCodec_FreeOutputBuffer(c.codec, oidx);
                    result = mr;
                    break;
                }
                OH_AVErrCode wr = OH_AVMuxer_WriteSampleBuffer(c.muxer, static_cast<uint32_t>(c.track), ob);
                if (wr != AV_ERR_OK) {
                    LogI("muxer_write_fail", static_cast<int64_t>(wr), samplesDone);
                    OH_AudioCodec_FreeOutputBuffer(c.codec, oidx);
                    result = E_MUXER_WRITE;
                    break;
                }
            }
            bool isEos = (oa.flags & AVCODEC_BUFFER_FLAGS_EOS) != 0;
            OH_AudioCodec_FreeOutputBuffer(c.codec, oidx);
            if (isEos) {
                done = true;
            }
        } else if (qo != AV_ERR_TRY_AGAIN_LATER) {
            LogI("query_out_fail", static_cast<int64_t>(qo), samplesDone);
            result = E_ENCODE_LOOP;
            break;
        }
        if (eosPushed && !done) {
            // 已经送完 EOS 但还没拿到结束标志，继续轮询输出（不加延时，编码器很快）。
            continue;
        }
    }

    int64_t samples = samplesDone;
    Released(c);

    if (result != 0) {
        unlink(outPath);   // 半成品不留：宁可让上层退回 WAV，也不给一个打不开的 m4a
        LogI("encode_fail", result, samples);
        return result;
    }
    struct stat ost;
    if (stat(outPath, &ost) != 0) {
        return E_OUTPUT_OPEN;
    }
    LogI("encode_ok", ost.st_size, samples);
    if (ost.st_size <= 0) {
        unlink(outPath);
        return E_OUTPUT_OPEN;
    }
    return static_cast<int32_t>(ost.st_size > 0x7FFFFFFF ? 0x7FFFFFFF : ost.st_size);
}

napi_value EncodeNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 3;
    napi_value args[3] = {nullptr, nullptr, nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);

    char inPath[1024] = {0};
    char outPath[1024] = {0};
    size_t len = 0;
    if (argc < 2) {
        napi_value ret;
        napi_create_int32(env, E_INPUT_OPEN, &ret);
        return ret;
    }
    napi_get_value_string_utf8(env, args[0], inPath, sizeof(inPath), &len);
    napi_get_value_string_utf8(env, args[1], outPath, sizeof(outPath), &len);
    int32_t bitrate = 32000;
    if (argc >= 3) {
        napi_get_value_int32(env, args[2], &bitrate);
    }
    if (bitrate < 8000) {
        bitrate = 32000;
    }
    int32_t r = EncodeWavToM4a(inPath, outPath, bitrate);

    napi_value ret;
    napi_create_int32(env, r, &ret);
    return ret;
}

napi_value BitrateNapi(napi_env env, napi_callback_info info)
{
    size_t argc = 1;
    napi_value args[1] = {nullptr};
    napi_get_cb_info(env, info, &argc, args, nullptr, nullptr);
    int32_t want = 32000;
    if (argc >= 1) {
        napi_get_value_int32(env, args[0], &want);
    }
    if (want < 8000) {
        want = 32000;
    }
    napi_value ret;
    napi_create_int32(env, ClampBitrate(want), &ret);
    return ret;
}

napi_value Init(napi_env env, napi_value exports)
{
    napi_property_descriptor desc[] = {
        {"encodeWavToM4a", nullptr, EncodeNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
        {"aacBitrate", nullptr, BitrateNapi, nullptr, nullptr, nullptr, napi_default, nullptr},
    };
    napi_define_properties(env, exports, sizeof(desc) / sizeof(desc[0]), desc);
    RegisterTaoMslite(env, exports);
    RegisterTaoCann(env, exports);
    RegisterTaoAudioTagging(env, exports);
    RegisterTaoSpeakerEmbed(env, exports);
    RegisterTaoDiarize(env, exports);
    RegisterTaoVad(env, exports);
    return exports;
}

napi_module g_module = {
    .nm_version = 1,
    .nm_flags = 0,
    .nm_filename = nullptr,
    .nm_register_func = Init,
    .nm_modname = "taoaac",
    .nm_priv = nullptr,
    .reserved = {0},
};

}   // namespace

extern "C" __attribute__((constructor)) void RegistTaoAacModule()
{
    napi_module_register(&g_module);
}


