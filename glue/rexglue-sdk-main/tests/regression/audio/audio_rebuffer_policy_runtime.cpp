#include <cassert>
#include <cstdio>

#include <rex/audio/audio_rebuffer_policy.h>

int main() {
  using rex::audio::AudioRebufferPolicy;

  // 1. First underrun requires min_blocks (2 blocks ≈ 10.7 ms).
  {
    AudioRebufferPolicy policy(32);
    assert(!policy.rebuffering());
    assert(policy.target_blocks() == 2);
    assert(!policy.RecoverySilenceBlocks(1, 1));

    policy.OnUnderrun();
    assert(policy.rebuffering());
    assert(policy.target_blocks() == 2);
    assert(policy.RecoverySilenceBlocks(1, 1));   // 1 < 2 -> hold
    assert(!policy.RecoverySilenceBlocks(2, 1));  // 2 >= 2 -> release
    assert(!policy.rebuffering());
  }

  // 2. Repeated underruns adaptively scale target up to max_blocks (6 ≈ 32 ms),
  //    then sustained clean playback decays target back down to 2.
  {
    AudioRebufferPolicy::Config cfg{};
    cfg.clean_blocks_to_decay = 8;
    AudioRebufferPolicy policy(64, cfg);

    for (uint32_t expected = 2; expected <= 6; ++expected) {
      policy.OnUnderrun();
      assert(policy.target_blocks() == expected);
      assert(policy.RecoverySilenceBlocks(expected - 1, 1));
      assert(!policy.RecoverySilenceBlocks(expected, 1));
    }
    // Further underrun clamps at max_blocks (6).
    policy.OnUnderrun();
    assert(policy.target_blocks() == 6);
    assert(!policy.RecoverySilenceBlocks(6, 1));

    // Decay step by step back to 2.
    for (uint32_t expected = 5; expected >= 2; --expected) {
      for (int i = 0; i < 8; ++i) {
        policy.OnPlaybackBlocks(1);
      }
      assert(policy.target_blocks() == expected);
    }
    // One more clean window clears recent_underrun_ so next isolated underrun stays at 2.
    for (int i = 0; i < 8; ++i) {
      policy.OnPlaybackBlocks(1);
    }
    policy.OnUnderrun();
    assert(policy.target_blocks() == 2);
  }

  // 3. Safety valve releases sparse audio after max_wait_blocks.
  {
    AudioRebufferPolicy::Config cfg{};
    cfg.max_wait_blocks = 4;
    AudioRebufferPolicy policy(32, cfg);
    policy.OnUnderrun();
    assert(policy.RecoverySilenceBlocks(1, 1));
    assert(policy.RecoverySilenceBlocks(1, 1));
    assert(policy.RecoverySilenceBlocks(1, 1));
    assert(!policy.RecoverySilenceBlocks(1, 1));  // waited_blocks == 4 -> release
    assert(!policy.rebuffering());
  }

  // A large callback cannot turn short recovery into a full silent burst.
  {
    AudioRebufferPolicy policy(32);
    policy.OnUnderrun();
    assert(policy.RecoverySilenceBlocks(1, 32) == 5);
    assert(policy.RecoverySilenceBlocks(1, 27) == 0);
    policy.OnUnderrun(32);
    assert(policy.RecoverySilenceBlocks(1, 32) == 0);
  }

  // 4. Small queue clamping prevents deadlock.
  {
    AudioRebufferPolicy tiny(4);
    assert(tiny.min_blocks() == 2);
    assert(tiny.max_blocks() == 2);
    AudioRebufferPolicy single(1);
    assert(single.min_blocks() == 1);
    assert(single.max_blocks() == 1);
  }

  // 5. Reset restores initial state.
  {
    AudioRebufferPolicy policy(32);
    policy.OnUnderrun();
    policy.RecoverySilenceBlocks(2, 1);
    policy.OnUnderrun();
    assert(policy.target_blocks() == 3);
    policy.Reset();
    assert(!policy.rebuffering());
    assert(policy.target_blocks() == 2);
  }

  std::puts("PASS adaptive audio rebuffer policy ramp, decay, safety valve, clamping and reset");
  return 0;
}
