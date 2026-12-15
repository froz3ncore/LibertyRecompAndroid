// Included by gta4_quicksave_hooks.cpp, sharing its title-native dispatcher.
// Note: <bit>, <algorithm>, <array>, <atomic>, <cmath>, <cstring>, <mutex>,
// <optional>, <string_view> are provided by gta4_quicksave_hooks.cpp.

namespace {

constexpr uint64_t kTrainerQuickTimeoutMs = 1500;
constexpr uint64_t kTrainerSpawnTimeoutMs = 4500;
constexpr uint64_t kTrainerTeleportTimeoutMs = 2500;
constexpr uint64_t kTrainerPeriodicMs = 400;
constexpr uint64_t kTrainerTelemetryMs = 200;

constexpr uint32_t RageHashKey(std::string_view s) {
  uint32_t h = 0;
  for (unsigned char c : s) {
    if (c >= 'A' && c <= 'Z')
      c = static_cast<unsigned char>(c + 32);
    if (c == '\\')
      c = '/';
    h += c;
    h += (h << 10);
    h ^= (h >> 6);
  }
  h += (h << 3);
  h ^= (h >> 11);
  h += (h << 15);
  return h;
}

uint32_t FloatBits(float f) { return std::bit_cast<uint32_t>(f); }
float BitsFloat(uint32_t u) { return std::bit_cast<float>(u); }

struct SpawnVehicleDef {
  std::string_view model;
  float forward_distance;
};

constexpr std::array<SpawnVehicleDef, 16> kSpawnVehicles = {{
    {"infernus", 5.5f},
    {"comet", 5.5f},
    {"turismo", 5.5f},
    {"sultanrs", 5.5f},
    {"banshee", 5.5f},
    {"nrg900", 4.5f},
    {"sanchez", 4.5f},
    {"maverick", 8.5f},
    {"annihilator", 9.0f},
    {"fbi", 5.5f},
    {"police", 5.5f},
    {"ambulance", 6.0f},
    {"hexer", 4.5f},
    {"bullet", 5.5f},
    {"buzzard", 8.0f},
    {"apc", 7.0f},
}};

struct TrainerOwner {
  uint64_t epoch = 0;
  uint32_t episode = UINT32_MAX;
  uint32_t player = UINT32_MAX;
  uint32_t ped_address = 0;
  uint32_t ped_handle = 0;
  bool operator==(const TrainerOwner&) const = default;
};

struct TrainerRequest {
  int action = 0;
  int arg0 = 0;
  int arg1 = 0;
  uint64_t epoch = 0;
  uint64_t deadline = 0;
};

struct PendingSpawn {
  bool active = false;
  uint64_t epoch = 0;
  uint64_t deadline = 0;
  uint32_t hash = 0;
  float forward = 5.5f;
};

struct PendingTeleport {
  bool active = false;
  uint64_t epoch = 0;
  uint64_t started_ms = 0;
  uint64_t deadline = 0;
  float x = 0.0f;
  float y = 0.0f;
  float fallback_z = 30.0f;
};

struct TrainerToggles {
  bool god_mode = false;
  bool never_wanted = false;
  bool auto_heal = false;
  bool vehicle_god_mode = false;
  bool freeze_time = false;
  bool fast_reload = false;
  bool weather_forced = false;
  uint32_t frozen_hour = 12;
  uint32_t frozen_minute = 0;
  uint32_t protected_vehicle = 0;
  uint32_t god_ped = 0;

  void ClearFlags() {
    god_mode = false;
    never_wanted = false;
    auto_heal = false;
    vehicle_god_mode = false;
    freeze_time = false;
    fast_reload = false;
    weather_forced = false;
    protected_vehicle = 0;
    god_ped = 0;
  }

  int FlagBits() const {
    int bits = 0;
    if (god_mode) bits |= gta4::trainer::kFlagGodMode;
    if (never_wanted) bits |= gta4::trainer::kFlagNeverWanted;
    if (auto_heal) bits |= gta4::trainer::kFlagAutoHeal;
    if (vehicle_god_mode) bits |= gta4::trainer::kFlagVehicleGodMode;
    if (freeze_time) bits |= gta4::trainer::kFlagFreezeTime;
    if (fast_reload) bits |= gta4::trainer::kFlagFastReload;
    if (weather_forced) bits |= gta4::trainer::kFlagWeatherForced;
    return bits;
  }
};

struct TrainerTelemetry {
  bool network_active = false;
  bool world_ready = false;
  bool in_vehicle = false;
  int episode = -1;
  int health = -1;
  int max_health = -1;
  int armour = -1;
  int max_armour = -1;
  int wanted = -1;
  int money = -1;
  int hour = -1;
  int minute = -1;
  int weather = -1;
};

std::recursive_mutex trainer_mutex;
std::atomic<bool> trainer_pending{false};
std::atomic<bool> trainer_menu_open{false};
TrainerOwner trainer_owner{};
TrainerRequest trainer_request{};
PendingSpawn trainer_spawn{};
PendingTeleport trainer_teleport{};
TrainerToggles trainer_toggles{};
TrainerTelemetry trainer_telemetry{};
int trainer_result = gta4::trainer::kResultIdle;
uint64_t trainer_next_periodic = 0;
uint64_t trainer_next_telemetry = 0;
bool trainer_was_menu_open = false;

void FinishTrainer(int result) {
  trainer_result = result;
  trainer_pending.store(false, std::memory_order_release);
}

void CancelAsyncOps(PPCContext* parent = nullptr, uint8_t* base = nullptr) {
  if (trainer_spawn.active && parent && base && trainer_spawn.hash) {
    Invoke(*parent, base, "MARK_MODEL_AS_NO_LONGER_NEEDED", {trainer_spawn.hash});
  }
  trainer_spawn = {};
  trainer_teleport = {};
}

bool CheckNetworkActive(PPCContext& parent, uint8_t* base, bool& network_unknown) {
  network_unknown = false;
  for (auto name : {"IS_NETWORK_GAME_RUNNING", "NETWORK_IS_SESSION_STARTED",
                    "IS_NETWORK_GAME_PENDING", "IS_NETWORK_SESSION"}) {
    const auto active = Invoke(parent, base, name);
    if (active && *active)
      return true;
    network_unknown |= !active;
  }
  return false;
}

void RestoreVehicleProtection(PPCContext& parent, uint8_t* base, uint32_t veh) {
  if (!veh)
    return;
  const auto exists = Invoke(parent, base, "DOES_VEHICLE_EXIST", {veh});
  if (exists && *exists) {
    Invoke(parent, base, "SET_CAR_CAN_BE_DAMAGED", {veh, 1});
    Invoke(parent, base, "SET_CAR_PROOFS", {veh, 0, 0, 0, 0, 0});
    Invoke(parent, base, "SET_CAR_STRONG", {veh, 0});
  }
}

void ApplyVehicleProtection(PPCContext& parent, uint8_t* base, uint32_t veh) {
  if (!veh)
    return;
  Invoke(parent, base, "SET_CAR_CAN_BE_DAMAGED", {veh, 0});
  Invoke(parent, base, "SET_CAR_PROOFS", {veh, 1, 1, 1, 1, 1});
  Invoke(parent, base, "SET_CAR_STRONG", {veh, 1});
}

void ApplyPedGodMode(PPCContext& parent, uint8_t* base, uint32_t player, uint32_t ped, bool on) {
  const uint32_t v = on ? 1u : 0u;
  Invoke(parent, base, "SET_PLAYER_INVINCIBLE", {player, v});
  if (ped) {
    Invoke(parent, base, "SET_CHAR_INVINCIBLE", {ped, v});
    Invoke(parent, base, "SET_CHAR_PROOFS", {ped, v, v, v, v, v});
  }
}

void ClearAllTogglesInWorld(PPCContext* parent, uint8_t* base, const Session* session,
                            uint32_t ped_handle) {
  if (parent && base && session && session->player < 4) {
    if (trainer_toggles.god_mode)
      ApplyPedGodMode(*parent, base, session->player, ped_handle, false);
    if (trainer_toggles.never_wanted) {
      Invoke(*parent, base, "SET_MAX_WANTED_LEVEL", {6});
      Invoke(*parent, base, "SET_POLICE_IGNORE_PLAYER", {session->player, 0});
    }
    if (trainer_toggles.fast_reload)
      Invoke(*parent, base, "SET_PLAYER_FAST_RELOAD", {session->player, 0});
    if (trainer_toggles.vehicle_god_mode && trainer_toggles.protected_vehicle)
      RestoreVehicleProtection(*parent, base, trainer_toggles.protected_vehicle);
    if (trainer_toggles.freeze_time)
      Invoke(*parent, base, "RELEASE_TIME_OF_DAY");
    if (trainer_toggles.weather_forced)
      Invoke(*parent, base, "RELEASE_WEATHER");
  }
  trainer_toggles.ClearFlags();
  trainer_owner = {};
}

uint32_t CurrentPlayerVehicle(PPCContext& parent, uint8_t* base, uint32_t ped, int* status_out = nullptr) {
  const auto in_car = Invoke(parent, base, "IS_CHAR_IN_ANY_CAR", {ped});
  if (!in_car) {
    if (status_out) *status_out = gta4::trainer::kResultUnverified;
    return 0;
  }
  if (!*in_car) {
    if (status_out) *status_out = gta4::trainer::kResultNoVehicle;
    return 0;
  }
  const auto vehicle = Invoke(parent, base, "STORE_CAR_CHAR_IS_IN_NO_SAVE", {ped, 0}, 1);
  if (!vehicle) {
    if (status_out) *status_out = gta4::trainer::kResultUnverified;
    return 0;
  }
  if (!*vehicle) {
    if (status_out) *status_out = gta4::trainer::kResultNoVehicle;
    return 0;
  }
  const auto valid = Invoke(parent, base, "DOES_VEHICLE_EXIST", {*vehicle});
  if (!valid) {
    if (status_out) *status_out = gta4::trainer::kResultUnverified;
    return 0;
  }
  if (!*valid) {
    if (status_out) *status_out = gta4::trainer::kResultNoVehicle;
    return 0;
  }
  if (status_out) *status_out = gta4::trainer::kResultSuccess;
  return *vehicle;
}

bool WarpTargetTo(PPCContext& parent, uint8_t* base, uint32_t ped, float x, float y, float z) {
  int veh_status = 0;
  const uint32_t veh = CurrentPlayerVehicle(parent, base, ped, &veh_status);
  if (veh) {
    const auto moved = Invoke(parent, base, "SET_CAR_COORDINATES",
                              {veh, FloatBits(x), FloatBits(y), FloatBits(z + 0.8f)});
    if (!moved)
      return false;
    Invoke(parent, base, "SET_CAR_ON_GROUND_PROPERLY", {veh});
    return true;
  }
  return Invoke(parent, base, "SET_CHAR_COORDINATES",
                {ped, FloatBits(x), FloatBits(y), FloatBits(z)})
      .has_value();
}

int CheckGameplayReady(PPCContext& parent, uint8_t* base, uint64_t expected_epoch,
                       Session& session, uint32_t& ped_handle, bool allow_paused = false) {
  bool network_unknown = false;
  if (CheckNetworkActive(parent, base, network_unknown))
    return gta4::trainer::kResultNetwork;
  if (network_unknown)
    return gta4::trainer::kResultUnverified;

  session = CurrentSession(base);
  if (session.epoch != expected_epoch || session.episode >= 3 || session.player >= 4 ||
      !session.ped || !Span(base, kFrontendRequest, 4) || !Span(base, kFrontendVisible, 1))
    return gta4::trainer::kResultUnavailable;
  if (!allow_paused && (Read(base, kFrontendRequest) || Byte(base, kFrontendVisible)))
    return gta4::trainer::kResultUnavailable;

  const auto faded = Invoke(parent, base, "IS_SCREEN_FADED_IN");
  const auto playing = Invoke(parent, base, "IS_PLAYER_PLAYING", {session.player});
  const auto system_ui = Invoke(parent, base, "IS_SYSTEM_UI_SHOWING");
  const auto ped = Invoke(parent, base, "GET_PLAYER_CHAR", {session.player, 0}, 1);
  if (!faded || !playing || !system_ui || !ped)
    return gta4::trainer::kResultUnverified;
  if (!*faded || !*playing || *system_ui || !*ped)
    return gta4::trainer::kResultUnavailable;

  const auto exists = Invoke(parent, base, "DOES_CHAR_EXIST", {*ped});
  const auto dead = Invoke(parent, base, "IS_CHAR_DEAD", {*ped});
  if (!exists || !dead)
    return gta4::trainer::kResultUnverified;
  if (!*exists || *dead)
    return gta4::trainer::kResultUnavailable;

  ped_handle = *ped;
  return gta4::trainer::kResultSuccess;
}

void UpdateTelemetry(PPCContext& parent, uint8_t* base) {
  TrainerTelemetry t{};
  bool network_unknown = false;
  t.network_active = CheckNetworkActive(parent, base, network_unknown);
  const auto session = CurrentSession(base);
  if (session.episode < 3)
    t.episode = int(session.episode);
  if (t.network_active || network_unknown || session.episode >= 3 || session.player >= 4 ||
      !session.ped) {
    trainer_telemetry = t;
    return;
  }

  const auto playing = Invoke(parent, base, "IS_PLAYER_PLAYING", {session.player});
  const auto ped = Invoke(parent, base, "GET_PLAYER_CHAR", {session.player, 0}, 1);
  if (!playing || !*playing || !ped || !*ped) {
    trainer_telemetry = t;
    return;
  }
  const auto exists = Invoke(parent, base, "DOES_CHAR_EXIST", {*ped});
  const auto dead = Invoke(parent, base, "IS_CHAR_DEAD", {*ped});
  if (!exists || !*exists || !dead || *dead) {
    trainer_telemetry = t;
    return;
  }

  const bool frontend_busy = Span(base, kFrontendRequest, 4) && Span(base, kFrontendVisible, 1) &&
                             (Read(base, kFrontendRequest) || Byte(base, kFrontendVisible));
  const auto faded = Invoke(parent, base, "IS_SCREEN_FADED_IN");
  t.world_ready = !frontend_busy && faded && *faded;

  if (const auto hp = Invoke(parent, base, "GET_CHAR_HEALTH", {*ped, 0}, 1))
    t.health = *hp > 100 ? int(*hp - 100) : 0;
  if (const auto mhp = Invoke(parent, base, "GET_PLAYER_MAX_HEALTH", {session.player, 0}, 1))
    t.max_health = *mhp > 100 ? int(*mhp - 100) : 0;
  if (const auto ar = Invoke(parent, base, "GET_CHAR_ARMOUR", {*ped, 0}, 1))
    t.armour = int(std::min<uint32_t>(*ar, INT32_MAX));
  if (const auto mar = Invoke(parent, base, "GET_PLAYER_MAX_ARMOUR", {session.player, 0}, 1))
    t.max_armour = int(std::min<uint32_t>(*mar, INT32_MAX));
  if (const auto w = Invoke(parent, base, "STORE_WANTED_LEVEL", {session.player, 0}, 1))
    t.wanted = int(std::min<uint32_t>(*w, 6u));
  if (const auto sc = Invoke(parent, base, "STORE_SCORE", {session.player, 0}, 1))
    t.money = int(std::min<uint32_t>(*sc, INT32_MAX));
  if (const auto tod = InvokeEx(parent, base, "GET_TIME_OF_DAY", {0, 0}, 0b11)) {
    t.hour = int(tod->outs[0] % 24);
    t.minute = int(tod->outs[1] % 60);
  }
  if (const auto wth = Invoke(parent, base, "GET_CURRENT_WEATHER", {0}, 0))
    t.weather = int(std::min<uint32_t>(*wth, 15u));
  if (const auto in_car = Invoke(parent, base, "IS_CHAR_IN_ANY_CAR", {*ped}))
    t.in_vehicle = (*in_car != 0);

  trainer_telemetry = t;
}

int ExecuteTrainerAction(PPCContext& parent, uint8_t* base, const TrainerRequest& req) {
  Session session{};
  uint32_t ped = 0;
  const int ready = CheckGameplayReady(parent, base, req.epoch, session, ped);
  if (ready == gta4::trainer::kResultNetwork) {
    ClearAllTogglesInWorld(&parent, base, nullptr, 0);
    return ready;
  }
  if (ready != gta4::trainer::kResultSuccess)
    return ready;

  if (Now() >= req.deadline)
    return gta4::trainer::kResultExpired;
  if (world_epoch.load(std::memory_order_relaxed) != req.epoch)
    return gta4::trainer::kResultUnavailable;

  const TrainerOwner owner{session.epoch, session.episode, session.player, session.ped, ped};
  trainer_owner = owner;

  switch (req.action) {
    case gta4::trainer::kRestoreHealth: {
      const auto max_hp = Invoke(parent, base, "GET_PLAYER_MAX_HEALTH", {session.player, 0}, 1);
      const auto cur_hp = Invoke(parent, base, "GET_CHAR_HEALTH", {ped, 0}, 1);
      if (!max_hp || !cur_hp || *max_hp <= 100 || *max_hp > INT32_MAX)
        return gta4::trainer::kResultUnverified;
      if (*cur_hp < *max_hp && !Invoke(parent, base, "SET_CHAR_HEALTH", {ped, *max_hp}))
        return gta4::trainer::kResultUnverified;
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kRefillArmor: {
      const auto max_ar = Invoke(parent, base, "GET_PLAYER_MAX_ARMOUR", {session.player, 0}, 1);
      const auto cur_ar = Invoke(parent, base, "GET_CHAR_ARMOUR", {ped, 0}, 1);
      if (!max_ar || !cur_ar || !*max_ar || *max_ar > INT32_MAX)
        return gta4::trainer::kResultUnverified;
      if (*cur_ar < *max_ar &&
          !Invoke(parent, base, "ADD_ARMOUR_TO_CHAR", {ped, *max_ar - *cur_ar}))
        return gta4::trainer::kResultUnverified;
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kClearWanted: {
      if (!Invoke(parent, base, "CLEAR_WANTED_LEVEL", {session.player}))
        return gta4::trainer::kResultUnverified;
      Invoke(parent, base, "APPLY_WANTED_LEVEL_CHANGE_NOW", {session.player});
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kRepairVehicle: {
      int veh_status = gta4::trainer::kResultSuccess;
      const uint32_t veh = CurrentPlayerVehicle(parent, base, ped, &veh_status);
      if (!veh)
        return veh_status;
      if (!Invoke(parent, base, "FIX_CAR", {veh}))
        return gta4::trainer::kResultUnverified;
      Invoke(parent, base, "SET_VEHICLE_DIRT_LEVEL", {veh, FloatBits(0.0f)});
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetAutoHeal: {
      trainer_toggles.auto_heal = (req.arg0 != 0);
      if (trainer_toggles.auto_heal) {
        const auto max_hp = Invoke(parent, base, "GET_PLAYER_MAX_HEALTH", {session.player, 0}, 1);
        const auto cur_hp = Invoke(parent, base, "GET_CHAR_HEALTH", {ped, 0}, 1);
        if (max_hp && cur_hp && *max_hp > 100 && *cur_hp < *max_hp)
          Invoke(parent, base, "SET_CHAR_HEALTH", {ped, *max_hp});
      }
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetGodMode: {
      const bool on = (req.arg0 != 0);
      trainer_toggles.god_mode = on;
      trainer_toggles.god_ped = on ? ped : 0;
      ApplyPedGodMode(parent, base, session.player, ped, on);
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetNeverWanted: {
      const bool on = (req.arg0 != 0);
      trainer_toggles.never_wanted = on;
      if (on) {
        Invoke(parent, base, "CLEAR_WANTED_LEVEL", {session.player});
        Invoke(parent, base, "APPLY_WANTED_LEVEL_CHANGE_NOW", {session.player});
        Invoke(parent, base, "SET_MAX_WANTED_LEVEL", {0});
        Invoke(parent, base, "SET_POLICE_IGNORE_PLAYER", {session.player, 1});
      } else {
        Invoke(parent, base, "SET_MAX_WANTED_LEVEL", {6});
        Invoke(parent, base, "SET_POLICE_IGNORE_PLAYER", {session.player, 0});
      }
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetTimeOfDay: {
      const uint32_t hour = uint32_t(std::clamp(req.arg0, 0, 23));
      const uint32_t minute = uint32_t(std::clamp(req.arg1, 0, 59));
      trainer_toggles.frozen_hour = hour;
      trainer_toggles.frozen_minute = minute;
      if (!Invoke(parent, base, "SET_TIME_OF_DAY", {hour, minute}))
        return gta4::trainer::kResultUnverified;
      if (trainer_toggles.freeze_time)
        Invoke(parent, base, "FORCE_TIME_OF_DAY", {hour, minute});
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kShiftTimeHours: {
      const auto tod = InvokeEx(parent, base, "GET_TIME_OF_DAY", {0, 0}, 0b11);
      if (!tod)
        return gta4::trainer::kResultUnverified;
      const int cur_h = int(tod->outs[0] % 24);
      const int cur_m = int(tod->outs[1] % 60);
      const uint32_t new_h = uint32_t(((cur_h + req.arg0) % 24 + 24) % 24);
      trainer_toggles.frozen_hour = new_h;
      trainer_toggles.frozen_minute = uint32_t(cur_m);
      if (!Invoke(parent, base, "SET_TIME_OF_DAY", {new_h, uint32_t(cur_m)}))
        return gta4::trainer::kResultUnverified;
      if (trainer_toggles.freeze_time)
        Invoke(parent, base, "FORCE_TIME_OF_DAY", {new_h, uint32_t(cur_m)});
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetFreezeTime: {
      const bool on = (req.arg0 != 0);
      trainer_toggles.freeze_time = on;
      if (on) {
        if (const auto tod = InvokeEx(parent, base, "GET_TIME_OF_DAY", {0, 0}, 0b11)) {
          trainer_toggles.frozen_hour = tod->outs[0] % 24;
          trainer_toggles.frozen_minute = tod->outs[1] % 60;
        }
        Invoke(parent, base, "FORCE_TIME_OF_DAY",
               {trainer_toggles.frozen_hour, trainer_toggles.frozen_minute});
      } else {
        Invoke(parent, base, "RELEASE_TIME_OF_DAY");
      }
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSetWeather: {
      if (req.arg0 < 0) {
        trainer_toggles.weather_forced = false;
        return Invoke(parent, base, "RELEASE_WEATHER")
                   ? gta4::trainer::kResultSuccess
                   : gta4::trainer::kResultUnverified;
      }
      const uint32_t weather = uint32_t(std::clamp(req.arg0, 0, 9));
      trainer_toggles.weather_forced = true;
      return Invoke(parent, base, "FORCE_WEATHER_NOW", {weather})
                 ? gta4::trainer::kResultSuccess
                 : gta4::trainer::kResultUnverified;
    }
    case gta4::trainer::kAddMoney: {
      const int32_t amount = std::clamp(req.arg0, -10000000, 10000000);
      return Invoke(parent, base, "ADD_SCORE", {session.player, uint32_t(amount)})
                 ? gta4::trainer::kResultSuccess
                 : gta4::trainer::kResultUnverified;
    }
    case gta4::trainer::kSetVehicleGodMode: {
      const bool on = (req.arg0 != 0);
      trainer_toggles.vehicle_god_mode = on;
      const uint32_t veh = CurrentPlayerVehicle(parent, base, ped);
      if (on) {
        if (trainer_toggles.protected_vehicle && trainer_toggles.protected_vehicle != veh)
          RestoreVehicleProtection(parent, base, trainer_toggles.protected_vehicle);
        trainer_toggles.protected_vehicle = veh;
        if (veh)
          ApplyVehicleProtection(parent, base, veh);
      } else {
        if (trainer_toggles.protected_vehicle)
          RestoreVehicleProtection(parent, base, trainer_toggles.protected_vehicle);
        if (veh && veh != trainer_toggles.protected_vehicle)
          RestoreVehicleProtection(parent, base, veh);
        trainer_toggles.protected_vehicle = 0;
      }
      return gta4::trainer::kResultSuccess;
    }
    case gta4::trainer::kSpawnVehicle: {
      if (req.arg0 < 0 || size_t(req.arg0) >= kSpawnVehicles.size())
        return gta4::trainer::kResultModelUnsupported;
      const auto& def = kSpawnVehicles[size_t(req.arg0)];
      const uint32_t hash = RageHashKey(def.model);
      const auto in_cd = Invoke(parent, base, "IS_MODEL_IN_CDIMAGE", {hash});
      const auto is_veh = Invoke(parent, base, "IS_THIS_MODEL_A_VEHICLE", {hash});
      if (!in_cd || !is_veh)
        return gta4::trainer::kResultUnverified;
      if (!*in_cd || !*is_veh)
        return gta4::trainer::kResultModelUnsupported;
      CancelAsyncOps(&parent, base);
      if (!Invoke(parent, base, "REQUEST_MODEL", {hash}))
        return gta4::trainer::kResultUnverified;
      trainer_spawn = {true, req.epoch, Now() + kTrainerSpawnTimeoutMs, hash, def.forward_distance};
      return gta4::trainer::kResultWaiting;
    }
    case gta4::trainer::kTeleportWaypoint: {
      // Sprite 8 is the player's GPS waypoint blip in GTA IV.
      const auto blip = Invoke(parent, base, "GET_FIRST_BLIP_INFO_ID", {8});
      if (!blip)
        return gta4::trainer::kResultUnverified;
      if (!*blip)
        return gta4::trainer::kResultNoWaypoint;
      const auto exists = Invoke(parent, base, "DOES_BLIP_EXIST", {*blip});
      if (!exists)
        return gta4::trainer::kResultUnverified;
      if (!*exists)
        return gta4::trainer::kResultNoWaypoint;
      const auto coords = InvokeEx(parent, base, "GET_BLIP_COORDS", {*blip, 0}, 0, 1);
      if (!coords)
        return gta4::trainer::kResultUnverified;
      const float wx = coords->vec[0];
      const float wy = coords->vec[1];
      const float wz = coords->vec[2];
      CancelAsyncOps(&parent, base);
      Invoke(parent, base, "LOAD_SCENE", {FloatBits(wx), FloatBits(wy), FloatBits(50.0f)});
      Invoke(parent, base, "REQUEST_COLLISION_AT_POSN",
             {FloatBits(wx), FloatBits(wy), FloatBits(50.0f)});
      const uint64_t now = Now();
      trainer_teleport = {true, req.epoch, now, now + kTrainerTeleportTimeoutMs,
                          wx,   wy,        wz > 1.0f ? wz + 2.0f : 35.0f};
      return gta4::trainer::kResultWaiting;
    }
    case gta4::trainer::kNudgeForward:
    case gta4::trainer::kNudgeUp: {
      if (req.action == gta4::trainer::kNudgeForward) {
        const auto pos = InvokeEx(parent, base, "GET_OFFSET_FROM_CHAR_IN_WORLD_COORDS",
                                  {ped, FloatBits(0.0f), FloatBits(5.0f), FloatBits(0.0f), 0, 0, 0},
                                  (1u << 4) | (1u << 5) | (1u << 6));
        if (!pos)
          return gta4::trainer::kResultUnverified;
        return WarpTargetTo(parent, base, ped, BitsFloat(pos->outs[0]), BitsFloat(pos->outs[1]),
                            BitsFloat(pos->outs[2]))
                   ? gta4::trainer::kResultSuccess
                   : gta4::trainer::kResultUnverified;
      }
      const auto pos = InvokeEx(parent, base, "GET_CHAR_COORDINATES", {ped, 0, 0, 0},
                                (1u << 1) | (1u << 2) | (1u << 3));
      if (!pos)
        return gta4::trainer::kResultUnverified;
      return WarpTargetTo(parent, base, ped, BitsFloat(pos->outs[0]), BitsFloat(pos->outs[1]),
                          BitsFloat(pos->outs[2]) + 5.0f)
                 ? gta4::trainer::kResultSuccess
                 : gta4::trainer::kResultUnverified;
    }
    case gta4::trainer::kSetFastReload: {
      const bool on = (req.arg0 != 0);
      trainer_toggles.fast_reload = on;
      return Invoke(parent, base, "SET_PLAYER_FAST_RELOAD", {session.player, on ? 1u : 0u})
                 ? gta4::trainer::kResultSuccess
                 : gta4::trainer::kResultUnverified;
    }
    case gta4::trainer::kResetAll: {
      CancelAsyncOps(&parent, base);
      ClearAllTogglesInWorld(&parent, base, &session, ped);
      return gta4::trainer::kResultSuccess;
    }
    default:
      return gta4::trainer::kResultUnverified;
  }
}

void StepAsyncSpawn(PPCContext& parent, uint8_t* base, uint64_t now) {
  if (!trainer_spawn.active)
    return;
  if (world_epoch.load(std::memory_order_relaxed) != trainer_spawn.epoch) {
    CancelAsyncOps();
    FinishTrainer(gta4::trainer::kResultUnavailable);
    return;
  }
  if (now >= trainer_spawn.deadline) {
    CancelAsyncOps(&parent, base);
    FinishTrainer(gta4::trainer::kResultExpired);
    return;
  }
  Session session{};
  uint32_t ped = 0;
  const int ready = CheckGameplayReady(parent, base, trainer_spawn.epoch, session, ped);
  if (ready == gta4::trainer::kResultNetwork) {
    CancelAsyncOps(&parent, base);
    ClearAllTogglesInWorld(&parent, base, nullptr, 0);
    FinishTrainer(gta4::trainer::kResultNetwork);
    return;
  }
  if (ready != gta4::trainer::kResultSuccess)
    return;

  const auto loaded = Invoke(parent, base, "HAS_MODEL_LOADED", {trainer_spawn.hash});
  if (!loaded) {
    CancelAsyncOps(&parent, base);
    FinishTrainer(gta4::trainer::kResultUnverified);
    return;
  }
  if (!*loaded)
    return;

  const auto pos = InvokeEx(parent, base, "GET_OFFSET_FROM_CHAR_IN_WORLD_COORDS",
                            {ped, FloatBits(0.0f), FloatBits(trainer_spawn.forward),
                             FloatBits(0.5f), 0, 0, 0},
                            (1u << 4) | (1u << 5) | (1u << 6));
  const auto heading = Invoke(parent, base, "GET_CHAR_HEADING", {ped, 0}, 1);
  if (!pos || !heading) {
    CancelAsyncOps(&parent, base);
    FinishTrainer(gta4::trainer::kResultUnverified);
    return;
  }
  const auto created = InvokeEx(parent, base, "CREATE_CAR",
                                {trainer_spawn.hash, pos->outs[0], pos->outs[1], pos->outs[2], 0, 1},
                                (1u << 4));
  Invoke(parent, base, "MARK_MODEL_AS_NO_LONGER_NEEDED", {trainer_spawn.hash});
  trainer_spawn = {};
  if (!created) {
    FinishTrainer(gta4::trainer::kResultUnverified);
    return;
  }
  const uint32_t veh = created->outs[0];
  if (!veh) {
    FinishTrainer(gta4::trainer::kResultSpawnFailed);
    return;
  }
  Invoke(parent, base, "SET_CAR_HEADING", {veh, *heading});
  Invoke(parent, base, "SET_CAR_ON_GROUND_PROPERLY", {veh});
  FinishTrainer(gta4::trainer::kResultSuccess);
}

void StepAsyncTeleport(PPCContext& parent, uint8_t* base, uint64_t now) {
  if (!trainer_teleport.active)
    return;
  if (world_epoch.load(std::memory_order_relaxed) != trainer_teleport.epoch) {
    trainer_teleport = {};
    FinishTrainer(gta4::trainer::kResultUnavailable);
    return;
  }
  Session session{};
  uint32_t ped = 0;
  const int ready = CheckGameplayReady(parent, base, trainer_teleport.epoch, session, ped);
  if (ready == gta4::trainer::kResultNetwork) {
    trainer_teleport = {};
    ClearAllTogglesInWorld(&parent, base, nullptr, 0);
    FinishTrainer(gta4::trainer::kResultNetwork);
    return;
  }
  if (ready != gta4::trainer::kResultSuccess) {
    if (now >= trainer_teleport.deadline) {
      trainer_teleport = {};
      FinishTrainer(gta4::trainer::kResultExpired);
    }
    return;
  }

  float target_z = 0.0f;
  bool found = false;
  for (float probe_z : {900.0f, 450.0f, 180.0f, 70.0f}) {
    const auto gz = InvokeEx(parent, base, "GET_GROUND_Z_FOR_3D_COORD",
                             {FloatBits(trainer_teleport.x), FloatBits(trainer_teleport.y),
                              FloatBits(probe_z), 0},
                             (1u << 3));
    if (gz && gz->ret != 0) {
      target_z = BitsFloat(gz->outs[0]) + 1.0f;
      found = true;
      break;
    }
  }
  if (!found) {
    const uint64_t elapsed = now >= trainer_teleport.started_ms ? now - trainer_teleport.started_ms : 0;
    if (elapsed < 1200 && now < trainer_teleport.deadline) {
      Invoke(parent, base, "REQUEST_COLLISION_AT_POSN",
             {FloatBits(trainer_teleport.x), FloatBits(trainer_teleport.y),
              FloatBits(trainer_teleport.fallback_z)});
      return;
    }
    target_z = trainer_teleport.fallback_z;
  }

  const float wx = trainer_teleport.x;
  const float wy = trainer_teleport.y;
  trainer_teleport = {};
  FinishTrainer(WarpTargetTo(parent, base, ped, wx, wy, target_z)
                    ? gta4::trainer::kResultSuccess
                    : gta4::trainer::kResultUnverified);
}

void StepPeriodicToggles(PPCContext& parent, uint8_t* base, uint64_t now) {
  const bool any_periodic = trainer_toggles.god_mode || trainer_toggles.never_wanted ||
                            trainer_toggles.auto_heal || trainer_toggles.vehicle_god_mode ||
                            trainer_toggles.fast_reload;
  if (!any_periodic || now < trainer_next_periodic)
    return;
  trainer_next_periodic = now + kTrainerPeriodicMs;

  bool network_unknown = false;
  if (CheckNetworkActive(parent, base, network_unknown)) {
    ClearAllTogglesInWorld(&parent, base, nullptr, 0);
    trainer_result = gta4::trainer::kResultNetwork;
    return;
  }
  if (network_unknown)
    return;

  Session session = CurrentSession(base);
  if (session.episode >= 3 || session.player >= 4 || !session.ped)
    return;

  if (trainer_owner.epoch != 0 &&
      (session.epoch != trainer_owner.epoch || session.episode != trainer_owner.episode ||
       session.player != trainer_owner.player)) {
    ClearAllTogglesInWorld(&parent, base, nullptr, 0);
    return;
  }

  // Keep toggles active across transient pause/fade; only skip applying while
  // the world is not actively playing.
  uint32_t ped = 0;
  if (CheckGameplayReady(parent, base, session.epoch, session, ped) !=
      gta4::trainer::kResultSuccess) {
    return;
  }

  if (trainer_toggles.god_mode)
    ApplyPedGodMode(parent, base, session.player, ped, true);

  if (trainer_toggles.auto_heal) {
    const auto max_hp = Invoke(parent, base, "GET_PLAYER_MAX_HEALTH", {session.player, 0}, 1);
    const auto cur_hp = Invoke(parent, base, "GET_CHAR_HEALTH", {ped, 0}, 1);
    if (max_hp && cur_hp && *max_hp > 100 && *cur_hp > 100 && *cur_hp < *max_hp)
      Invoke(parent, base, "SET_CHAR_HEALTH", {ped, *max_hp});
  }

  if (trainer_toggles.never_wanted) {
    Invoke(parent, base, "SET_MAX_WANTED_LEVEL", {0});
    Invoke(parent, base, "SET_POLICE_IGNORE_PLAYER", {session.player, 1});
    const auto w = Invoke(parent, base, "STORE_WANTED_LEVEL", {session.player, 0}, 1);
    if (w && *w > 0) {
      Invoke(parent, base, "CLEAR_WANTED_LEVEL", {session.player});
      Invoke(parent, base, "APPLY_WANTED_LEVEL_CHANGE_NOW", {session.player});
    }
  }

  if (trainer_toggles.fast_reload)
    Invoke(parent, base, "SET_PLAYER_FAST_RELOAD", {session.player, 1});

  if (trainer_toggles.vehicle_god_mode) {
    const uint32_t veh = CurrentPlayerVehicle(parent, base, ped);
    if (veh != trainer_toggles.protected_vehicle) {
      if (trainer_toggles.protected_vehicle)
        RestoreVehicleProtection(parent, base, trainer_toggles.protected_vehicle);
      trainer_toggles.protected_vehicle = veh;
    }
    if (veh)
      ApplyVehicleProtection(parent, base, veh);
  }
}

int SubmitTrainer(int action, int arg0, int arg1) {
  std::lock_guard lock(trainer_mutex);
  const uint64_t now = Now();
  if (trainer_pending.load(std::memory_order_relaxed) && now < trainer_request.deadline)
    return gta4::trainer::kResultBusy;
  if (action < gta4::trainer::kRestoreHealth || action > gta4::trainer::kResetAll) {
    FinishTrainer(gta4::trainer::kResultUnverified);
    return gta4::trainer::kResultUnverified;
  }
  trainer_request = {action, arg0, arg1, world_epoch.load(std::memory_order_relaxed),
                     now + kTrainerQuickTimeoutMs};
  trainer_result = gta4::trainer::kResultWaiting;
  trainer_pending.store(true, std::memory_order_release);
  return gta4::trainer::kResultWaiting;
}

int TrainerStatus() {
  std::lock_guard lock(trainer_mutex);
  const uint64_t now = Now();
  if (trainer_pending.load(std::memory_order_relaxed)) {
    const uint64_t deadline = trainer_spawn.active      ? trainer_spawn.deadline
                              : trainer_teleport.active ? trainer_teleport.deadline
                                                        : trainer_request.deadline;
    if (now >= deadline) {
      CancelAsyncOps();
      FinishTrainer(gta4::trainer::kResultExpired);
    }
  }
  return trainer_result | (trainer_toggles.auto_heal ? 0x100 : 0);
}

std::array<int, gta4::trainer::kStateFields> TrainerState() {
  std::lock_guard lock(trainer_mutex);
  const int code = TrainerStatus() & 0xff;
  int flags = trainer_toggles.FlagBits();
  if (trainer_telemetry.network_active) flags |= gta4::trainer::kFlagNetworkActive;
  if (trainer_telemetry.in_vehicle) flags |= gta4::trainer::kFlagInVehicle;
  if (trainer_telemetry.world_ready) flags |= gta4::trainer::kFlagWorldReady;
  return {
      code,
      flags,
      trainer_telemetry.episode,
      trainer_telemetry.health,
      trainer_telemetry.max_health,
      trainer_telemetry.armour,
      trainer_telemetry.max_armour,
      trainer_telemetry.wanted,
      trainer_telemetry.money,
      trainer_telemetry.hour,
      trainer_telemetry.minute,
      trainer_telemetry.weather,
      trainer_pending.load(std::memory_order_relaxed) ? trainer_request.action : 0,
  };
}

void TrainerSetMenuOpen(bool open) {
  trainer_menu_open.store(open, std::memory_order_release);
}

void ResetTrainer() {
  std::lock_guard lock(trainer_mutex);
  const bool was_pending = trainer_pending.load(std::memory_order_relaxed);
  CancelAsyncOps();
  trainer_toggles.ClearFlags();
  trainer_owner = {};
  trainer_telemetry = {};
  trainer_next_periodic = 0;
  trainer_next_telemetry = 0;
  trainer_was_menu_open = false;
  FinishTrainer(was_pending ? gta4::trainer::kResultUnavailable : gta4::trainer::kResultIdle);
}

void PollTrainer(PPCContext& parent, uint8_t* base) {
  const bool pending = trainer_pending.load(std::memory_order_acquire);
  const bool menu = trainer_menu_open.load(std::memory_order_acquire);
  const bool periodic = trainer_toggles.god_mode || trainer_toggles.never_wanted ||
                        trainer_toggles.auto_heal || trainer_toggles.vehicle_god_mode ||
                        trainer_toggles.fast_reload;
  if (!pending && !menu && !periodic)
    return;

  static thread_local bool polling = false;
  if (polling)
    return;
  std::unique_lock lock(trainer_mutex, std::try_to_lock);
  if (!lock)
    return;
  struct PollScope {
    explicit PollScope(bool& flag) : flag(flag) { flag = true; }
    ~PollScope() { flag = false; }
    bool& flag;
  } scope(polling);

  const uint64_t now = Now();
  bool refresh_telemetry = (menu && !trainer_was_menu_open);
  trainer_was_menu_open = menu;

  if (trainer_pending.load(std::memory_order_relaxed)) {
    if (trainer_spawn.active) {
      StepAsyncSpawn(parent, base, now);
      if (!trainer_spawn.active)
        refresh_telemetry = true;
    } else if (trainer_teleport.active) {
      StepAsyncTeleport(parent, base, now);
      if (!trainer_teleport.active)
        refresh_telemetry = true;
    } else {
      const auto req = trainer_request;
      int result = now >= req.deadline ? gta4::trainer::kResultExpired
                                       : ExecuteTrainerAction(parent, base, req);
      if (world_epoch.load(std::memory_order_relaxed) != req.epoch)
        result = gta4::trainer::kResultUnavailable;
      if (result != gta4::trainer::kResultWaiting) {
        FinishTrainer(result);
        refresh_telemetry = true;
      }
    }
  }

  StepPeriodicToggles(parent, base, now);

  if (menu && (refresh_telemetry || now >= trainer_next_telemetry)) {
    UpdateTelemetry(parent, base);
    trainer_next_telemetry = now + kTrainerTelemetryMs;
  }
}

}  // namespace
