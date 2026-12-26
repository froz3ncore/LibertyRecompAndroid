# Instrument the Android SDL source in the build tree so the pinned submodule
# stays byte-for-byte intact. Fail if an SDL update changes the instrumentation
# points, rather than silently shipping counters that cannot count.
function(rexglue_instrument_sdl_aaudio)
  get_target_property(sdl_sources SDL3-shared SOURCES)
  set(aaudio_sources ${sdl_sources})
  list(FILTER aaudio_sources INCLUDE REGEX "(/|^)SDL_aaudio\\.c$")
  if(NOT aaudio_sources)
    return()
  endif()
  list(LENGTH aaudio_sources aaudio_source_count)
  if(NOT aaudio_source_count EQUAL 1)
    message(FATAL_ERROR "Expected exactly one SDL AAudio source")
  endif()
  get_target_property(sdl_source_dir SDL3-shared SOURCE_DIR)
  get_filename_component(aaudio_source "${aaudio_sources}" ABSOLUTE BASE_DIR "${sdl_source_dir}")
  get_filename_component(aaudio_include_dir "${aaudio_source}" DIRECTORY)
  set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${aaudio_source}")
  file(READ "${aaudio_source}" source)
  set(header "#include <aaudio/AAudio.h>")
  set(underflow "LOGI(\"Audio playback underflow, missed %zu frames\", (callback_bytes - size) / framesize);")
  set(init "    impl->ThreadInit = Android_AudioThreadInit;")
  set(deinit "    SDL_zero(ctx);\n    LOGI(\"End AAUDIO %s\", SDL_GetError());")
  foreach(anchor IN ITEMS header underflow init deinit)
    string(FIND "${source}" "${${anchor}}" position)
    if(position EQUAL -1)
      message(FATAL_ERROR "SDL AAudio diagnostics instrumentation point changed: ${anchor}")
    endif()
  endforeach()
  string(REPLACE "${header}" "${header}
// LibertyRecomp instrumentation for output-ring underrun statistics.
#include <rex/audio/sdl/aaudio_diagnostics.h>
static RexSdlAAudioDiagnostics rex_aaudio_diagnostics;" source "${source}")
  string(REPLACE "${underflow}" "SDL_AddAtomicU32(&rex_aaudio_diagnostics.underruns, 1);
            SDL_AddAtomicU32(&rex_aaudio_diagnostics.missed_frames, (int)((callback_bytes - size) / framesize));
            ${underflow}" source "${source}")
  string(REPLACE "${init}" "    SDL_SetPointerProperty(SDL_GetGlobalProperties(),
        REX_SDL_AAUDIO_DIAGNOSTICS_PROPERTY, &rex_aaudio_diagnostics);
${init}" source "${source}")
  string(REPLACE "${deinit}" "    SDL_ClearProperty(SDL_GetGlobalProperties(), REX_SDL_AAUDIO_DIAGNOSTICS_PROPERTY);
${deinit}" source "${source}")
  set(generated "${CMAKE_CURRENT_BINARY_DIR}/SDL_aaudio_diagnostics.c")
  file(CONFIGURE OUTPUT "${generated}" CONTENT "${source}" @ONLY)
  list(REMOVE_ITEM sdl_sources "${aaudio_sources}")
  set_property(TARGET SDL3-shared PROPERTY SOURCES "${sdl_sources}")
  target_sources(SDL3-shared PRIVATE "${generated}")
  set_property(SOURCE "${generated}" TARGET_DIRECTORY SDL3-shared PROPERTY INCLUDE_DIRECTORIES
      "${aaudio_include_dir};${CMAKE_CURRENT_FUNCTION_LIST_DIR}/../include")
endfunction()
