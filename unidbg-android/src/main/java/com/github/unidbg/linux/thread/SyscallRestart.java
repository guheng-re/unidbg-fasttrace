package com.github.unidbg.linux.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.arm.ARM;
import com.github.unidbg.arm.backend.Backend;
import unicorn.Arm64Const;
import unicorn.ArmConst;

/** 不可变的原始调用信息；只在离开原生执行、构造信号帧之前恢复。 */
public final class SyscallRestart {
    public static final long SA_RESTART = 0x10000000L;

    private final boolean wide, thumb;
    private final long continuation, instruction, argument, number;

    private SyscallRestart(boolean wide, boolean thumb, long continuation, long argument, long number) {
        this.wide = wide; this.thumb = thumb; this.continuation = continuation;
        this.instruction = continuation - (thumb ? 2 : 4); this.argument = argument; this.number = number;
    }

    public static SyscallRestart capture(Emulator<?> emulator) {
        Backend backend = emulator.getBackend(); boolean wide = emulator.is64Bit(), thumb = !wide && ARM.isThumb(backend);
        long pc = backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_PC : ArmConst.UC_ARM_REG_PC).longValue();
        if (!wide) { pc &= 0xfffffffeL; }
        int size = thumb ? 2 : 4;
        if (pc < size) { return null; }
        byte[] bytes = backend.mem_read(pc - size, size);
        long opcode = 0;
        for (int i = 0; i < size; i++) { opcode |= (bytes[i] & 0xffL) << (i * 8); }
        boolean svc = wide ? (opcode & 0xffe0001fL) == 0xd4000001L
                : thumb ? (opcode & 0xff00L) == 0xdf00L : (opcode & 0x0f000000L) == 0x0f000000L;
        if (!svc) { return null; }
        long argument = backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_X0 : ArmConst.UC_ARM_REG_R0).longValue();
        long number = backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_X8 : ArmConst.UC_ARM_REG_R7).longValue();
        return new SyscallRestart(wide, thumb, pc, argument, number);
    }

    /** 不覆盖调试者已经更改的执行位置或调用编号；处理函数后续编辑仍由返回帧裁决。 */
    public boolean apply(Emulator<?> emulator) {
        Backend backend = emulator.getBackend();
        if (emulator.is64Bit() != wide || !wide && ARM.isThumb(backend) != thumb) { return false; }
        long pc = backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_PC : ArmConst.UC_ARM_REG_PC).longValue();
        if (!wide) { pc &= 0xfffffffeL; }
        if (pc != continuation || backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_X8 : ArmConst.UC_ARM_REG_R7).longValue() != number) { return false; }
        backend.reg_write(wide ? Arm64Const.UC_ARM64_REG_X0 : ArmConst.UC_ARM_REG_R0, argument);
        backend.reg_write(wide ? Arm64Const.UC_ARM64_REG_PC : ArmConst.UC_ARM_REG_PC, instruction | (thumb ? 1 : 0));
        return true;
    }
}
