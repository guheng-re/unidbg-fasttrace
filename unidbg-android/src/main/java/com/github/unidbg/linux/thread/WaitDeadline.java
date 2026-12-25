package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.env.TraceEnvironmentConfig;

import java.util.function.LongSupplier;

/** 相对期限按宿主时钟恢复剩余时长；配置了虚拟单调时钟时保留虚拟坐标，不偷偷改时钟域。 */
final class WaitDeadline {

    private final boolean timed, virtual, absolute;
    private final LongSupplier clock;
    private long deadline;

    WaitDeadline(Emulator<?> emulator, Long durationNanos) {
        this(durationNanos, false, configuredMonotonic(emulator) != null, () -> {
            Long value = configuredMonotonic(emulator);
            return value == null ? System.nanoTime() : value;
        });
    }

    private WaitDeadline(Long value, boolean absolute, boolean virtual, LongSupplier clock) {
        if (value != null && value < 0) {
            throw new IllegalArgumentException("等待时间不能为负数");
        }
        timed = value != null;
        this.absolute = absolute;
        this.virtual = virtual;
        this.clock = clock;
        if (timed) {
            deadline = absolute ? value : after(now(), value);
        }
    }

    private static Long configuredMonotonic(Emulator<?> emulator) {
        TraceEnvironmentConfig config = emulator == null ? null : TraceEnvironmentConfig.get(emulator);
        return config == null ? null : config.getMonotonicNanos();
    }

    static long durationNanos(long seconds, long nanos) {
        if (seconds < 0 || nanos < 0 || nanos >= 1000000000L) {
            throw new IllegalArgumentException("无效等待时间");
        }
        return seconds > (Long.MAX_VALUE - nanos) / 1000000000L ? Long.MAX_VALUE : seconds * 1000000000L + nanos;
    }

    private long now() {
        return clock.getAsLong();
    }

    private static long after(long now, long duration) {
        return now > Long.MAX_VALUE - duration ? Long.MAX_VALUE : now + duration;
    }

    long remainingNanos() {
        if (!timed) {
            return -1;
        }
        long now = now();
        if (now >= deadline) {
            return 0;
        }
        long remaining = deadline - now;
        return remaining < 0 ? Long.MAX_VALUE : remaining;
    }

    boolean expired() {
        return timed && remainingNanos() == 0;
    }

    long idleWaitNanos() {
        if (!timed || virtual) {
            return Long.MAX_VALUE;
        }
        long remaining = remainingNanos();
        // 绝对墙上时钟可跳变，定期重查，不把一次宿主休眠误当不可变倒计时。
        return absolute ? Math.min(remaining, 100000000L) : remaining;
    }

}
