#pragma once
#include <HTP/QnnHtpDevice.h>
#include <HTP/QnnHtpPerfInfrastructure.h>
#include <QnnInterface.h>

namespace sensevoice {
// 仅用于 SM8650 双图。设备接口与 Engine 同寿命，电源请求只覆盖一次推理。
class NominalPower {
  QnnHtpDevice_PerfInfrastructure_t perf{};
  uint32_t id = 0;
  bool live = false, enabled = false;

public:
  NominalPower() = default;
  NominalPower(const NominalPower &) = delete;
  NominalPower &operator=(const NominalPower &) = delete;

  void init(const QNN_INTERFACE_VER_TYPE &api) {
    QnnDevice_Infrastructure_t infra = nullptr;
    if (!api.deviceGetInfrastructure ||
        api.deviceGetInfrastructure(&infra) != QNN_SUCCESS || !infra)
      return;
    auto htp = static_cast<QnnHtpDevice_Infrastructure_t *>(infra);
    if (htp->infraType != QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF)
      return;
    perf = htp->perfInfra;
    enabled = perf.createPowerConfigId && perf.setPowerConfig &&
              perf.destroyPowerConfigId;
  }

  // 驱动不支持时继续原有的图执行，避免后续每块重复尝试。
  bool begin() {
    if (!enabled || live)
      return false;
    if (perf.createPowerConfigId(0, 0, &id) != QNN_SUCCESS)
      return enabled = false;
    live = true;
    QnnHtpPerfInfrastructure_PowerConfig_t cfg{};
    cfg.option = QNN_HTP_PERF_INFRASTRUCTURE_POWER_CONFIGOPTION_DCVS_V3;
    auto &p = cfg.dcvsV3Config;
    p.contextId = id;
    p.setDcvsEnable = p.dcvsEnable = 1;
    p.powerMode = QNN_HTP_PERF_INFRASTRUCTURE_POWERMODE_ADJUST_UP_DOWN;
    p.setSleepLatency = 1;
    p.sleepLatency = 500;
    p.setSleepDisable = 1;
    p.sleepDisable = 0;
    p.setBusParams = p.setCoreParams = 1;
    p.coreVoltageCornerMin = p.coreVoltageCornerTarget =
        p.coreVoltageCornerMax = DCVS_VOLTAGE_VCORNER_NOM;
    p.busVoltageCornerMin = p.busVoltageCornerTarget = p.busVoltageCornerMax =
        DCVS_VOLTAGE_VCORNER_NOM;
    const QnnHtpPerfInfrastructure_PowerConfig_t *configs[] = {&cfg, nullptr};
    enabled = perf.setPowerConfig(id, configs) == QNN_SUCCESS;
    if (!enabled)
      end();
    return enabled;
  }

  bool end() {
    if (!live)
      return true;
    if (perf.destroyPowerConfigId(id) != QNN_SUCCESS) {
      enabled = false;
      return false;
    }
    live = false;
    return true;
  }

  struct Scope {
    NominalPower &power;
    const bool applied;
    explicit Scope(NominalPower &p) : power(p), applied(p.begin()) {}
    ~Scope() { power.end(); }
    Scope(const Scope &) = delete;
  };
};
} // namespace sensevoice
