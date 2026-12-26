#!/bin/bash
# Configure (once), build and stage the native side for the APK:
#   jniLibs/arm64-v8a  libmain.so, librexruntime*.so, librexgpu-*.so,
#                      libamd_fidelityfx_vk*.so, libliberty_fx.so, libSDL3*.so, libc++_shared.so
#   assets/Resources   fonts, button prompts, the RPF key and temporal shaders
#
# usage: build_native.sh [jobs]      (default: number of CPUs - 2)
set -euo pipefail
. "$(dirname "$0")/env.sh"
JOBS="${1:-$(( $(nproc) > 3 ? $(nproc) - 2 : 1 ))}"

[ -d "$ANDROID_NDK" ] || { echo "no NDK at $ANDROID_NDK"; exit 1; }

python "$APP_DIR/scripts/materialize_symlinks.py"
"$APP_DIR/scripts/setup_host_tools.sh"

# Snapdragon 865 and every Android 10+ arm64 device we target are ARMv8.2:
# inline LSE atomics instead of outline-atomic calls, and native ELF TLS
# (API 29+) instead of emulated TLS. Both are hot in the guest thread.
CPU_FLAGS="-march=armv8.2-a -fno-emulated-tls"
if [ ! -f "$BUILD_DIR/build.ninja" ] ||
   ! grep -q -- "-fno-emulated-tls" "$BUILD_DIR/CMakeCache.txt" ||
   ! grep -q "REXGLUE_ENABLE_FIDELITYFX:BOOL=ON" "$BUILD_DIR/CMakeCache.txt" ||
   ! grep -q "SDL_HAPTIC:BOOL=ON" "$BUILD_DIR/CMakeCache.txt" ||
   [ -n "${FIDELITYFX_SOURCE_DIR:-}" ]; then
  HOST_ARGS=()
  if ZSTD_DLL="$(command -v libzstd.dll || command -v zstd.dll)"; then
    HOST_ARGS+=("-DGTA4_TEMPORAL_ZSTD_LIBRARY=$(cygpath -m "$ZSTD_DLL")")
  fi
  # Offline builds may use a local checkout of the pinned SDK.
  if [ -n "${FIDELITYFX_SOURCE_DIR:-}" ]; then
    HOST_ARGS+=("-DFETCHCONTENT_SOURCE_DIR_FIDELITYFX=$(cygpath -am "$FIDELITYFX_SOURCE_DIR")")
  fi
  echo "== configuring $BUILD_TYPE in $BUILD_DIR"
  cmake -S "$REPO" -B "$BUILD_DIR" -G Ninja \
    -DCMAKE_C_FLAGS="$CPU_FLAGS" \
    -DCMAKE_CXX_FLAGS="$CPU_FLAGS" \
    -DCMAKE_TOOLCHAIN_FILE="$REPO/toolchains/android.cmake" \
    -DANDROID_NDK="$ANDROID_NDK" \
    -DANDROID_ABI=arm64-v8a \
    -DANDROID_PLATFORM=android-28 \
    -DANDROID_STL=c++_shared \
    -DLIBERTY_RECOMP_TARGET_PLATFORM=android \
    -DLIBERTY_RECOMP_ANDROID_RUNTIME_ASSETS=ON \
    -DREXGLUE_ENABLE_FIDELITYFX=ON \
    -DCMAKE_BUILD_TYPE="$BUILD_TYPE" \
    -DCMAKE_POLICY_VERSION_MINIMUM=3.5 \
    -DREXGLUE_ENABLE_TRACY=OFF \
    -DGTA4_NATIVE_DXC="$(cygpath -m "$REPO/out/host-tools/dxc/bin/x64/dxc.exe")" \
    -DGTA4_NATIVE_SPIRV_VAL="$(cygpath -m "$ANDROID_NDK/shader-tools/windows-x86_64/spirv-val.exe")" \
    -DGTA4_NATIVE_GLSLANG_VALIDATOR="$(cygpath -m "$REPO/out/host-tools/glslang/bin/glslangValidator.exe")" \
    -DGTA4_NATIVE_DXC_LIBRARY_PATH="$(cygpath -m "$REPO/out/host-tools/dxc/bin/x64")" \
    "${HOST_ARGS[@]}"
fi

# Calls between unhooked recompiled functions bypass the weak sub_X aliases so
# the compiler can inline them (idempotent; a new codegen loses the rewrite).
# Off by default: no measurable gain at the bridge, neither before registers
# became C++ locals nor after (2026-10-10, with functions named by address in
# the sources kept indirect as nfsmw-android does), and the first build with
# them crashed in game code. DIRECT_CALLS_ENABLE=1 turns them on.
DIRECT_CALLS="$REPO/glue/rexglue-sdk-main/gta4-recomp/tools/direct_calls.py"
if [ "${DIRECT_CALLS_ENABLE:-0}" = "1" ]; then
  python "$(cygpath -m "$DIRECT_CALLS")" apply
else
  python "$(cygpath -m "$DIRECT_CALLS")" undo
fi
echo "== building with $JOBS jobs"
# Some upstream snapshots do not ship the safe-mode registry checker.
REGISTRY_CHECK="$REPO/glue/rexglue-sdk-main/gta4-recomp/tools/check_hack_registry.py"
if [ -f "$REGISTRY_CHECK" ]; then
  python "$REGISTRY_CHECK" || { echo "!! hack registry check failed"; exit 1; }
else
  echo "== skipping hack registry check (check_hack_registry.py not provided)"
fi
cmake --build "$BUILD_DIR" --target LibertyRecomp -- -j"$JOBS" || { echo "!! native build failed"; exit 1; }

TEMPORAL_BIN="$BUILD_DIR/glue/rexglue-sdk/src/graphics/generated/gta4_native/temporal/vulkan-temporal.bin"
[ -s "$TEMPORAL_BIN" ] || { echo "!! missing temporal shaders: $TEMPORAL_BIN"; exit 1; }
FFX_LIBS=("$REX_OUT_DIR"/libamd_fidelityfx_vk*.so)
[ -s "${FFX_LIBS[0]}" ] || { echo "!! missing FidelityFX Vulkan library in $REX_OUT_DIR"; exit 1; }
[ -s "$REX_OUT_DIR/libliberty_fx.so" ] || { echo "!! missing the FX compiler in $REX_OUT_DIR"; exit 1; }

echo "== staging libraries"
mkdir -p "$JNILIBS"
# Only the engine's libraries; the driver proxy's come from build_driver_proxy.sh.
rm -f "$JNILIBS"/libmain.so "$JNILIBS"/libliberty_install.so "$JNILIBS"/libliberty_fx.so "$JNILIBS"/librexruntime.so "$JNILIBS"/librexgpu-*.so "$JNILIBS"/libamd_fidelityfx_vk*.so "$JNILIBS"/libSDL3.so "$JNILIBS"/libc++_shared.so
for so in "$BUILD_DIR"/glue/gta4-recomp/libmain.so \
          "$BUILD_DIR"/glue/gta4-recomp/libliberty_install.so "$REX_OUT_DIR"/librexruntime.so \
          "$REX_OUT_DIR"/librexgpu-*.so "${FFX_LIBS[@]}" "$REX_OUT_DIR"/libSDL3.so \
          "$REX_OUT_DIR"/libliberty_fx.so; do
  [ -f "$so" ] || continue
  # Packaged unstripped by default so ndk-stack and simpleperf can resolve
  # frames. STRIP=1 makes a smaller APK.
  if [ "${STRIP:-0}" = "1" ]; then
    "$NDK_BIN/llvm-strip" --strip-unneeded -o "$JNILIBS/$(basename "$so")" "$so"
  else
    cp "$so" "$JNILIBS/"
  fi
done
cp "$NDK_SYSROOT_LIB/libc++_shared.so" "$JNILIBS/"

echo "== checks"
# A hook added after the hooked list was taken must not be bypassed.
NM_OUT="$(mktemp)"
"$NDK_BIN/llvm-nm" --defined-only "$BUILD_DIR/glue/gta4-recomp/libmain.so" > "$NM_OUT"
python "$(cygpath -m "$DIRECT_CALLS")" check "$(cygpath -m "$NM_OUT")" || {
  echo "!! run: direct_calls.py hooks <llvm-nm libmain.so> && direct_calls.py apply, then rebuild"; exit 1; }
rm -f "$NM_OUT"
for symbol in SDL_main Java_com_libertyrecomp_LibertyActivity_nativeGetPerf \
    Java_com_libertyrecomp_GpuWatchdog_nativeFailure \
    Java_com_libertyrecomp_GpuWatchdog_nativeGameProgress \
    Java_com_libertyrecomp_LibertyActivity_nativeTrainerSubmit \
    Java_com_libertyrecomp_LibertyActivity_nativeTrainerStatus \
    Java_com_libertyrecomp_LibertyActivity_nativeTrainerState \
    Java_com_libertyrecomp_LibertyActivity_nativeTrainerSetMenuOpen \
    Java_com_libertyrecomp_LibertyActivity_nativeQuickResumeBackground \
    Java_com_libertyrecomp_TouchLabels_nativeInstall \
    Java_com_libertyrecomp_TouchGyroscope_nativeSample \
    Java_com_libertyrecomp_TouchSessionPanel_nativeAvailable \
    Java_com_libertyrecomp_TouchSessionPanel_nativeRead \
    Java_com_libertyrecomp_TouchSessionPanel_nativeApply \
    Java_com_libertyrecomp_LibertyActivity_nativeInitPhoneVibration \
    Java_com_libertyrecomp_LibertyActivity_nativeClearPhoneVibration \
    Java_com_libertyrecomp_LibertyActivity_nativePollTouchEditorRequest \
    Java_com_libertyrecomp_LibertyActivity_nativeReloadLibertyTouchLayout; do
  "$NDK_BIN/llvm-nm" -D --defined-only "$JNILIBS/libmain.so" | grep -E " $symbol$" >/dev/null || {
    echo "!! $symbol is not exported from libmain.so"; exit 1; }
done
"$NDK_BIN/llvm-nm" -D --defined-only "$JNILIBS/libliberty_fx.so" | \
    grep -E ' Java_com_libertyrecomp_PostFxSettings_nativeInspect$' >/dev/null || {
  echo "!! missing the FX compiler JNI export"; exit 1; }
# Every DT_NEEDED entry must be either staged here or a system library.
for so in "$JNILIBS"/*.so; do
  for need in $("$NDK_BIN/llvm-readelf" -d "$so" | sed -n 's/.*Shared library: \[\(.*\)\]/\1/p'); do
    case "$need" in
      libc.so|libm.so|libdl.so|liblog.so|libandroid.so|libvulkan.so|libEGL.so|libGLESv2.so|libGLESv3.so|libOpenSLES.so|libaaudio.so|libz.so|libmediandk.so|libnativewindow.so|libjnigraphics.so) ;;
      *) [ -f "$JNILIBS/$need" ] || { echo "!! $(basename "$so") needs $need, which is not staged"; exit 1; } ;;
    esac
  done
done
ls -la "$JNILIBS"

echo "== staging resources"
RES="$ASSETS/Resources"
rm -rf "$RES"
mkdir -p "$RES/button_prompts"
cp -r "$REPO/LibertyRecompLib/font_atlases" "$RES/"
cp -r "$REPO/LibertyRecompLib/private/button_prompts/." "$RES/button_prompts/"
[ -f "$REPO/LibertyRecompLib/aes_key.bin" ] && cp "$REPO/LibertyRecompLib/aes_key.bin" "$RES/"
mkdir -p "$RES/shaders"
cp "$TEMPORAL_BIN" "$RES/shaders/"
if [ -f "$REPO/out/zh_menu.bin" ]; then
  cp "$REPO/out/zh_menu.bin" "$RES/zh_menu.bin"
fi
# Full Chinese pack (opt-in). Generated by tools/android/pack_zh_full.py from
# the local translator assets; absent pack simply leaves the feature off.
if [ -f "$REPO/out/zh_full/zh_data.bin" ]; then
  cp "$REPO/out/zh_full/zh_data.bin" "$RES/zh_full.bin"
fi
if [ -f "$REPO/out/zh_full/zh_overlay.bin" ]; then
  cp "$REPO/out/zh_full/zh_overlay.bin" "$RES/zh_overlay.bin"
fi
du -sh "$RES"
echo "== done"
