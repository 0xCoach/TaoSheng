// macOS，运行方法见卡 306。用同版 C API 显式归还事件、流和会话，独立于 JVM 堆。
#include <sherpa-onnx/c-api/c-api.h>
#include <mach/mach.h>
#include <malloc/malloc.h>
#include <sys/resource.h>
#include <algorithm>
#include <array>
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <random>
#include <string>
#include <thread>
#include <vector>

static void sample(int i, int windows, int sessions, const char *phase) {
    mach_task_basic_info_data_t info{};
    mach_msg_type_number_t count = MACH_TASK_BASIC_INFO_COUNT;
    assert(task_info(mach_task_self(), MACH_TASK_BASIC_INFO,
                     reinterpret_cast<task_info_t>(&info), &count) == KERN_SUCCESS);
    malloc_statistics_t stats{};
    malloc_zone_statistics(nullptr, &stats);
    rusage usage{};
    getrusage(RUSAGE_SELF, &usage);
    constexpr double mib = 1048576.;
    printf("%d,%d,%d,%s,%.3f,%.3f,%.3f\n", i, windows, sessions, phase,
           stats.size_in_use / mib, info.resident_size / mib, usage.ru_maxrss / mib);
    fflush(stdout);
}

int main(int argc, char **argv) {
    if (argc != 5 && argc != 6) {
        fprintf(stderr, "用法：probe 模型目录 推理次数 每批次数(0=不复用) short|fixed|mixed|sweep [配置文件]\n");
        return 2;
    }
    const std::string dir = argv[1], mode = argv[4];
    const int n = std::stoi(argv[2]), batch = std::stoi(argv[3]);
    assert(n > 0 && batch >= 0);
    assert(mode == "short" || mode == "fixed" || mode == "mixed" || mode == "sweep");
    assert(!strcmp(SherpaOnnxGetVersionStr(), "1.13.8"));
    const auto model = dir + "/model.int8.onnx", labels = dir + "/class_labels_indices.csv";
    SherpaOnnxAudioTaggingConfig cfg{};
    cfg.model.zipformer.model = model.c_str();
    cfg.model.num_threads = 2;
    const std::string provider = argc == 6 ? std::string("cpu:") + argv[5] : "cpu";
    cfg.model.provider = provider.c_str();
    cfg.labels = labels.c_str();
    cfg.top_k = 527;
    std::mt19937 rnd(306);
    std::vector<float> x(480256);
    for (float &s : x) s = (int(rnd() % 4096) - 2048) / 32768.f;
    const SherpaOnnxAudioTagging *t = nullptr;
    int windows = 0, sessions = 0;
    uint64_t hash = 0;
    puts("calls,windows,sessions,phase,live_MiB,rss_MiB,peak_MiB");
    sample(0, 0, 0, "start");
    for (int i = 1; i <= n; ++i) {
        if (!t) {
            t = SherpaOnnxCreateAudioTagging(&cfg);
            assert(t);
            ++sessions;
        }
        int length = 16000;
        if (mode == "short") length += i * 163 % 64000;
        // 每次增加一个特征帧，穿插分窗临界值。先用长窗预热，分离工作区扩容与新形状的开销。
        if (mode == "sweep") {
            length = 16000 + ((i - 1) % 2901) * 160;
            if (i % 50 == 2) length = 479744;
            if (i % 50 == 3) length = 480000;
            if (i % 50 == 4) length = 480256;
            if (i % 50 == 5) length = 16000 + (i * 12347 % 464001);
        }
        if (mode == "mixed") {
            length = 16000 + (i * 977 % 64000);
            if (i % 20 == 0) length = 479744;
            if (i % 20 == 1) length = 480000;
            if (i % 20 == 2) length = 480256;
            if (i % 20 == 3) length = 16000 + (i * 12347 % 464001);
        }
        std::array<float, 527> scores{};
        auto run = [&](int offset, int size) {
            auto *s = SherpaOnnxAudioTaggingCreateOfflineStream(t);
            assert(s);
            SherpaOnnxAcceptWaveformOffline(s, 16000, x.data() + offset, size);
            auto *events = SherpaOnnxAudioTaggingCompute(t, s, 527);
            assert(events);
            for (int k = 0; k < 527; ++k) {
                const auto *e = events[k];
                assert(e && e->prob >= 0 && e->prob <= 1);
                auto &score = scores.at(e->index);
                score = std::max(score, e->prob);
            }
            // 逐窗校验截至此窗的 527 个分类最大值，按类别下标排序。
            for (auto f : scores) {
                uint32_t bits;
                memcpy(&bits, &f, sizeof(bits));
                hash = hash * 1000003 + bits;
            }
            SherpaOnnxAudioTaggingFreeResults(events);
            SherpaOnnxDestroyOfflineStream(s);
            ++windows;
        };
        if (length <= 480000) run(0, length);
        else for (int at : {0, (length - 160000) / 2, length - 160000}) run(at, 160000);
        bool release = !batch || i % batch == 0 || i == n;
        bool report = i <= 3 || i % 25 == 0 || i == n;
        if (report) sample(i, windows, sessions, "active");
        if (release) {
            // 模拟转写协程在环境音工作线程以外归还批次，等待销毁后再采样。
            if (batch) std::thread(SherpaOnnxDestroyAudioTagging, t).join();
            else SherpaOnnxDestroyAudioTagging(t);
            t = nullptr;
            if (report || batch > 1) sample(i, windows, sessions, "released");
        }
    }
    fprintf(stderr, "scores=%016llx\n", hash);
}
