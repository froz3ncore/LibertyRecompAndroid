#define XXH_INLINE_ALL
#include "../../../src/graphics/gta4_native/decoded_block_cache.h"
#include <cassert>
#include <chrono>
#include <iostream>

int main() {
  using Cache = rex::graphics::gta4_native::DecodedBlockCache;
  namespace fs = std::filesystem;
  const auto path = fs::temp_directory_path() /
      ("lr-block-test-" + std::to_string(std::chrono::steady_clock::now().time_since_epoch().count()));
  assert(fs::create_directory(path));
  std::vector<uint8_t> src(65536, 23), dst(262144, 49), read(dst.size());
  const auto key = Cache::Identify(src, {1, 2, 3});
  {
    Cache cache(path);
    assert(!cache.Load(key, read));
    cache.Store(key, dst);
    cache.WaitUntilIdle();
    assert(cache.writes == 1);
  }
  {
    Cache cache(path);
    assert(cache.Load(key, read) && read == dst);
    assert(!cache.Load({key.source ^ 256, key.layout}, read));
    assert(!cache.Load(Cache::Identify(src, {1, 2, 4}), read));
    src.back() ^= 1;
    assert(!cache.Load(Cache::Identify(src, {1, 2, 3}), read));
    assert(!cache.Load(key, std::span(read).first(1024)));
    const auto file = fs::directory_iterator(path)->path();
    std::fstream bad(file, std::ios::in | std::ios::out | std::ios::binary);
    bad.seekp(-1, std::ios::end);
    bad.put(0);
    bad.close();
    assert(!cache.Load(key, read) && std::all_of(read.begin(), read.end(), [](auto x) {return x == 0;}));
    fs::resize_file(file, 21);
    assert(!cache.Load(key, read));
    cache.Store(key, std::vector<uint8_t>(Cache::kMaxBytes + 1));
    cache.WaitUntilIdle();
    assert(!cache.writes);
    fs::remove(file);
  }
  fs::remove(path);
  std::cout << "PASS disk round trip, collisions, source, layout, corruption, truncation and size limits\n";
}
