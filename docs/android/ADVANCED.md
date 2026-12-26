# Advanced configuration

Launch and diagnostic settings live in plain text files in the app's data folder:

```
Android/data/com.libertyrecomp/files/
├── args.txt         launch settings (cvars), read at every start
├── live_cvars.txt   settings changed while the game runs (optional)
├── env.txt          environment variables for the Vulkan driver (optional)
├── driver.txt       which Vulkan driver to load (optional)
├── drivers/NAME/    custom driver packages (optional)
├── install/         installation sources (see INSTALL.md)
├── LibertyRecomp/   installed game, saves, shader cache, profiling output
└── Liberty Recompiled/logs/   runtime log files
```

To edit them, connect the device to a PC (MTP or `adb pull` / `adb push`), or use an on-device
file manager that can write to `Android/data`. Changes to `args.txt`, `env.txt` and `driver.txt`
take effect the next time the app starts. Fully close the app: swipe it away from recents, or
`adb shell am force-stop com.libertyrecomp`.

## FX filters

Open **Graphics & tuning settings → FX filters** to enable the built-in color grade
or import an FX file. In-game, open **Trainer → Settings → FX filters** to switch
filters or adjust parameters live. Both panels save the same selection, toggle,
and per-filter values automatically.

The mobile FX profile accepts one SDR technique with one full-screen graphics pass,
one clamped `COLOR` sampler, and scalar float, int, or bool parameters. Files can
include the bundled `ReShade.fxh` and use annotations such as `ui_label`, `ui_min`,
`ui_max`, and `ui_step`. Depth, external textures, custom includes, and multipass
techniques are outside this profile. Effects are disabled by default and bypassed
while HDR output is active.

## Launch settings: `args.txt`

One setting per line in the form `--name=value`. Lines starting with `#` are comments. On the
first launch the file is created from the defaults bundled in the APK. **Delete it to go back to
the defaults.** It is recreated on the next start.

### The default profile

These are the defaults, tuned on a Retroid Pocket 5 (Snapdragon 865):

| Setting | Default | Meaning |
|---|---|---|
| `--gta4_output_height_cap` | `720` | Output height. The game renders at 720p and the display scales it to the panel. `0` uses the panel resolution. *Restart.* |
| `--gta4_native_upscaler` | `native` | `native` renders at the output resolution. `fsr1` renders below it and upscales with AMD FSR 1. *Restart.* |
| `--gta4_fsr1_quality` | `quality` | FSR 1 render scale: `ultra_quality`, `quality` (1/1.5), `balanced` (1/1.7), `performance` (1/2). Only with `fsr1`. *Restart.* |
| `--gta4_native_anti_aliasing` | `fxaa` | `off`, `fxaa` or `smaa`. The MSAA/SSAA modes exist but are far too heavy for a phone GPU. |
| `--gta4_frame_limit` | `30` | `0` (unlocked), `30`, `40`, `60`, `120`. On a 60 Hz panel, 30 divides evenly and gives the smoothest result. |
| `--gta4_present_mode` | `vsync` | `vsync` or `immediate` (tearing, lower latency). |
| `--gta4_draw_distance_scale` | `1.0` | World draw distance. `1.0` is the console's. |
| `--gta4_dynamic_draw_distance` | `true` | Lowers the draw distance while frames miss the 30 FPS budget and restores it once there is headroom. |
| `--gta4_dynamic_draw_distance_min` | `0.80` | The lowest fraction of the draw distance the dynamic controller may use. Lower values can break dynamic shadows. |
| `--gta4_shadow_map_base_size` | `256` | Shadow map base size. `256` is the console's. `512` is sharper and costs about 4 FPS in heavy scenes. *Restart.* |
| `--gta4_shadow_distance_scale` | `1.0` | Range of the sun shadows. Values below 1.0 are raised to 1.0, because they make vehicle and pedestrian shadows sink into the ground. Above 1.0 costs GPU time. *Restart.* |
| `--gta4_reflection_resolution` | `original` | Reflection resolution: `original`, `1080p`, `full`. *Restart.* |
| `--gta4_reflection_capture_distance` | `near` | Distance of the environment reflection capture: `near`, `original`, `extended`, `far`. |
| `--gta4_traffic_density_scale` | `0.4` | Moving traffic. The PC default is 1.25, the console's is 1.0. *Restart.* |
| `--gta4_parked_car_density_scale` | `0.4` | Parked cars. *Restart.* |
| `--gta4_ped_density_scale` | `0.4` | Pedestrians. *Restart.* |
| `--gta4_scenario_ped_density_scale` | `0.4` | Scenario pedestrians (people sitting, working and so on). *Restart.* |
| `--gta4_motion_blur` | `false` | The title's motion blur. |
| `--gta4_native_max_queued_frames` | `3` | How many frames the game may run ahead of the renderer (1–4). Lower values cut latency and cost throughput. |
| `--gta4_fps_guard` | `0` | `1`–`3`: update the environment reflection only every other frame while the game misses 30 FPS. Shadows are never reduced. |
| `--gta4_profile_native_detailed_cpu` / `_gpu` | `false` | Renderer profiling scopes, for development only. |
| `--log_level` | `warn` | Log verbosity, see [Logs](#logs). |

*Restart* means the value is only read at startup. The other settings can also be changed while the
game is running (see [live tuning](#live-tuning-live_cvarstxt)).

Population density and draw distance mostly cost CPU time. Resolution, anti-aliasing, shadows and
reflections mostly cost GPU time. On the Snapdragon 865 the default profile is GPU-bound in the
heaviest places.

### Ready-made profiles

Paste one of these over the matching lines in `args.txt`. The frame rates are from a Retroid
Pocket 5 in the heaviest spot found (a bridge with a far view of the city at night).

**Default: native 720p.** About 25–29 FPS in the heaviest spot and a steady 30 elsewhere.

```
--gta4_output_height_cap=720
--gta4_native_upscaler=native
```

**Sharper: 1080p output, FSR 1 from 720p.** Similar frame rate, slightly sharper on a 1080p
panel, with FSR's sharpening look.

```
--gta4_output_height_cap=1080
--gta4_native_upscaler=fsr1
--gta4_fsr1_quality=quality
```

**Native 1080p.** About 20–25 FPS. Feels like the console in heavy scenes.

```
--gta4_output_height_cap=0
--gta4_native_upscaler=native
```

**Faster: lower internal resolution.** For weaker Adreno chips.

```
--gta4_output_height_cap=720
--gta4_native_upscaler=fsr1
--gta4_fsr1_quality=performance
--gta4_native_anti_aliasing=off
--gta4_dynamic_draw_distance_min=0.55
--gta4_reflection_aa=off
```

**Console-like world.** More traffic and people, at a CPU cost. Fine on faster chips than the 865.

```
--gta4_traffic_density_scale=1.0
--gta4_parked_car_density_scale=1.0
--gta4_ped_density_scale=1.0
--gta4_scenario_ped_density_scale=1.0
```

### Other useful settings

| Setting | Meaning |
|---|---|
| `--android_surface=WxH` | Fixes the size of the Android surface, for example `1280x720`. The display hardware scales it to the panel. Read by the app before the game starts. Currently broken together with `--gta4_output_height_cap`: the picture is drawn into a corner of the screen. |
| `--gta4_reflection_aa=off` | No MSAA on the low-resolution reflection captures. Saves some GPU time at no visible cost. *Restart.* |
| `--gta4_reflection_resolution=original` | Reflection capture resolution preset: `original` (default on Android), `half` (1/2), `quarter` (1/4), `1080p`, or `full`. Per-family overrides (`--gta4_water_reflection_resolution`, `--gta4_environment_reflection_resolution`, `--gta4_mirror_reflection_resolution`) accept the same values plus `inherit`. *Restart.* |
| `--gta4_native_pipeline_compile_threads=1` | Background worker threads for Vulkan pipeline compilation (1–5, default 1). *Restart.* |
| `--gta4_native_pipeline_lookahead=false` | Experimental. Samples upcoming draws at the start of pipelined frame recording, with up to eight preparation attempts and a 500 µs soft budget per frame. Requires `gta4_native_pipeline_prewarm` and the background compiler. Info logging reports `pipeline lookahead` timing. |
| `--gta4_native_startup_prewarm=false` | Experimental. Preloads up to 128 frequent shaders from learned `.recipes` at startup (1 s soft budget) when `--gta4_native_pipeline_prewarm=true`. *Restart.* |
| `--gta4_native_converted_texture_disk_cache=false` | Experimental. Disk cache (256 fixed slots, ≤ 1 MiB each) for CPU-decoded base levels of large 2D textures. *Restart.* |
| `--gta4_native_hitch_threshold_ms=50` | Frame interval threshold in milliseconds for recording the most recent 16 frame hitches (`0` disables recording). |
| `--gta4_native_hitch_log=false` | Logs per-stage hitch breakdowns when frame intervals exceed `--gta4_native_hitch_threshold_ms` and prints a recent-16 summary on shutdown. |
| `--audio_adaptive_rebuffer=true` | Default on Android. After an audio underrun, aims to rebuild a 2–6 block recovery cushion. Extra recovery silence is limited to six blocks (~32 ms). Set `false` for an A/B test. The audio summary separates `empty_queue`, `refill_wait`, `guest_zero`, producer gaps, SDL submission failures and AAudio output-ring underruns. Output-ring fields are `-1` on backends without these counters. Use info logging for clean windows. |
| `--audio_use_little_cores=true` | Android launcher → Graphics settings → Run audio processing on little cores. Experimental and off by default. Applies on next launch to the guest mixer and XMA decoder threads. The threads keep system scheduling if Android exposes no usable lower CPU tier. With debug logging, find the selected CPUs under `audio-affinity` and compare producer gaps and output underruns. |
| `--gta4_stale_object_guard=true` | Default on. Prevents a crash when the game frees an object another thread still uses (see [PORTING.md](PORTING.md#5-stability)). |
| `--gta4_native_skip_pixel_shaders=auto` | Default. Skips deferred light-volume shader `2673E2AF` on Turnip and drivers that do not report an identity. Other identified drivers render it normally. Set a comma-separated list of shader hash prefixes to override automatic behavior, or use an empty value to skip none. |
| `--gta4_native_water_reflection_min_indices=0` | Default 0 (off). Skips draws with fewer indices than this in the water reflection, for example `300`. Small objects disappear from the reflection; at the bridge the reflection is ~500 mostly small draws. Live. |
| `--gta4_native_shadow_min_indices=0` | Default 0 (off). Skips draws with fewer indices than this in the shadow map passes. Small objects lose their shadows. Live. |
| `--gta4_native_vertex_cache_order=true` | Default on. Reorders triangles of opaque draws for the GPU vertex cache on a background thread. Same image, slightly less GPU time. Live. |
| `--android_pin_hot_threads=false` | Default off. Keeps the busiest threads on the big CPU cores. It made those threads faster on the Retroid Pocket 5 but did not raise the frame rate. Live. |
| `--install_game_source=PATH` / `--install_update_source=PATH` | Installation sources, instead of the `install/` folder. |
| `--audio_maxqframes=32` | Audio blocks queued ahead of playback (1-64, each ~5.3 ms), which is also the audio delay. Default 32 (~170 ms) on Android since 0.5.7.7; it was 64 (~340 ms behind the picture). 16 (~85 ms) is tighter but can stutter during frame hitches on slower devices; raise it if the sound crackles. *Restart.* |
| `--touch_controls=auto` | Launcher → Touch layout → Show controls. `auto` hides controls when a gamepad is connected, `on` always shows them, `off` hides them. |
| `--gta4_touch_layout=liberty` | Launcher → Control options → Touch layout. XHYN Mobile (`liberty`) is the Android default. Xbox (`gamepad`) uses a fixed controller with floating sticks. Mobile (`context`) changes actions for walking, combat and driving. Changes apply on the next game launch. |
| `--gta4_camera_auto_center=false` | Launcher → Control options → Auto-center camera. Follow-camera auto-centering during walking and driving is off by default on Android. Applies on the next launch. |
| `--gta4_touch_steering_buttons=false` | Mobile only. Switch cars to steering arrows and adjacent pedals. Tap to nudge, hold to turn further, or slide between arrows or pedals. Bikes, aircraft and scripted analog stick controls keep their sticks. |
| `--gta4_touch_steer_pct=100` | Car steering response, 25–200%. A higher value increases stick response near the center or reduces time to full lock with arrows. |
| `--gta4_touch_look_pct=100` | On-foot camera speed, 10–300% of the saved touch preference. Drag on Run, Aim or Fire to look while holding the button. |
| `--gta4_touch_aim_pct=100` | Aiming and scope camera speed, 10–300%. |
| `--gta4_touch_vehicle_pct=100` | Vehicle camera speed, 10–300%, independent of steering. |
| `--gta4_touch_flight_pct=100` | Helicopter and parachute camera speed, 10–300%. |
| `--gta4_touch_normalize=true` | Scale camera swipes to a reference height of 720. Disable for the old pixel-based response. |
| `--gta4_touch_walk_ms=35` | Walking stick smoothing time in milliseconds, 0–100. Zero disables smoothing. Release stops immediately. |
| `--gta4_touch_symbols=false` | Show original vector icons for 45+ gameplay actions (on-foot, combat, driving, flight, phone) and keep text for editing. |
| `--gta4_touch_aim_lock=false` | Mobile only. Hold Aim for ~0.45 s to lock aiming hands-free until tapped again (auto-clears on vehicle/phone/pause/cutscene). Also toggleable in-game via Pause → Touch. |
| `--gta4_touch_stick_mode=auto` | Mobile movement stick mode override: `auto` (follow `touch-controls.ini`), `fixed`, `floating`, or `invisible` (hidden until touched). |
| `--android_touch_gyro=off` | Android launcher option for mobile controls. Choose `aim` or `always` to enable gyro input during gameplay. |
| `--android_touch_gyro_pct=100` | Gyroscope sensitivity, 10–300%. The pause menu's Touch panel adjusts the base camera speeds saved in `LibertyRecomp/touch-controls.ini`. |
| `--touch_controls_controller_only=true` | Default on Android. In `auto` mode, only a game controller hides the touch controls. Keyboards and mice are ignored, because handhelds report their built-in buttons as both. |

> [!WARNING]
> Do **not** set `--gta4_shadow_cascade_count`. The quality-table field it patches is not really
> the cascade count. Any value below the stock one removes pedestrian and vehicle shadows and makes
> tree shadows flicker.

Every renderer feature added for Android sits behind its own setting, so a regression can be
switched off without a rebuild. [`os/android/android_args/rewrite_off.txt`](../../os/android/android_args/rewrite_off.txt)
turns off all of the renderer CPU optimizations from 0.5. If a new version misbehaves where an old
one did not, append those lines to `args.txt`.

## Quick Resume (single-player experiment)

Enable **Quick Resume** in the launcher's Graphics settings, save the settings
and start the game. The option defaults to off. During single-player gameplay,
press Home and return through Android's recent apps. If the game process is
still alive, the frame producer can continue from the point where it stopped.
Save normally before leaving. Android can reclaim the process, and Quick Resume
creates no save or disk snapshot. Pressing Play again starts a new session.

The game checks for local player control, network activity, loading screens,
menus and save operations. When it cannot verify the session or reach the
frame boundary within two seconds, normal background behavior continues.
Opening the notification shade alone may leave the activity visible.

To test for one launch without changing the stored preference, run the following
from a stopped game.

```sh
adb shell am start -W -n com.libertyrecomp/.LauncherActivity --ez play true --ez quick_resume true
adb logcat -s QuickResume:I
```

Look for `armed=1`, matching `park` and `wake` frame numbers, and the two
game timer deltas after returning. A frame number alone cannot show whether
simulation time advanced. Verify sound, controls and rendering after returning.

## Live tuning: `live_cvars.txt`

While the game runs, it checks `files/live_cvars.txt` once a second. Whenever the file changes,
every `--name=value` line in it is applied immediately. This is the fastest way to compare
settings in the same spot:

```
adb shell "echo --gta4_draw_distance_scale=0.8 > /sdcard/Android/data/com.libertyrecomp/files/live_cvars.txt"
```

Every applied or rejected line is logged as `live-cvar name=value applied|rejected` (tag
`LibertyRecomp`). Settings marked *Restart* above are accepted but do nothing until the next launch.

> [!IMPORTANT]
> `live_cvars.txt` is **not** deleted when the game exits, and it is applied again on the next
> launch. Delete it when you are done experimenting, and copy the values you liked into
> `args.txt`.

From a PC with the repository checked out, `os/android/scripts/live_cvar.sh --name=value ...` does
the same thing and prints the result.

## Driver selection: `driver.txt`

The native renderer can use Vulkan 1.1 with the required device extensions and features.
Vulkan 1.1 requires `VK_EXT_descriptor_indexing`, `VK_KHR_buffer_device_address`,
`VK_KHR_dynamic_rendering`, `VK_KHR_depth_stencil_resolve` and
`VK_KHR_create_renderpass2`. The driver must expose the descriptor, address,
dynamic rendering, depth clamp, sample-rate shading and independent blend
features listed in the launch report. Devices without `shaderInt64` can use
the 32-bit shader fallback for the renderer's supported integer operations.

The APK bundles a Mesa Turnip build (StevenMXZ 26.3.0-R6, for
Adreno 6xx/7xx) and loads it through libadrenotools. Without root, this replaces the system driver
for this app only.

Since 0.5.6.3 the driver is chosen on the [launcher](INSTALL.md#2-open-the-app-the-launcher)
screen, which also imports driver zips. The launcher writes your choice to `driver.txt`, and the
file can still be edited by hand. It holds a single line:

| Content | Driver |
|---|---|
| *(no file)* or `turnip` | Bundled Turnip on devices with KGSL. Other devices use the system driver. |
| `system` | The device's own Vulkan driver. |
| `dimensity` | MediaTek Dimensity option. Uses system Vulkan and the existing capability-based compatibility paths for Mali and Immortalis. |
| `custom:NAME` | A driver package you provide in `files/drivers/NAME/`. |

A custom driver package is a folder with the driver library (`.so`) and, optionally, the
`meta.json` of an AdrenoTools/Turnip release zip. **Import driver (.zip)** on the launcher does the
unpacking. By hand, unpack the zip into `files/drivers/NAME/` and put `custom:NAME` in
`driver.txt`. If `meta.json` names a `libraryName`, that library is used.
Otherwise the folder must contain exactly one `.so`.

If the bundled Turnip or a custom driver fails to load, the app falls back to the system driver
(since 0.5.6.2) and records both in the log (tag `LibertyDriver`) and in `files/last_launch.txt`.
The launcher reports missing required Vulkan capabilities before starting the renderer.
The **Dimensity / Mali · 540p** preset selects native rendering, anti-aliasing off,
a 30 FPS cap and quarter-resolution reflections. It is a starting point for
testing lower-end Mali GPUs. Vulkan capabilities still depend on the device firmware.

The file may be saved with any editor: upper and lower case, surrounding spaces and the invisible
byte-order mark that Windows Notepad adds are all ignored. The same applies to `args.txt` and
`env.txt`.

Drivers tried on the Adreno 650:

- Turnip 26.3.0-R6 (bundled): the fastest.
- Turnip T30 / 26.3.0 (Mr_Purple): about 10% slower.
- ETK 26.1.3: about the same speed as R6.
- 26.3.0-r2 (Banners): hung the GPU.

## Driver environment: `env.txt`

`NAME=value` lines are exported before the Vulkan driver loads. `#` starts a comment. By default
the app sets `TU_DEBUG=sysmem`, which makes Turnip render directly to system memory instead of the
tiled GMEM path. That is clearly faster for this renderer's many small passes on the Adreno 650.
To try the tiled path:

```
TU_DEBUG=
```

`LIBERTY_FORCE_MEMFD=1` makes the game allocate its emulated Xbox 360 memory with a memfd instead
of Android's shared-memory API. The game already falls back to it by itself when the shared-memory
call fails (0.5.7.4 and newer), so this is only a workaround to try if the game fails with
"Unable to reserve the 4gb guest address space".

Any other Mesa/Turnip variable works the same way, for example `MESA_SHADER_CACHE_DISABLE=true` or
`TU_DEBUG=sysmem,noubwc`.

## Logs

The game logs to Android's logcat:

```
adb logcat -s LibertyRecomp LibertyDriver SDL DEBUG
```

By default only warnings and errors from the Android layer appear. The runtime's own log lines
need **both** of these lines in `args.txt`:

```
--diagnostics=true
--diagnostics_categories=logging
--log_level=info
```

> [!WARNING]
> `--diagnostics_categories` without `--diagnostics=true` makes the runtime exit immediately.
> Add or remove these two lines together.

Crashes are logged by Android's `DEBUG` tag with a native backtrace. Since 0.5.7.3 the launcher
also turns every crash of the game process into `files/crash_reports/crash-DATE.txt`, from what
Android keeps about it (ApplicationExitInfo and the tombstone): the signal, the crashing thread's
backtrace, the last log lines of the process, the device and driver details, and the end of the
runtime log. The raw tombstone is saved next to it as `.tombstone.pb`. The runtime writes its own
log files to `files/Liberty Recompiled/logs/`. Since 0.5.7.3 this log is on by default, at the
`--log_level` from `args.txt`, unless `args.txt` sets `--diagnostics` itself. Every start also
writes the device, GPU and driver details to `files/last_launch.txt`. Without a PC, a full logcat can be captured with
*Developer options > Take bug report*. Include these when you report a problem on the
[Issues](https://github.com/vaduur/LibertyRecompAndroid/issues) page, along with the
device model, the Android version and your `args.txt`.

## Measuring performance

`os/android/scripts/fps.sh [seconds]` reads the game's real presentation rate from SurfaceFlinger.
It needs a PC with the repository and adb. `os/android/scripts/gpu_counters.sh` and
`os/android/tools/kgslperf.c` read the Adreno GPU busy counters.

When comparing settings, measure in the same place at the same time of day. Night scenes and day
scenes load the GPU very differently, and shadows are only visible in daylight.
