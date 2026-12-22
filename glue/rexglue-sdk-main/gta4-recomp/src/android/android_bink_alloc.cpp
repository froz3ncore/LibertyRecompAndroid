#include <android/log.h>

#include <array>
#include <cstdint>
#include <optional>

#include <rex/runtime.h>
#include <rex/system/xmemory.h>

#include "gta4_init.h"

namespace {

constexpr char kLogTag[] = "LibertyBink";
constexpr uint32_t kMovieBatchReturn = 0x82A797F0;
constexpr uint32_t kBinkCallbacks = 0x83192688;
constexpr uint32_t kRetailAlloc = 0x824E2D60;
constexpr uint32_t kRetailFree = 0x824E2E88;
constexpr uint32_t kBuddyLargestBlock = 0x82847E58;
constexpr uint32_t kStreamingManager = 0x82A9AA7C;
constexpr uint32_t kPhysicalAllocatorTlsOffset = 1680;
constexpr uint32_t kBinkPadding = 64;
constexpr uint32_t kRetailPadding = 16;
constexpr uint8_t kRetailCallbackKind = 3;
constexpr uint8_t kSystemHeapKind = 0xFE;
constexpr uint32_t kSystemHeapMagic = 0x42494B41;  // BIKA

struct MovieOpen {
  std::array<char, 160> path{};
  bool tried_system_heap = false;
};

thread_local MovieOpen* current_movie = nullptr;

class MovieScope {
 public:
  explicit MovieScope(MovieOpen& movie) : previous_(current_movie) { current_movie = &movie; }
  ~MovieScope() { current_movie = previous_; }

 private:
  MovieOpen* previous_;
};

bool GuestReadable(rex::memory::Memory& memory, uint32_t address, uint32_t size) {
  if (address == 0 || uint64_t{address} + size > uint64_t{UINT32_MAX} + 1) return false;
  auto* heap = memory.LookupHeap(address);
  const uint32_t last = address + size - 1;
  if (!heap || heap != memory.LookupHeap(last)) return false;
  using Access = rex::memory::PageAccess;
  const auto access = heap->QueryRangeAccess(address, last);
  return access == Access::kReadOnly || access == Access::kReadWrite ||
         access == Access::kExecuteReadOnly || access == Access::kExecuteReadWrite;
}

// Use a copy of the PPC registers, as the original callback may have live
// arguments in its caller. These virtual methods use that caller's guest TLS.
uint32_t HeapCall(PPCContext ctx, uint8_t* base, uint32_t target, uint32_t caller,
                  uint32_t heap, uint32_t arg = 0) {
  ctx.lr = caller;
  ctx.r3.u64 = heap;
  ctx.r4.u64 = arg;
  ctx.r5.u64 = 16;
  ctx.r6.u64 = 1;
  REX_CALL_INDIRECT_FUNC(target);
  return ctx.r3.u32;
}

struct BuddyHeap {
  uint32_t object;
  uint32_t allocate;
  uint32_t largest;
};

std::optional<BuddyHeap> GetRetailHeap(const PPCContext& ctx, uint8_t* base,
                                      rex::memory::Memory& memory) {
  if (!GuestReadable(memory, ctx.r13.u32, 4)) return {};
  const uint32_t tls = REX_LOAD_U32(ctx.r13.u32);
  if (!GuestReadable(memory, tls, kPhysicalAllocatorTlsOffset + 4)) return {};
  const uint32_t allocator = REX_LOAD_U32(tls + kPhysicalAllocatorTlsOffset);
  if (!GuestReadable(memory, allocator, 4)) return {};
  const uint32_t methods = REX_LOAD_U32(allocator);
  if (!GuestReadable(memory, methods, 20)) return {};
  const uint32_t select = REX_LOAD_U32(methods + 16);
  if (!select) return {};
  const uint32_t heap = HeapCall(ctx, base, select, 0x824E2D94, allocator, 1);
  if (!GuestReadable(memory, heap, 4)) return {};
  const uint32_t heap_methods = REX_LOAD_U32(heap);
  if (!GuestReadable(memory, heap_methods, 40)) return {};
  const uint32_t largest = REX_LOAD_U32(heap_methods + 36);
  const uint32_t allocate = REX_LOAD_U32(heap_methods + 8);
  if (largest != kBuddyLargestBlock || !allocate) return {};
  return BuddyHeap{heap, allocate, HeapCall(ctx, base, largest, 0x824E2DAC, heap)};
}

rex::memory::Memory* GetMemory() {
  auto* runtime = rex::Runtime::instance();
  return runtime ? runtime->memory() : nullptr;
}

}  // namespace

extern "C" void sub_827BB2E8(PPCContext& ctx, uint8_t* base) {
  MovieOpen movie;
  auto* memory = GetMemory();
  const uint32_t player = ctx.r3.u32;
  if (memory) {
    const uint32_t path = ctx.r4.u32;
    for (size_t index = 0; index + 1 < movie.path.size(); ++index) {
      if (uint64_t{path} + index > UINT32_MAX ||
          !GuestReadable(*memory, path + uint32_t(index), 1)) break;
      const uint8_t c = REX_LOAD_U8(path + uint32_t(index));
      if (c < 32 || c >= 127) break;
      movie.path[index] = char(c);
    }
  }
  MovieScope scope(movie);
  __imp__sub_827BB2E8(ctx, base);
  if (movie.tried_system_heap && memory) {
    const uint32_t decoder = GuestReadable(*memory, player, 4) ? REX_LOAD_U32(player) : 0;
    __android_log_print(ANDROID_LOG_WARN, kLogTag, "movie-open path=%s decoder=%08x",
                        movie.path.data(), decoder);
  }
}

extern "C" void sub_82812260(PPCContext& ctx, uint8_t* base) {
  if (!current_movie || ctx.lr != kMovieBatchReturn ||
      REX_LOAD_U32(kBinkCallbacks) != kRetailAlloc ||
      REX_LOAD_U32(kBinkCallbacks + 4) != kRetailFree) {
    __imp__sub_82812260(ctx, base);
    return;
  }

  const uint32_t decoder_bytes = ctx.r3.u32;
  if (!decoder_bytes || decoder_bytes > UINT32_MAX - kBinkPadding - kRetailPadding) {
    ctx.r3.u64 = 0;
    return;
  }
  auto* memory = GetMemory();
  const auto heap = memory ? GetRetailHeap(ctx, base, *memory) : std::nullopt;
  if (!heap) {
    __imp__sub_82812260(ctx, base);
    return;
  }

  const uint32_t request = decoder_bytes + kBinkPadding;
  const uint32_t required = request + kRetailPadding;
  // The retail retry checks the streaming budgets, then tests this same buddy
  // heap again. Spare aggregate budget cannot coalesce a contiguous block.
  // Try the original allocation method once when a suitable block exists.
  if (heap->largest >= required) {
    const uint32_t raw = HeapCall(ctx, base, heap->allocate, 0x824E2E80, heap->object, request);
    if (raw && raw != UINT32_MAX) {
      const uint32_t offset = kBinkPadding - (raw & 31);
      const uint32_t result = raw + offset;
      REX_STORE_U8(result - 1, offset);
      REX_STORE_U8(result - 2, kRetailCallbackKind);
      REX_STORE_U32(result - 12, kRetailFree);
      ctx.r3.u64 = result;
      return;
    }
  }

  current_movie->tried_system_heap = true;
  const uint32_t raw =
      memory->SystemHeapAlloc(request, kBinkPadding, rex::memory::kSystemHeapPhysical);
  __android_log_print(ANDROID_LOG_WARN, kLogTag,
                      "movie-alloc path=%s decoder=%u callback=%u required=%u "
                      "largest=%u heap=%08x physical-streaming-used=%u "
                      "physical-streaming-budget=%u system=%08x",
                      current_movie->path.data(), decoder_bytes, request, required, heap->largest,
                      heap->object, REX_LOAD_U32(kStreamingManager + 48),
                      REX_LOAD_U32(kStreamingManager + 44), raw);
  ctx.r3.u64 = raw ? raw + kBinkPadding : 0;
  if (raw) {
    REX_STORE_U8(ctx.r3.u32 - 1, kBinkPadding);
    REX_STORE_U8(ctx.r3.u32 - 2, kSystemHeapKind);
    REX_STORE_U32(ctx.r3.u32 - 8, kSystemHeapMagic);
  }
}

extern "C" void sub_82812328(PPCContext& ctx, uint8_t* base) {
  const uint32_t address = ctx.r3.u32;
  if (address >= kBinkPadding && (address % kBinkPadding) == 0 &&
      REX_LOAD_U8(address - 2) == kSystemHeapKind &&
      REX_LOAD_U32(address - 8) == kSystemHeapMagic) {
    if (auto* memory = GetMemory()) {
      REX_STORE_U32(address - 8, 0);
      const uint32_t raw = address - kBinkPadding;
      uint32_t released = 0;
      if (auto* heap = memory->LookupHeap(raw); heap && heap->Release(raw, &released)) {
        __android_log_print(ANDROID_LOG_INFO, kLogTag, "movie-free system=%08x bytes=%u", raw,
                            released);
      } else {
        __android_log_print(ANDROID_LOG_ERROR, kLogTag, "movie-free failed system=%08x", raw);
      }
    }
    return;
  }
  __imp__sub_82812328(ctx, base);
}
