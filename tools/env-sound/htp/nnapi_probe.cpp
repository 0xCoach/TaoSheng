// 对已还原的候选图做设备检查。没有可见加速器或需要 CPU 分区时失败退出。
#include <android/NeuralNetworks.h>
#include <nnapi_provider_factory.h>
#include <onnxruntime_cxx_api.h>
#include <algorithm>
#include <vector>
#include <cmath>
#include <cstdio>
#include <fstream>

int main(int argc, char **argv) try {
    if (argc != 3) return 2;
    uint32_t count = 0;
    if (ANeuralNetworks_getDeviceCount(&count)) return 3;
    bool accelerator = false;
    for (uint32_t i = 0; i < count; ++i) {
        ANeuralNetworksDevice *dev = nullptr;
        const char *name = nullptr;
        int32_t type = 0;
        if (ANeuralNetworks_getDevice(i, &dev) || ANeuralNetworksDevice_getName(dev, &name) ||
            ANeuralNetworksDevice_getType(dev, &type)) return 4;
        std::fprintf(stderr, "NNAPI %s type=%d\n", name, type);
        accelerator |= type == ANEURALNETWORKS_DEVICE_ACCELERATOR;
    }
    if (!accelerator) return 5;
    Ort::Env env(ORT_LOGGING_LEVEL_WARNING, "EnvNNAPI");
    Ort::SessionOptions options;
    options.SetIntraOpNumThreads(1);
    options.SetGraphOptimizationLevel(GraphOptimizationLevel::ORT_ENABLE_BASIC);
    options.AddConfigEntry("session.disable_cpu_ep_fallback", "1");
    Ort::ThrowOnError(OrtSessionOptionsAppendExecutionProvider_Nnapi(options, NNAPI_FLAG_CPU_DISABLED));
    Ort::Session session(env, argv[1], options);
    auto mem = Ort::MemoryInfo::CreateCpu(OrtArenaAllocator, OrtMemTypeDefault);
    constexpr int64_t dims[] = {1, 1000, 80};
    const char *inputs[] = {"x"}, *outputs[] = {"logits"};
    std::vector<float> x(1000 * 80);
    std::ifstream f(argv[2], std::ios::binary);
    if (!f) return 6;
    size_t rows = 0;
    while (f.peek() != EOF) {
        if (!f.read(reinterpret_cast<char *>(x.data()), x.size() * sizeof(float))) return 7;
        auto input = Ort::Value::CreateTensor<float>(mem, x.data(), x.size(), dims, 3);
        auto out = session.Run(Ort::RunOptions{nullptr}, inputs, &input, 1, outputs, 1);
        auto info = out[0].GetTensorTypeAndShapeInfo();
        if (info.GetElementCount() != 527 || info.GetElementType() != ONNX_TENSOR_ELEMENT_DATA_TYPE_FLOAT)
            return 8;
        const float *y = out[0].GetTensorData<float>();
        if (!std::all_of(y, y + 527, [](float v) {return std::isfinite(v) && v >= 0 && v <= 1;}))
            return 9;
        if (std::fwrite(y, sizeof(float), 527, stdout) != 527) return 10;
        ++rows;
    }
    return rows && !f.bad() && !std::fflush(stdout) ? 0 : 11;
} catch (const std::exception &error) {
    std::fprintf(stderr, "%s\n", error.what());
    return 12;
}
