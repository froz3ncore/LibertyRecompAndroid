#pragma once

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdint>
#include <filesystem>
#include <fstream>
#include <span>
#include <string>
#include <vector>

#include <xxhash.h>

#include "native_pipeline_compiler.h"

namespace rex::graphics::gta4_native {

// One entry per slot. A collision costs a miss, never a lookup of another
// texture's bytes. The source digest covers the exact aligned base-level span.
class DecodedBlockCache {
 public:
  static constexpr size_t kMaxBytes = 1024 * 1024;
  static constexpr size_t kSlots = 256;
  struct Key {
    uint64_t source, layout;
  };
  explicit DecodedBlockCache(std::filesystem::path directory) : directory_(std::move(directory)) {}
  static Key Identify(std::span<const uint8_t> source, const std::array<uint32_t, 10>& layout) {
    return {XXH3_64bits(source.data(), source.size()), XXH3_64bits(layout.data(), sizeof(layout))};
  }

  bool Load(Key key, std::span<uint8_t> bytes) {
    if (bytes.empty() || bytes.size() > kMaxBytes) return false;
    ++requests;
    std::ifstream file(Path(key), std::ios::binary | std::ios::ate);
    Header h{};
    if (!file || file.tellg() != std::streamoff(sizeof(h) + bytes.size())) return false;
    file.seekg(0);
    if (!file.read(reinterpret_cast<char*>(&h), sizeof(h)) || h.version != kVersion ||
        h.key.source != key.source || h.key.layout != key.layout) return false;
    if (!file.read(reinterpret_cast<char*>(bytes.data()), bytes.size()) ||
        XXH3_64bits(bytes.data(), bytes.size()) != h.checksum) {
      std::fill(bytes.begin(), bytes.end(), 0);
      return false;
    }
    ++hits;
    return true;
  }

  void Store(Key key, std::span<const uint8_t> bytes) {
    if (bytes.empty() || bytes.size() > kMaxBytes) return;
    writer_.TakeCompleted();
    const auto slot = Slot(key);
    if (writer_.Contains(slot)) return;
    writer_.Enqueue(slot, [this, key, data = std::vector<uint8_t>(bytes.begin(), bytes.end())] {
      std::error_code ec;
      std::filesystem::create_directories(directory_, ec);
      if (ec) return false;
      const auto dest = Path(key);
      const auto temp = directory_ / "pending.tmp";
      const Header header{kVersion, key, XXH3_64bits(data.data(), data.size())};
      std::ofstream file(temp, std::ios::binary | std::ios::trunc);
      if (!file.write(reinterpret_cast<const char*>(&header), sizeof(header)) ||
          !file.write(reinterpret_cast<const char*>(data.data()), data.size())) return false;
      file.close();
      if (!file) return false;
      std::filesystem::rename(temp, dest, ec);
      if (!ec) ++writes;
      return !ec;
    });
  }

  void WaitUntilIdle() { writer_.WaitUntilIdle(); }
  std::atomic<uint64_t> requests{0}, hits{0}, writes{0};

 private:
  // Bump when the CPU conversion or output format changes.
  static constexpr uint64_t kVersion = 0x4c52444300000001ull;
  struct Header {
    uint64_t version;
    Key key;
    uint64_t checksum;
  };
  static size_t Slot(Key key) { return (key.source ^ key.layout) % kSlots; }
  std::filesystem::path Path(Key key) const {
    return directory_ / (std::to_string(Slot(key)) + ".bin");
  }
  const std::filesystem::path directory_;
  // Bounds outstanding copies to four subresources. Join before directory_
  // or the counters are destroyed. Unstarted writes may be dropped on exit.
  NativePipelineCompiler<size_t, bool, std::hash<size_t>> writer_{4};
};

}  // namespace rex::graphics::gta4_native
