package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.unix.UnixEmulator;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public class FutexIndefinitelyWaiter extends FutexWaiter {

    public FutexIndefinitelyWaiter(Pointer uaddr, int val) {
        super(uaddr, val);
    }

    /** 受控调度入口的无限等待：捕获原始调用信息，供 SA_RESTART 原指令重试。 */
    public FutexIndefinitelyWaiter(Emulator<?> emulator, Pointer uaddr, int val) {
        super(uaddr, val, SyscallRestart.capture(emulator));
    }

    @Override
    protected void onContinueRunInternal(Emulator<?> emulator) {
        super.onContinueRunInternal(emulator);

        emulator.getBackend().reg_write(emulator.is32Bit() ? ArmConst.UC_ARM_REG_R0 : Arm64Const.UC_ARM64_REG_X0, -UnixEmulator.EAGAIN);
    }
}
