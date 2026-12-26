#include "postfx_compiler.h"

#include <algorithm>
#include <array>
#include <bit>
#include <chrono>
#include <future>
#include <unordered_map>

namespace rex::ui::vulkan {
namespace {

std::string ReadFxFile(const std::filesystem::path& path, size_t limit) {
  std::ifstream file(path, std::ios::binary | std::ios::ate);
  if (!file) return {};
  const auto size = file.tellg();
  if (size <= 0 || uint64_t(size) > limit) return {};
  std::string text(size_t(size), '\0');
  file.seekg(0);
  if (!file.read(text.data(), size)) return {};
  return text;
}

bool ValidFxId(std::string_view id) {
  return id == "grade" || (id.size() == 32 &&
      id.find_first_not_of("0123456789abcdef") == std::string_view::npos);
}

struct FxKey {
  std::string id;
  uint32_t width = 0, height = 0;
  bool operator==(const FxKey&) const = default;
};

struct LoadedFx {
  FxKey key;
  postfx::Effect effect;
  std::string error;
};

}  // namespace

struct VulkanPresenter::PostFx {
  explicit PostFx(VulkanPresenter& owner) : owner(owner) {
    if (const char* path = std::getenv("LIBERTY_POSTFX_DIR")) root = path;
  }

  ~PostFx() {
    const auto* gpu = owner.vulkan_device_;
    const auto& fn = gpu->functions();
    const auto device = gpu->device();
    util::DestroyAndNullHandle(fn.vkDestroyFramebuffer, device, framebuffer);
    util::DestroyAndNullHandle(fn.vkDestroyPipeline, device, pipeline);
    util::DestroyAndNullHandle(fn.vkDestroyDescriptorPool, device, descriptors);
    util::DestroyAndNullHandle(fn.vkDestroyPipelineLayout, device, layout);
    util::DestroyAndNullHandle(fn.vkDestroyDescriptorSetLayout, device, input_layout);
    for (auto& sampler : samplers) util::DestroyAndNullHandle(fn.vkDestroySampler, device, sampler);
  }

  void PollSettings() {
    auto now = std::chrono::steady_clock::now();
    if (now < next_settings_poll) return;
    next_settings_poll = now + std::chrono::milliseconds(80);
    const auto path = root / "settings.conf";
    std::error_code error;
    const auto changed = std::filesystem::last_write_time(path, error);
    if (initialized_settings && changed == settings_time) return;
    initialized_settings = true;
    settings_time = changed;
    settings.clear();
    const std::string content = ReadFxFile(path, 128 * 1024);
    size_t start = 0;
    while (start < content.size()) {
      size_t end = content.find('\n', start);
      if (end == std::string::npos) end = content.size();
      std::string_view line(content.data() + start, end - start);
      const size_t equal = line.find('=');
      if (equal != std::string_view::npos) {
        settings.insert_or_assign(std::string(line.substr(0, equal)), line.substr(equal + 1));
      }
      start = end + 1;
    }
  }

  bool EnsureObjects() {
    if (objects_attempted) return objects_ready;
    objects_attempted = true;
    const auto* gpu = owner.vulkan_device_;
    const auto& fn = gpu->functions();
    const auto device = gpu->device();
    VkDescriptorSetLayoutBinding binding{0, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, 1,
                                        kStages, nullptr};
    VkDescriptorSetLayoutCreateInfo dsl{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_LAYOUT_CREATE_INFO};
    dsl.bindingCount = 1;
    dsl.pBindings = &binding;
    if (fn.vkCreateDescriptorSetLayout(device, &dsl, nullptr, &input_layout) != VK_SUCCESS) {
      return false;
    }
    VkPushConstantRange push{kStages, 0, postfx::kMaxUniformBytes};
    VkPipelineLayoutCreateInfo pl{VK_STRUCTURE_TYPE_PIPELINE_LAYOUT_CREATE_INFO};
    pl.setLayoutCount = 1;
    pl.pSetLayouts = &input_layout;
    pl.pushConstantRangeCount = 1;
    pl.pPushConstantRanges = &push;
    if (fn.vkCreatePipelineLayout(device, &pl, nullptr, &layout) != VK_SUCCESS) return false;
    VkDescriptorPoolSize size{VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER, uint32_t(input_sets.size())};
    VkDescriptorPoolCreateInfo pool{VK_STRUCTURE_TYPE_DESCRIPTOR_POOL_CREATE_INFO};
    pool.maxSets = uint32_t(input_sets.size());
    pool.poolSizeCount = 1;
    pool.pPoolSizes = &size;
    if (fn.vkCreateDescriptorPool(device, &pool, nullptr, &descriptors) != VK_SUCCESS) return false;
    std::array<VkDescriptorSetLayout, PaintContext::kSubmissionCount> layouts;
    layouts.fill(input_layout);
    VkDescriptorSetAllocateInfo allocate{VK_STRUCTURE_TYPE_DESCRIPTOR_SET_ALLOCATE_INFO};
    allocate.descriptorPool = descriptors;
    allocate.descriptorSetCount = uint32_t(layouts.size());
    allocate.pSetLayouts = layouts.data();
    if (fn.vkAllocateDescriptorSets(device, &allocate, input_sets.data()) != VK_SUCCESS) return false;
    for (size_t i = 0; i < samplers.size(); ++i) {
      VkSamplerCreateInfo info{VK_STRUCTURE_TYPE_SAMPLER_CREATE_INFO};
      info.magFilter = info.minFilter = i ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
      info.mipmapMode = VK_SAMPLER_MIPMAP_MODE_NEAREST;
      info.addressModeU = info.addressModeV = info.addressModeW = VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
      if (fn.vkCreateSampler(device, &info, nullptr, &samplers[i]) != VK_SUCCESS) return false;
    }
    return objects_ready = true;
  }

  bool Idle(uint64_t submission) {
    return last_submission == 0 || last_submission == submission ||
           owner.paint_context_.submission_tracker.AwaitSubmissionCompletion(last_submission);
  }

  bool Prepare(const FxKey& key, uint64_t submission) {
    if (key == active.key) return pipeline != VK_NULL_HANDLE;
    if (pending.valid()) {
      if (pending.wait_for(std::chrono::seconds(0)) != std::future_status::ready) return false;
      LoadedFx result = pending.get();
      if (result.key == key && Idle(submission)) {
        active = std::move(result);
        const auto* gpu = owner.vulkan_device_;
        const auto& fn = gpu->functions();
        const auto device = gpu->device();
        util::DestroyAndNullHandle(fn.vkDestroyPipeline, device, pipeline);
        if (!active.error.empty()) {
          REXLOG_WARN("Post FX: {}: {}", key.id, active.error);
          return false;
        }
        if (!EnsureObjects()) {
          REXLOG_WARN("Post FX: could not initialize Vulkan resources");
          return false;
        }
        const auto& vs = active.effect.vertex;
        const auto& ps = active.effect.fragment;
        VkPipelineShaderStageCreateInfo stages[2]{
            {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO},
            {VK_STRUCTURE_TYPE_PIPELINE_SHADER_STAGE_CREATE_INFO},
        };
        stages[0].stage = VK_SHADER_STAGE_VERTEX_BIT;
        stages[0].module = util::CreateShaderModule(gpu, vs.words.data(),
                                                   vs.words.size() * sizeof(uint32_t));
        stages[0].pName = vs.entry.c_str();
        stages[1].stage = VK_SHADER_STAGE_FRAGMENT_BIT;
        stages[1].module = util::CreateShaderModule(gpu, ps.words.data(),
                                                   ps.words.size() * sizeof(uint32_t));
        stages[1].pName = ps.entry.c_str();
        if (stages[0].module && stages[1].module) {
          pipeline = owner.CreateGuestOutputPipeline(owner.guest_output_intermediate_render_pass_,
              layout, stages, VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
        }
        for (auto& stage : stages) util::DestroyAndNullHandle(fn.vkDestroyShaderModule, device,
                                                               stage.module);
        if (!pipeline) REXLOG_WARN("Post FX: could not create pipeline for {}", key.id);
        else REXLOG_INFO("Post FX: loaded {} at {}x{}", key.id, key.width, key.height);
        return pipeline != VK_NULL_HANDLE;
      }
    }
    pending = std::async(std::launch::async, [directory = root, key] {
      LoadedFx result;
      result.key = key;
      try {
        const auto source = ReadFxFile(directory / (key.id + ".fx"), postfx::kMaxSourceBytes);
        const auto header = ReadFxFile(directory / "ReShade.fxh", postfx::kMaxSourceBytes);
        if (!postfx::Compile(source, header, key.width, key.height, result.effect, result.error) &&
            result.error.empty()) result.error = "FX compilation failed.";
      } catch (const std::exception& error) {
        result.error = error.what();
      }
      return result;
    });
    return false;
  }

  bool EnsureTarget(VkExtent2D extent, uint64_t submission) {
    if (output && output->extent().width == extent.width && output->extent().height == extent.height) {
      return true;
    }
    if (!Idle(submission)) return false;
    const auto* gpu = owner.vulkan_device_;
    const auto& fn = gpu->functions();
    const auto device = gpu->device();
    auto replacement = GuestOutputImage::Create(gpu, extent.width, extent.height);
    if (!replacement) return false;
    const VkImageView view = replacement->view();
    VkFramebufferCreateInfo info{VK_STRUCTURE_TYPE_FRAMEBUFFER_CREATE_INFO};
    info.renderPass = owner.guest_output_intermediate_render_pass_;
    info.attachmentCount = 1;
    info.pAttachments = &view;
    info.width = extent.width;
    info.height = extent.height;
    info.layers = 1;
    VkFramebuffer new_framebuffer = VK_NULL_HANDLE;
    if (fn.vkCreateFramebuffer(device, &info, nullptr, &new_framebuffer) != VK_SUCCESS) return false;
    util::DestroyAndNullHandle(fn.vkDestroyFramebuffer, device, framebuffer);
    framebuffer = new_framebuffer;
    output = std::move(replacement);
    VkDescriptorImageInfo image{VK_NULL_HANDLE, view, VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    write.dstSet = owner.paint_context_.guest_output_descriptor_sets[PaintContext::kGuestOutputDescriptorSetPostFx];
    write.descriptorCount = 1;
    write.descriptorType = VK_DESCRIPTOR_TYPE_SAMPLED_IMAGE;
    write.pImageInfo = &image;
    fn.vkUpdateDescriptorSets(device, 1, &write, 0, nullptr);
    return true;
  }

  bool Record(VkCommandBuffer command, const GuestOutputImage& source, uint64_t submission) {
    if (root.empty()) return false;
    PollSettings();
    const auto enabled = settings.find("enabled");
    const auto selected = settings.find("effect");
    if (enabled == settings.end() || enabled->second != "1" ||
        selected == settings.end() || !ValidFxId(selected->second)) return false;
    const auto extent = source.extent();
    const FxKey key{selected->second, extent.width, extent.height};
    if (!Prepare(key, submission) || !EnsureTarget(extent, submission)) return false;
    const auto* gpu = owner.vulkan_device_;
    const auto& fn = gpu->functions();
    const auto set = input_sets[submission % input_sets.size()];
    VkDescriptorImageInfo image{samplers[active.effect.linear_sampler], source.view(),
                                VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL};
    VkWriteDescriptorSet write{VK_STRUCTURE_TYPE_WRITE_DESCRIPTOR_SET};
    write.dstSet = set;
    write.descriptorCount = 1;
    write.descriptorType = VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER;
    write.pImageInfo = &image;
    fn.vkUpdateDescriptorSets(gpu->device(), 1, &write, 0, nullptr);

    std::array<uint32_t, postfx::kMaxUniformBytes / sizeof(uint32_t)> uniforms{};
    for (const auto& parameter : active.effect.parameters) {
      float value = parameter.initial;
      if (const auto it = settings.find(key.id + "." + parameter.name); it != settings.end()) {
        char* end = nullptr;
        const float candidate = std::strtof(it->second.c_str(), &end);
        if (end != it->second.c_str() && !*end && std::isfinite(candidate)) {
          value = std::clamp(candidate, parameter.minimum, parameter.maximum);
        }
      }
      uint32_t& word = uniforms[parameter.offset / sizeof(uint32_t)];
      switch (parameter.type) {
        case postfx::ParameterType::kFloat: word = std::bit_cast<uint32_t>(value); break;
        case postfx::ParameterType::kInt: word = uint32_t(int32_t(std::round(value))); break;
        case postfx::ParameterType::kBool: word = value >= 0.5f; break;
      }
    }
    const VkRect2D rect{{0, 0}, extent};
    const VkViewport viewport{0, 0, float(extent.width), float(extent.height), 0, 1};
    VkRenderPassBeginInfo begin{VK_STRUCTURE_TYPE_RENDER_PASS_BEGIN_INFO};
    begin.renderPass = owner.guest_output_intermediate_render_pass_;
    begin.framebuffer = framebuffer;
    begin.renderArea = rect;
    fn.vkCmdBeginRenderPass(command, &begin, VK_SUBPASS_CONTENTS_INLINE);
    fn.vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
    fn.vkCmdBindDescriptorSets(command, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, 1, &set, 0, nullptr);
    fn.vkCmdSetViewport(command, 0, 1, &viewport);
    fn.vkCmdSetScissor(command, 0, 1, &rect);
    if (active.effect.uniform_size) {
      fn.vkCmdPushConstants(command, layout, kStages, 0, active.effect.uniform_size, uniforms.data());
    }
    fn.vkCmdDraw(command, 3, 1, 0, 0);
    fn.vkCmdEndRenderPass(command);
    last_submission = submission;
    return true;
  }

  static constexpr VkShaderStageFlags kStages = VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT;
  VulkanPresenter& owner;
  std::filesystem::path root;
  std::unordered_map<std::string, std::string> settings;
  std::chrono::steady_clock::time_point next_settings_poll{};
  std::filesystem::file_time_type settings_time{};
  bool initialized_settings = false;
  bool objects_attempted = false;
  bool objects_ready = false;
  std::future<LoadedFx> pending;
  LoadedFx active;
  uint64_t last_submission = 0;
  VkPipeline pipeline = VK_NULL_HANDLE;
  VkPipelineLayout layout = VK_NULL_HANDLE;
  VkDescriptorSetLayout input_layout = VK_NULL_HANDLE;
  VkDescriptorPool descriptors = VK_NULL_HANDLE;
  std::array<VkDescriptorSet, PaintContext::kSubmissionCount> input_sets{};
  std::array<VkSampler, 2> samplers{};
  std::unique_ptr<GuestOutputImage> output;
  VkFramebuffer framebuffer = VK_NULL_HANDLE;
};

}  // namespace rex::ui::vulkan
