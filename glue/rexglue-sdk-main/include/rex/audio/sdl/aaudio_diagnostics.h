#pragma once

#include <SDL3/SDL_atomic.h>

#define REX_SDL_AAUDIO_DIAGNOSTICS_PROPERTY "liberty.audio.aaudio.diagnostics"

// Process-wide totals, kept alive by SDL. The device callback only increments
// these counters. The runtime samples them outside the device callback.
typedef struct RexSdlAAudioDiagnostics {
  SDL_AtomicU32 underruns;
  SDL_AtomicU32 missed_frames;
} RexSdlAAudioDiagnostics;
