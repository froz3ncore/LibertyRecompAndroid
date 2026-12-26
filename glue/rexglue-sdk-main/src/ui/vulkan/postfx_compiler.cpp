#include "postfx_compiler.h"

#include <algorithm>
#include <cmath>
#include <cstring>
#include <memory>

#include <spirv-tools/libspirv.h>
#include <spirv.hpp>

#include "effect_codegen.hpp"
#include "effect_parser.hpp"
#include "effect_preprocessor.hpp"

namespace rex::ui::vulkan::postfx {
namespace {

const reshadefx::annotation* FindAnnotation(const reshadefx::uniform& uniform,
                                           std::string_view name) {
  for (const auto& annotation : uniform.annotations) {
    if (annotation.name == name) return &annotation;
  }
  return nullptr;
}

float Number(const reshadefx::type& type, const reshadefx::constant& value) {
  if (type.is_floating_point()) return value.as_float[0];
  if (type.is_signed()) return float(value.as_int[0]);
  return float(value.as_uint[0]);
}

float AnnotationNumber(const reshadefx::uniform& uniform, std::string_view key,
                       float fallback) {
  const auto* annotation = FindAnnotation(uniform, key);
  return annotation && annotation->type.is_scalar()
             ? Number(annotation->type, annotation->value) : fallback;
}

bool Assemble(const reshadefx::codegen& backend, const std::string& entry, Shader& shader,
              std::string& error) {
  std::string binary, warnings;
  if (!backend.assemble_code_for_entry_point(entry, binary, error, warnings) ||
      binary.size() < 5 * sizeof(uint32_t) || binary.size() > 512 * 1024 ||
      binary.size() % sizeof(uint32_t)) {
    if (error.empty()) error = "Could not assemble the Vulkan shader.";
    return false;
  }
  shader.entry = entry;
  shader.words.resize(binary.size() / sizeof(uint32_t));
  std::memcpy(shader.words.data(), binary.data(), binary.size());
  const spv_context context = spvContextCreate(SPV_ENV_VULKAN_1_1);
  if (!context) {
    error = "Could not initialize the Vulkan shader validator.";
    return false;
  }
  spv_diagnostic diagnostic = nullptr;
  const auto result = spvValidateBinary(context, shader.words.data(), shader.words.size(),
                                        &diagnostic);
  if (result != SPV_SUCCESS) {
    error = diagnostic && diagnostic->error ? diagnostic->error : "Invalid Vulkan shader.";
  }
  spvDiagnosticDestroy(diagnostic);
  spvContextDestroy(context);
  if (result != SPV_SUCCESS) return false;
  for (size_t i = 5; i < shader.words.size(); i += shader.words[i] >> 16) {
    if ((shader.words[i] & 0xffff) != spv::OpCapability) continue;
    switch (shader.words[i + 1]) {
      case spv::CapabilityMatrix:
      case spv::CapabilityShader:
      case spv::CapabilityImageQuery:
      case spv::CapabilityDerivativeControl:
        break;
      default:
        error = "Shader uses a Vulkan capability outside the mobile FX profile.";
        return false;
    }
  }
  return true;
}

}  // namespace

bool Compile(std::string_view source, std::string_view common_header, uint32_t width,
             uint32_t height, Effect& effect, std::string& error) {
  effect = {};
  error.clear();
  if (source.empty() || source.size() > kMaxSourceBytes ||
      source.find('\0') != std::string_view::npos || !width || !height) {
    error = "Invalid FX source or image dimensions.";
    return false;
  }

  reshadefx::preprocessor preprocessor;
  preprocessor.add_virtual_include("ReShade.fxh", std::string(common_header));
  preprocessor.add_macro_definition("__RESHADE__", "60703");
  preprocessor.add_macro_definition("__RENDERER__", "0x20000");
  preprocessor.add_macro_definition("BUFFER_WIDTH", std::to_string(width));
  preprocessor.add_macro_definition("BUFFER_HEIGHT", std::to_string(height));
  preprocessor.add_macro_definition("BUFFER_RCP_WIDTH", "(1.0 / BUFFER_WIDTH)");
  preprocessor.add_macro_definition("BUFFER_RCP_HEIGHT", "(1.0 / BUFFER_HEIGHT)");
  preprocessor.add_macro_definition("BUFFER_COLOR_BIT_DEPTH", "8");
  preprocessor.add_macro_definition("BUFFER_COLOR_SPACE", "1");
  if (!preprocessor.append_string(std::string(source), "filter.fx")) {
    error = preprocessor.errors();
    return false;
  }
  std::unique_ptr<reshadefx::codegen> backend(
      reshadefx::create_codegen_spirv(true, false, false, false, true));
  reshadefx::parser parser;
  if (!parser.parse(preprocessor.output(), backend.get())) {
    error = parser.errors();
    return false;
  }

  const auto& module = backend->module();
  if (module.techniques.size() != 1 || module.techniques.front().passes.size() != 1) {
    error = "Choose an FX file with one technique and one pass.";
    return false;
  }
  const auto& pass = module.techniques.front().passes.front();
  if (pass.vs_entry_point.empty() || pass.ps_entry_point.empty() ||
      !pass.cs_entry_point.empty() || pass.num_vertices != 3 ||
      pass.topology != reshadefx::primitive_topology::triangle_list ||
      pass.viewport_width || pass.viewport_height ||
      !pass.render_target_names[0].empty() || pass.blend_enable[0] ||
      pass.stencil_enable || pass.srgb_write_enable || pass.render_target_write_mask[0] != 0xf ||
      !pass.storage_bindings.empty() || pass.texture_bindings.size() != 1 ||
      pass.sampler_bindings.size() != 1) {
    error = "FX requires one full-screen color pass with no custom render targets or blending.";
    return false;
  }
  if (std::any_of(std::begin(pass.render_target_names), std::end(pass.render_target_names),
                  [](const auto& target) { return !target.empty(); })) {
    error = "Custom render targets are unavailable in this FX profile.";
    return false;
  }
  const auto& binding = pass.texture_bindings.front();
  const auto& sampler = module.samplers[binding.index];
  const auto texture = std::find_if(module.textures.begin(), module.textures.end(),
      [&sampler](const auto& item) { return item.unique_name == sampler.texture_name; });
  if (texture == module.textures.end() || texture->semantic != "COLOR" ||
      binding.entry_point_binding != 0 || pass.sampler_bindings.front().index != binding.index ||
      pass.sampler_bindings.front().entry_point_binding != 0 || sampler.srgb ||
      sampler.address_u != reshadefx::texture_address_mode::clamp ||
      sampler.address_v != reshadefx::texture_address_mode::clamp ||
      sampler.address_w != reshadefx::texture_address_mode::clamp || sampler.lod_bias != 0 ||
      sampler.type.base != reshadefx::type::t_sampler2d_float) {
    error = "FX requires one clamped 2D COLOR sampler without sRGB conversion.";
    return false;
  }
  switch (sampler.filter) {
    case reshadefx::filter_mode::min_mag_mip_point:
    case reshadefx::filter_mode::min_mag_point_mip_linear:
      effect.linear_sampler = false;
      break;
    case reshadefx::filter_mode::min_mag_linear_mip_point:
    case reshadefx::filter_mode::min_mag_mip_linear:
      break;
    default:
      error = "FX requires point or linear filtering.";
      return false;
  }

  if (module.total_uniform_size > kMaxUniformBytes) {
    error = "FX uses too many uniform values.";
    return false;
  }
  effect.uniform_size = module.total_uniform_size;
  for (const auto& uniform : module.uniforms) {
    if (!uniform.type.is_scalar() || uniform.size != 4 ||
        uniform.offset + 4 > effect.uniform_size || FindAnnotation(uniform, "source")) {
      error = "FX uniforms must be static scalar float, int or bool parameters.";
      return false;
    }
    Parameter parameter{};
    parameter.name = uniform.unique_name;
    if (parameter.name.size() > 64 ||
        parameter.name.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_") !=
            std::string::npos) {
      error = "FX uniform has an unsupported parameter name.";
      return false;
    }
    parameter.label = uniform.name;
    parameter.offset = uniform.offset;
    switch (uniform.type.base) {
      case reshadefx::type::t_float: parameter.type = ParameterType::kFloat; break;
      case reshadefx::type::t_int: parameter.type = ParameterType::kInt; break;
      case reshadefx::type::t_bool: parameter.type = ParameterType::kBool; break;
      default:
        error = "FX uniforms must be scalar float, int or bool parameters.";
        return false;
    }
    const auto* label = FindAnnotation(uniform, "ui_label");
    if (label && !label->value.string_data.empty()) parameter.label = label->value.string_data;
    parameter.initial = Number(uniform.type, uniform.initializer_value);
    const bool toggle = parameter.type == ParameterType::kBool;
    parameter.minimum = toggle ? 0 : AnnotationNumber(uniform, "ui_min", std::min(0.f, parameter.initial));
    parameter.maximum = toggle ? 1 : AnnotationNumber(uniform, "ui_max", std::max(2.f, parameter.initial));
    parameter.step = parameter.type == ParameterType::kFloat
        ? AnnotationNumber(uniform, "ui_step", 0.01f) : 1;
    if (!std::isfinite(parameter.initial) || !std::isfinite(parameter.minimum) ||
        !std::isfinite(parameter.maximum) || !std::isfinite(parameter.step) ||
        parameter.minimum >= parameter.maximum || parameter.step <= 0 ||
        parameter.minimum < -1000000.f || parameter.maximum > 1000000.f ||
        parameter.initial < parameter.minimum || parameter.initial > parameter.maximum) {
      error = "FX parameter has an invalid default or slider range: " + uniform.name;
      return false;
    }
    if (const auto* type = FindAnnotation(uniform, "ui_type");
        type && type->value.string_data == "hidden") {
      parameter.label.clear();
    }
    effect.parameters.push_back(std::move(parameter));
  }
  return Assemble(*backend, pass.vs_entry_point, effect.vertex, error) &&
         Assemble(*backend, pass.ps_entry_point, effect.fragment, error);
}

}  // namespace rex::ui::vulkan::postfx
