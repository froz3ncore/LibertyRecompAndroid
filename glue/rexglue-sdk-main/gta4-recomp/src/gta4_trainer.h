#pragma once

#include <array>

namespace gta4::trainer {

enum Action : int {
  kRestoreHealth = 1,
  kRefillArmor = 2,
  kClearWanted = 3,
  kRepairVehicle = 4,
  kSetAutoHeal = 5,
  kSetGodMode = 6,
  kSetNeverWanted = 7,
  kSetTimeOfDay = 8,
  kShiftTimeHours = 9,
  kSetFreezeTime = 10,
  kSetWeather = 11,
  kAddMoney = 12,
  kSetVehicleGodMode = 13,
  kSpawnVehicle = 14,
  kTeleportWaypoint = 15,
  kNudgeForward = 16,
  kNudgeUp = 17,
  kSetFastReload = 18,
  kResetAll = 19,
};

enum Result : int {
  kResultIdle = 0,
  kResultWaiting = 1,
  kResultSuccess = 2,
  kResultUnavailable = 3,
  kResultNetwork = 4,
  kResultUnverified = 5,
  kResultNoVehicle = 6,
  kResultBusy = 7,
  kResultExpired = 8,
  kResultNoWaypoint = 9,
  kResultModelUnsupported = 10,
  kResultSpawnFailed = 11,
};

enum StateFlag : int {
  kFlagGodMode = 1 << 0,
  kFlagNeverWanted = 1 << 1,
  kFlagAutoHeal = 1 << 2,
  kFlagVehicleGodMode = 1 << 3,
  kFlagFreezeTime = 1 << 4,
  kFlagFastReload = 1 << 5,
  kFlagWeatherForced = 1 << 6,
  kFlagNetworkActive = 1 << 7,
  kFlagInVehicle = 1 << 8,
  kFlagWorldReady = 1 << 9,
};

inline constexpr int kStateFields = 13;

int Submit(int action, int arg0 = 0, int arg1 = 0);
int Status();
std::array<int, kStateFields> State();
void SetMenuOpen(bool open);

}  // namespace gta4::trainer
