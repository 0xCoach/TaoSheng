// 用模拟的设备接口验证请求与释放，硬件档位另在真机验证。
#include "nominal.h"
#include <cassert>
namespace {
QnnHtpDevice_Infrastructure_t infra{};
unsigned requests = 0, releases = 0;
bool reject = false;
Qnn_ErrorHandle_t getInfra(const QnnDevice_Infrastructure_t *out) {
  *const_cast<QnnDevice_Infrastructure_t *>(out) = &infra;
  return QNN_SUCCESS;
}
} // namespace
int main() {
  QNN_INTERFACE_VER_TYPE api{};
  sensevoice::NominalPower power;
  power.init(api);
  assert(!power.begin());
  api.deviceGetInfrastructure = getInfra;
  infra.infraType = QNN_HTP_DEVICE_INFRASTRUCTURE_TYPE_PERF;
  auto &perf = infra.perfInfra;
  perf.createPowerConfigId = [](uint32_t, uint32_t,
                                uint32_t *out) -> Qnn_ErrorHandle_t {
    *out = ++requests;
    return QNN_SUCCESS;
  };
  perf.setPowerConfig = [](uint32_t id,
                           const QnnHtpPerfInfrastructure_PowerConfig_t **a)
      -> Qnn_ErrorHandle_t {
    assert(a && a[0] && !a[1]);
    const auto &p = a[0]->dcvsV3Config;
    assert(p.contextId == id && p.dcvsEnable && !p.sleepDisable);
    assert(p.coreVoltageCornerTarget == DCVS_VOLTAGE_VCORNER_NOM);
    assert(p.busVoltageCornerTarget == DCVS_VOLTAGE_VCORNER_NOM);
    return reject ? 1 : QNN_SUCCESS;
  };
  perf.destroyPowerConfigId = [](uint32_t id) -> Qnn_ErrorHandle_t {
    assert(id == requests);
    ++releases;
    return QNN_SUCCESS;
  };
  power.init(api);
  {
    sensevoice::NominalPower::Scope scope(power);
    assert(scope.applied && power.end());
  }
  assert(releases == 1);
  try {
    sensevoice::NominalPower::Scope scope(power);
    assert(scope.applied);
    throw 1;
  } catch (int) {
  }
  assert(releases == 2);
  reject = true;
  assert(!power.begin() && !power.begin());
  assert(requests == 3 && releases == 3);
}
