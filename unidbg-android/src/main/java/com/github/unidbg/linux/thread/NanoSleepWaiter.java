package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.signal.SignalTask;
import com.github.unidbg.unix.UnixEmulator;
import com.github.unidbg.unix.struct.TimeSpec;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public class NanoSleepWaiter extends AndroidWaiter {

    private final Emulator<?> emulator;
    private final Pointer rem;
    private final WaitDeadline deadline;
    private final boolean wideTime;

    public NanoSleepWaiter(Emulator<?> emulator, Pointer rem, TimeSpec timeSpec) {
        this(emulator, rem, emulator.is64Bit(), new WaitDeadline(emulator, WaitDeadline.durationNanos(timeSpec.getTvSec(), timeSpec.getTvNsec())));
    }

    private NanoSleepWaiter(Emulator<?> emulator, Pointer rem, boolean wideTime, WaitDeadline deadline) {
        this.emulator = emulator;
        this.rem = rem;
        this.wideTime = wideTime;
        this.deadline = deadline;
    }

    private boolean onSignal, completed;
    private long remainingOnSignal;

    @Override
    public void onSignal(SignalTask task) {
        if (completed || onSignal) {
            return;
        }
        onSignal = true;
        remainingOnSignal = deadline.remainingNanos();
    }

    @Override
    public void onContinueRun(Emulator<?> emulator) {
        if (completed) {
            return;
        }
        int result = 0;
        if (onSignal && remainingOnSignal > 0) {
            result = -UnixEmulator.EINTR;
            if (rem != null) {
                // 把剩余时间写回 rem 参数，与内核 nanosleep 语义一致。
                long seconds = remainingOnSignal / 1000000000L, nanos = remainingOnSignal % 1000000000L;
                if (wideTime) {
                    rem.setLong(0, seconds);
                    rem.setLong(8, nanos);
                } else {
                    rem.setInt(0, (int) seconds);
                    rem.setInt(4, (int) nanos);
                }
            }
        }
        emulator.getBackend().reg_write(emulator.is32Bit() ? ArmConst.UC_ARM_REG_R0 : Arm64Const.UC_ARM64_REG_X0, result);
        completed = true;
    }

    @Override
    public boolean canDispatch() {
        return completed || onSignal || deadline.expired();
    }

    public long getRemainingNanos() {
        return deadline.remainingNanos();
    }

    @Override
    public boolean canYieldWhenIdle() {
        return true;
    }

    @Override
    public long idleWaitNanos() {
        return deadline.idleWaitNanos();
    }

}
