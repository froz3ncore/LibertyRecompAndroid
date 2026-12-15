# Building the Android APK

The Android build has only been done on **Windows with Git Bash**. The scripts use `cygpath` and
Windows host tools (`dxc.exe`, `glslangValidator.exe`). Building on Linux or macOS needs small
changes to `os/android/scripts/env.sh`, `build_native.sh` and `setup_host_tools.sh`.

The generated C++ for the game is checked in, as it is upstream, so building needs no game files.

## Prerequisites

| Tool | Version used |
|---|---|
| Git for Windows (Git Bash) | any recent |
| Python | 3.12 |
| CMake | 3.31 (3.29 or newer is required) |
| Ninja | 1.11 |
| Android Studio | for the SDK, the platform tools and its bundled JDK (`jbr`, JDK 17+) |
| Android SDK platform | 35 |
| **Android NDK** | **r29, `29.0.14206865`** (older NDKs lack `std::jthread` in libc++) |

`os/android/scripts/env.sh` finds the SDK at `%LOCALAPPDATA%\Android\Sdk` and the JDK in
`C:\Program Files\Android\Android Studio\jbr`. Override `ANDROID_HOME`, `ANDROID_NDK`, `NDK_VER` or
`JAVA_HOME` if yours are elsewhere.

## Steps

All commands run in Git Bash from the repository root. For a fresh Git checkout
with real submodules, first run `python tools/setup_repo.py` to fetch and patch
dependencies. Skip that command for an already patched tree populated from ZIP archives.

```bash
# 1. Build the Vulkan driver proxy and the libadrenotools hooks (once)
bash os/android/scripts/build_driver_proxy.sh

# 2. Build the game, runtime, renderer and FidelityFX. Stage native libraries
#    in jniLibs and vulkan-temporal.bin in assets/Resources/shaders.
#    The first run downloads DXC and glslang into out/host-tools.
#    STRIP=1 strips the libraries (about a 93 MiB APK with temporal shaders).
STRIP=1 bash os/android/scripts/build_native.sh

# 3. Package the APK (debug-signed)
rm -f os/android/app/build/outputs/apk/debug/app-debug.apk
bash os/android/scripts/build_apk.sh

# 4. Install on the connected device and start the game
#    (through the launcher with "--ez play true", which presses Play at once)
bash os/android/scripts/install.sh
```

The output is `os/android/app/build/outputs/apk/debug/app-debug.apk`.

Notes:

- CMake fetches the pinned FidelityFX SDK on first configuration. To reuse a local
  checkout, set `FIDELITYFX_SOURCE_DIR` to its root before running `build_native.sh`.
  Match the revision in `glue/rexglue-sdk-main/cmake/rexglue_fidelityfx.cmake`.
  The shader packer also needs a Windows host `libzstd.dll` or `zstd.dll` on PATH.
- The native script checks the shader archive, FidelityFX library and OSD JNI
  export. It runs `check_hack_registry.py` when the upstream snapshot supplies it.
- The first native build compiles about 90 large generated source files and takes a long time.
  Later builds are incremental.
- **Delete the old APK before step 3.** Gradle's incremental packaging otherwise leaves tens of
  megabytes of dead space in it.
- Leave `STRIP` unset for development builds. Unstripped libraries let `ndk-stack`,
  `os/android/scripts/symbolize.sh` and simpleperf resolve symbols.
- The build type defaults to `RelWithDebInfo` (`BUILD_TYPE=Release` builds into a separate
  folder).
- `-DLIBERTY_ANDROID_PGO=generate` / `=<profile.profdata>` in `build_native.sh`'s configure step
  enables profile-guided optimization (see [PORTING.md](PORTING.md#1-building-for-android)).
- APKs built on different machines are signed with different debug keys. A device then has to
  uninstall the old build before installing the new one, which deletes the game and saves (see
  [INSTALL.md](INSTALL.md#upgrading-to-a-newer-version)).

## Full Chinese pack

Chinese rendering is optional and targets the US base game with native Vulkan
vector fonts enabled. The text is by GTA4 无名汉化组. The Xbox 360 revision is
by [一串猫](https://space.bilibili.com/147160348). This fork adds the renderer
integration. The original game archives and executable stay unchanged.

To build with Chinese, run the following in PowerShell **before** the native build
in step 2. Use Python 3.10+ and a Windows GCC toolchain with C++20 support.
Set `$zh` to your local Xbox 360 translation directory containing
`text/american.gxt`, `data/fonts.dat` and `textures/fonts.xtd`. Set `$us` to
the original US English GXT. Keep both directories outside the repository.

```powershell
$zh = 'D:/path/to/translated'
$us = 'D:/path/to/original/text/american.gxt'
$ms = 'glue/rexglue-sdk-main/thirdparty/libmspack/libmspack/mspack'
New-Item -ItemType Directory -Force out | Out-Null
gcc -O2 "-I$ms" tools/android/pack_zh_menu.c "$ms/lzxd.c" "$ms/system.c" -o out/pack_zh_menu.exe
if ($LASTEXITCODE) { throw 'Failed to build the font decoder' }
./out/pack_zh_menu.exe --raw "$zh/textures/fonts.xtd" out/zh_fonts.raw
if ($LASTEXITCODE) { throw 'Cannot decode the font or the output already exists' }
python -B tools/android/pack_zh_full.py --zh-root "$zh" --us-gxt "$us" --raw out/zh_fonts.raw
if ($LASTEXITCODE) { throw 'Chinese pack build failed' }
```

The decoder refuses to overwrite files. Reuse the decoded file if the source
has not changed. The packer matches 57,630 GXT keys and places glyphs in unused
blocks of the three retail font atlases. The native build stages
`out/zh_full/zh_data.bin` as `Resources/zh_full.bin`. A clean build without the
pack leaves the option unavailable. Keep generated files and APKs containing
these resources local.

For Xbox 360 episodes already localized by 一串猫, include each translated
`american.gxt` when building the pack. The additional files supply glyph
indices for the same font dictionary. The game still reads episode text from
the installed episode. Use the original English GXT for `$us` as above.

```powershell
python -B tools/android/pack_zh_full.py --zh-root "$zh" --us-gxt "$us" --raw out/zh_fonts.raw `
    --dlc-gxt "$dlc/TLAD/common/text/american.gxt" `
    --dlc-gxt "$dlc/TBOGT/common/text/american.gxt"
```

Set `$dlc` to the parent directory of the two extracted episodes. Omit either
argument if only one localized episode is available. Rebuild and stage the pack
before packaging the APK. Keep the base game archives in English.

For a source archive with all dependency patches already applied, configure
CMake with `-DLIBERTY_VERIFY_PATCHES_ONLY=ON` to check every patched file
against the manifest without running submodule setup. Rebuild `rexruntime`
when changing the XMem patch. A stale decoder that inserts padding after an
odd raw block can stall TBoGT while streaming `jersey/nj_02.img`.

### Offline checks

```powershell
foreach ($test in 'hosttest_full', 'hosttest_parse', 'hosttest_slice') {
    g++ -O2 -std=c++20 -I glue/rexglue-sdk-main/include "tools/android/tests/$test.cpp" -o "out/$test.exe"
    if ($LASTEXITCODE) { throw "Compilation failed for $test" }
    & "./out/$test.exe" out/zh_full/zh_data.bin
    if ($LASTEXITCODE) { throw "Check failed for $test" }
}
```

The tests check the pack structure, glyph coverage and parsing. The slicing
test simulates wrapped English lines and reports reassembly differences even
when no double-byte glyph was split. Check dialogue, controller prompts,
punctuation and line wrapping on a device as well.

### Device check

Enable **中文全量（试验）** in **Graphics settings**, save and relaunch.
For a single test with the game closed, run
`adb shell am start -W -n com.libertyrecomp/.LauncherActivity --ez play true --ez zh_full true`.

The older five-glyph menu preview is optional. With the same decoder, run
`./out/pack_zh_menu.exe "$zh/textures/fonts.xtd" out/zh_menu.bin` before step 2.
Select **中文菜单试验** or launch with `--ez play true --ez zh_menu_preview true`.
The full pack takes priority when both are enabled.

## Development helpers

| Script | Purpose |
|---|---|
| `logs.sh` | Follow the game's logcat output (`--dump` saves it, `--pull` also fetches the runtime's log files) |
| `push_args.sh <file>` | Push a settings profile as `args.txt` (`--clear` removes it) |
| `push_install_sources.sh <iso> [<tu>]` | Copy the installation sources to the device and preselect them |
| `live_cvar.sh --name=value ...` | Change settings in the running game |
| `fps.sh [seconds]` | Measure the presented frame rate through SurfaceFlinger |
| `cpu_frame.sh`, `gpu_counters.sh` | CPU and Adreno GPU profiling helpers |
| `symbolize.sh` | Symbolize a native crash backtrace |

`os/android/android_args/` holds the settings profiles used during development:
`perf.txt` (older handheld profile), `debug.txt` (verbose logging) and `rewrite_off.txt`
(disables the 0.5 renderer CPU changes).
