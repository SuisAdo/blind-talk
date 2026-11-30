package dev.blindtalk;

import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

/**
 * 续租异常自隔离边界的纯单元测试，不依赖数据库或外部服务。
 * 验证下一次心跳到达前是否已无法证明租约仍有效。
 */
class LeaseFencingTest {
  @Test
  void fencesWhenNextHeartbeatCannotBeatLeaseExpiry() {
    long interval = 10_000L;
    long leaseUntil = 100_000L;
    assertThat(Worker.mustFence(89_999L, leaseUntil, interval)).isFalse();
    assertThat(Worker.mustFence(90_000L, leaseUntil, interval)).isTrue();
    assertThat(Worker.mustFence(95_000L, leaseUntil, interval)).isTrue();
    assertThat(Worker.mustFence(100_000L, leaseUntil, interval)).isTrue();
    assertThat(Worker.mustFence(105_000L, leaseUntil, interval)).isTrue();
  }
}
