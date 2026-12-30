#include "vx_htp.hpp"
#include <HTP/QnnHtpDevice.h>
#include <QnnInterface.h>
#include <System/QnnSystemInterface.h>
#include <algorithm>
#include <array>
#include <cmath>
#include <dlfcn.h>
#include <fcntl.h>
#include <stdexcept>
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include <vector>
using namespace std;
thread_local VoxHtp *voxEncoder = nullptr;
#define REQUIRE(c)                                                             \
  do {                                                                         \
    if (!(c))                                                                  \
      throw runtime_error("Vox HTP validation " + to_string(__LINE__));        \
  } while (0)
#define OK(c)                                                                  \
  do {                                                                         \
    auto _rc = (c);                                                            \
    if (_rc != QNN_SUCCESS)                                                    \
      throw runtime_error("Vox QNN call " + to_string(__LINE__) +              \
                          " rc=" + to_string(_rc));                            \
  } while (0)
namespace {
struct Slot {
  const char *i, *o;
  uint32_t count;
  vector<uint32_t> shape;
};
const Slot layout[] = {
#include "io.inc"
};
static_assert(sizeof(layout) / sizeof(layout[0]) == 74);
constexpr int masks[] = {240, 120, 60, 30};
struct Edge {
  vector<unsigned char> storage[2];
  uint32_t length = 0;
  void bind(Qnn_Tensor_t &t, void *ptr) {
    t.v1.memType = QNN_TENSORMEMTYPE_RAW;
    t.v1.clientBuf.data = ptr;
    t.v1.clientBuf.dataSize = length;
  }
};
} // namespace
struct VoxHtp::Impl {
  Qnn_GraphHandle_t graph{};
  vector<Qnn_Tensor_t> input, output;
  array<Edge, 78> buffers;
  array<int, 78> inPos;
  array<int, 74> outPos;
  int steps = 0;
  void *qh = nullptr;
  void *sh = nullptr;
  QNN_INTERFACE_VER_TYPE api{};
  QNN_SYSTEM_INTERFACE_VER_TYPE sys{};
  Qnn_BackendHandle_t backend{};
  Qnn_DeviceHandle_t device{};
  Qnn_ContextHandle_t c{};
  QnnSystemContext_Handle_t sc{};
  QnnHtpDevice_PerfInfrastructure_t perf{};
  uint32_t client = 0;
  bool voted = false;
  ~Impl() {
    end();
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
    REQUIRE(n == 1 && a && a[0]);
    api = a[0]->QNN_INTERFACE_VER_NAME;
    const QnnSystemInterface_t **b = nullptr;
    auto getSys = (decltype(&QnnSystemInterface_getProviders))dlsym(
        sh, "QnnSystemInterface_getProviders");
    REQUIRE(getSys);
    OK(getSys(&b, &n));
    REQUIRE(n == 1 && b && b[0]);
    sys = b[0]->QNN_SYSTEM_INTERFACE_VER_NAME;
    OK(api.backendCreate(nullptr, nullptr, &backend));
    OK(api.deviceCreate(nullptr, nullptr, &device));
  }
  void match(Qnn_Tensor_t &t, int pos, bool out) {
    auto &v = t.v1;
    REQUIRE(v.name && v.dimensions && v.rank <= 4 && v.rank >= 1);
    string name = v.name;
    int id = -1;
    for (int i = 0; i < 74; i++)
      if (name == (out ? layout[i].o : layout[i].i))
        id = i;
    if (!out)
      for (int i = 0; i < 4; i++)
        if (name == "mask" + to_string(masks[i]))
          id = i + 74;
    REQUIRE(id >= 0);
    auto &slot = buffers[id];
    int &loc = out ? outPos[id] : inPos[id];
    REQUIRE(loc == -1);
    loc = pos;
    vector<uint32_t> dims(v.dimensions, v.dimensions + v.rank);
    if (id < 74) {
      auto shape =
          (id == 0 && out) ? vector<uint32_t>{1, 24, 512} : layout[id].shape;
      REQUIRE(dims == shape);
      REQUIRE(v.dataType ==
              (id == 0 ? QNN_DATATYPE_FLOAT_32 : QNN_DATATYPE_FLOAT_16));
      int bytes = (id == 0 ? 4 : 2) * layout[id].count;
      if (out)
        REQUIRE(slot.length == bytes);
      slot.length = bytes;
      if (!out && id > 0)
        for (auto &s : slot.storage)
          s.resize(slot.length);
    } else {
      int m = masks[id - 74];
      REQUIRE(v.dataType == QNN_DATATYPE_BOOL_8 &&
              dims == vector<uint32_t>({1, 1, 1, (unsigned)m}));
      slot.length = m;
      slot.storage[0].resize(m);
    }
  }
  template <class Info> void add(const Info &x) {
    REQUIRE(x.graphName && string(x.graphName) == "encoder_0");
    REQUIRE(x.numGraphInputs == 78 && x.numGraphOutputs == 74 &&
            x.graphInputs && x.graphOutputs);
    input.assign(x.graphInputs, x.graphInputs + x.numGraphInputs);
    output.assign(x.graphOutputs, x.graphOutputs + x.numGraphOutputs);
    inPos.fill(-1);
    outPos.fill(-1);
    for (int i = 0; i < input.size(); i++)
      match(input[i], i, false);
    for (int i = 0; i < output.size(); i++)
      match(output[i], i, true);
    OK(api.graphRetrieve(c, x.graphName, &graph));
  }
  template <class Info> void parse(const Info &info) {
    REQUIRE(info.numGraphs == 1 && info.graphs);
    auto &g = info.graphs[0];
    switch (g.version) {
    case 1:
      add(g.graphInfoV1);
      break;
    case 2:
      add(g.graphInfoV2);
      break;
    case 3:
      add(g.graphInfoV3);
      break;
    default:
      throw runtime_error("unexpected graph version");
    }
  }
  void load(const char *file) {
    int fd = open(file, O_RDONLY | O_CLOEXEC);
    REQUIRE(fd >= 0);
    off_t n = lseek(fd, 0, SEEK_END);
    void *ptr = n == 61935616 ? mmap(nullptr, n, PROT_READ | PROT_WRITE,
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
      parse(b->contextBinaryInfoV1);
      break;
    case 2:
      parse(b->contextBinaryInfoV2);
      break;
    case 3:
      parse(b->contextBinaryInfoV3);
      break;
    default:
      throw runtime_error("bad binary version");
    }
    REQUIRE(graph);
    QnnDevice_Infrastructure_t infra = nullptr;
    REQUIRE(api.deviceGetInfrastructure);
    OK(api.deviceGetInfrastructure(&infra));
    auto htp = static_cast<QnnHtpDevice_Infrastructure_t *>(infra);
    REQUIRE(htp && htp->infraType == QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF);
    perf = htp->perfInfra;
    REQUIRE(perf.createPowerConfigId && perf.setPowerConfig &&
            perf.destroyPowerConfigId);
  }
  // 只在一段音频解码期间申请运行档位，调用返回（含异常）立即撤销。
  void begin() {
    REQUIRE(!voted);
    OK(perf.createPowerConfigId(0, 0, &client));
    voted = true;
    QnnHtpPerfInfrastructure_PowerConfig_t cfg{};
    cfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
    auto &p = cfg.dcvsV3Config;
    p.contextId = client;
    p.setDcvsEnable = 1;
    p.dcvsEnable = 1;
    p.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_ADJUST_UP_DOWN;
    p.setSleepLatency = 1;
    p.sleepLatency = 500;
    p.setSleepDisable = 1;
    p.sleepDisable = 0;
    p.setBusParams = p.setCoreParams = 1;
    p.coreVoltageCornerMin = p.coreVoltageCornerTarget =
        p.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_TURBO;
    p.busVoltageCornerMin = p.busVoltageCornerTarget = p.busVoltageCornerMax =
        DCVS_VOLTAGE_VCORNER_TURBO;
    const QnnHtpPerfInfrastructure_PowerConfig_t *a[] = {&cfg, nullptr};
    auto rc = perf.setPowerConfig(client, a);
    if (rc != QNN_SUCCESS) {
      end();
      throw runtime_error("HTP profile unavailable");
    }
  }
  void end() noexcept {
    if (voted)
      perf.destroyPowerConfigId(client);
    voted = false;
  }
  void forward(const float *x, float *y) {
    REQUIRE(x && y && steps < 40);
    int k = steps & 1;
    buffers[0].bind(input[inPos[0]], const_cast<float *>(x));
    auto &o = output[outPos[0]].v1;
    o.memType = QNN_TENSORMEMTYPE_RAW;
    o.clientBuf.data = y;
    o.clientBuf.dataSize = 24 * 512 * 4;
    for (int i = 1; i < 74; i++) {
      auto &b = buffers[i];
      b.bind(input[inPos[i]], b.storage[k].data());
      b.bind(output[outPos[i]], b.storage[1 - k].data());
    }
    // 每次前进 48 帧，历史窗口为 192 帧。掩码长度按四级下采样计算。
    for (int i = 74; i < 78; i++) {
      auto &b = buffers[i];
      auto &v = b.storage[0];
      for (int j = 0; j < v.size(); ++j)
        v[j] = steps * 48 + j * (240 / v.size()) < 192;
      b.bind(input[inPos[i]], v.data());
    }
    OK(api.graphExecute(graph, input.data(), input.size(), output.data(),
                        output.size(), nullptr, nullptr));
    steps++;
    REQUIRE(all_of(y, y + 24 * 512, [](float f) { return isfinite(f); }));
  }
};
VoxHtp::VoxHtp(const char *file) : core(make_unique<Impl>()) {
  core->start();
  core->load(file);
}
VoxHtp::~VoxHtp() = default;
void VoxHtp::run(const float *x, float *y) { core->forward(x, y); }
VoxHtp::Scope::Scope(VoxHtp *htp) : ptr(htp) {
  REQUIRE(!voxEncoder);
  if (ptr) {
    ptr->reset();
    ptr->core->begin();
    voxEncoder = ptr;
  }
}
VoxHtp::Scope::~Scope() {
  if (ptr) {
    voxEncoder = nullptr;
    ptr->core->end();
  }
}
// 同一时刻只处理一个流，前后两组缓存交换使用。每个新块从全零历史开始。
void VoxHtp::reset() {
  for (int i = 1; i < 74; i++) {
    auto &s = core->buffers[i].storage[0];
    fill(s.begin(), s.end(), 0);
  }
  core->steps = 0;
}
int VoxHtp::steps() const { return core->steps; }
