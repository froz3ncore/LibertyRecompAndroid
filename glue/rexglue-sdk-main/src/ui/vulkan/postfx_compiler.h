#pragma once

#include <cstdint>
#include <string>
#include <string_view>
#include <vector>

namespace rex::ui::vulkan::postfx {

constexpr size_t kMaxSourceBytes = 128 * 1024;
constexpr uint32_t kMaxUniformBytes = 128;

enum class ParameterType { kFloat, kInt, kBool };

struct Parameter {
  std::string name;
  std::string label;
  ParameterType type;
  uint32_t offset;
  float initial;
  float minimum;
  float maximum;
  float step;
};

struct Shader {
  std::string entry;
  std::vector<uint32_t> words;
};

struct Effect {
  Shader vertex, fragment;
  std::vector<Parameter> parameters;
  uint32_t uniform_size = 0;
  bool linear_sampler = true;
};

__attribute__((visibility("default"))) bool Compile(std::string_view source,
    std::string_view common_header, uint32_t width, uint32_t height,
    Effect& effect, std::string& error);

}  // namespace rex::ui::vulkan::postfx
