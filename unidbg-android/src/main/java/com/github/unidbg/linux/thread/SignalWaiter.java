package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.linux.AndroidSyscallHandler;
import com.github.unidbg.signal.SignalTask;
import com.github.unidbg.thread.Task;
import com.github.unidbg.unix.UnixEmulator;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

/** 同步等待消费仍在任务队列中的信号；只依赖运行时状态，续跑时从待决集合消费并写回结果。 */
public final class SignalWaiter extends AndroidWaiter {

    private final Emulator<?> emulator;
    private final AndroidSyscallHandler owner;
    private final Task task;
    private final long mask;
    private final Pointer info;
    private final WaitDeadline deadline;
    private boolean interrupted, completed;

    public SignalWaiter(Emulator<?> emulator, AndroidSyscallHandler owner, Task task, long mask, Pointer info, Long timeoutNanos) {
        if (timeoutNanos != null && timeoutNanos < 0) {
            throw new IllegalArgumentException("等待时长不能为负数");
        }
        this.emulator = emulator;
        this.owner = owner;
        this.task = task;
        // 9 (SIGKILL) 与 19 (SIGSTOP) 不参与同步消费。
        this.mask = mask & ~((1L << 8) | (1L << 18));
        this.info = info;
        deadline = new WaitDeadline(emulator, timeoutNanos);
    }

    @Override
    public boolean canDispatch() {
        return completed || interrupted || owner.hasPendingSignal(emulator, task, mask) || deadline.expired();
    }

    /** 掩码内信号由等待者直接消费，不派发为处理函数，避免重复投递。 */
    @Override
    public boolean isWaitingForSignal(int signal) {
        return !completed && signal > 0 && signal <= 64 && (mask & (1L << (signal - 1))) != 0;
    }

    @Override
    public boolean canYieldWhenIdle() {
        return true;
    }

    @Override
    public long idleWaitNanos() {
        return deadline.idleWaitNanos();
    }

    /** 掩码外的信号已投递为处理函数：等待者按中断路径继续。 */
    @Override
    public void onSignal(SignalTask signal) {
        interrupted = true;
    }

    @Override
    public void onContinueRun(Emulator<?> emulator) {
        if (completed) {
            return;
        }
        // 命中返回真实信号号；未命中按中断或超时给 -EINTR/-EAGAIN。
        int result = owner.consumePendingSignal(emulator, task, mask, info);
        if (result == 0) {
            result = interrupted ? -UnixEmulator.EINTR : -UnixEmulator.EAGAIN;
        }
        emulator.getBackend().reg_write(emulator.is64Bit() ? Arm64Const.UC_ARM64_REG_X0 : ArmConst.UC_ARM_REG_R0, result);
        completed = true;
    }
}
