package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.signal.SignalTask;
import com.github.unidbg.unix.UnixEmulator;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public abstract class FutexWaiter extends AndroidWaiter {

    private final Pointer uaddr;
    /** 无限等待的原始调用信息；仅用于 SA_RESTART 的原指令重试。 */
    private final SyscallRestart restart;
    /** 投递时记录的重启意图；能否回拨在续跑时按原始校验决定。 */
    private boolean retryPending;

    public FutexWaiter(Pointer uaddr, int val) {
        this(uaddr, val, null);
    }

    protected FutexWaiter(Pointer uaddr, int val, SyscallRestart restart) {
        this.uaddr = uaddr;
        this.restart = restart;
    }

    @Override
    public boolean canDispatch() {
        // 期望值只在入队或重新执行调用时校验，单独修改内存不等于唤醒。
        return wokenUp || interrupted;
    }

    @Override
    public boolean canYieldWhenIdle() {
        return true;
    }

    @Override
    public void onSignalDelivery(Emulator<?> emulator, long actionFlags) {
        // SA_RESTART 且无限等待：投递时记录重启意图；已成功的唤醒事件优先，不回拨。
        if (!wokenUp && interrupted && restart != null && (actionFlags & SyscallRestart.SA_RESTART) != 0) {
            retryPending = true;
        }
    }

    @Override
    public final void onContinueRun(Emulator<?> emulator) {
        super.onContinueRun(emulator);

        // SA_RESTART 重试：校验通过后 PC 已回拨到原 svc 指令，续跑按原指令重新等待。
        if (retryPending && !wokenUp && interrupted && restart != null && restart.apply(emulator)) {
            return;
        }
        if (wokenUp) {
            emulator.getBackend().reg_write(emulator.is32Bit() ? ArmConst.UC_ARM_REG_R0 : Arm64Const.UC_ARM64_REG_X0, 0);
        } else if (interrupted && !hasExpired()) {
            emulator.getBackend().reg_write(emulator.is32Bit() ? ArmConst.UC_ARM_REG_R0 : Arm64Const.UC_ARM64_REG_X0, -UnixEmulator.EINTR);
        } else {
            onContinueRunInternal(emulator);
        }
    }

    protected void onContinueRunInternal(Emulator<?> emulator) {
    }

    protected boolean hasExpired() {
        return false;
    }

    protected boolean wokenUp;
    private boolean interrupted;

    @Override
    public void onSignal(SignalTask task) {
        interrupted = true;
    }

    /** 显式唤醒：只接受同址且尚未唤醒/中断的等待者，返回是否为本次真正唤醒。 */
    public boolean wakeUp(Pointer uaddr) {
        if (!wokenUp && !interrupted && this.uaddr.equals(uaddr)) {
            this.wokenUp = true;
            return true;
        } else {
            return false;
        }
    }

}
