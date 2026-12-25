package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.linux.AndroidSyscallHandler;
import com.github.unidbg.unix.struct.TimeSpec;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public class FutexNanoSleepWaiter extends FutexWaiter {

    private final WaitDeadline deadline;

    public FutexNanoSleepWaiter(Pointer uaddr, int val, TimeSpec timeSpec) {
        this(null, uaddr, val, timeSpec);
    }

    public FutexNanoSleepWaiter(Emulator<?> emulator, Pointer uaddr, int val, TimeSpec timeSpec) {
        super(uaddr, val);
        deadline = new WaitDeadline(emulator, WaitDeadline.durationNanos(timeSpec.getTvSec(), timeSpec.getTvNsec()));
    }

    @Override
    public boolean canDispatch() {
        return super.canDispatch() || hasExpired();
    }

    public long getRemainingNanos() {
        return deadline.remainingNanos();
    }

    @Override
    protected boolean hasExpired() {
        return deadline.expired();
    }

    @Override
    public long idleWaitNanos() {
        return deadline.idleWaitNanos();
    }

    @Override
    protected void onContinueRunInternal(Emulator<?> emulator) {
        super.onContinueRunInternal(emulator);

        emulator.getBackend().reg_write(emulator.is32Bit() ? ArmConst.UC_ARM_REG_R0 : Arm64Const.UC_ARM64_REG_X0, -AndroidSyscallHandler.ETIMEDOUT);
    }

}
