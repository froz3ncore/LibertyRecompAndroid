# ReShade FX compiler

This directory contains the parser, preprocessor and SPIR-V backend from
[ReShade v6.7.3](https://github.com/crosire/reshade/tree/v6.7.3), under
[BSD-3-Clause](LICENSE.md). The upstream tag archive has SHA-256
`0a771b62095d145028944e3944a6dedaa8a58cc9f91aee48b61679910987f9d1`.

Liberty supplies virtual includes only. Its SPIR-V backend lowers the uniform
block to push constants and binds combined image samplers in descriptor set 0.
The Windows injector, add-ons and presets are not part of this integration.
