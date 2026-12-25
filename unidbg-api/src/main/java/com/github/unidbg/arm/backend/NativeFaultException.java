package com.github.unidbg.arm.backend;

import com.github.unidbg.Emulator;
import unicorn.ArmConst;
import unicorn.Arm64Const;

/** 原生执行退出后再投递来宾信号；原始后端调用方也能取得明确故障信息。 */
public final class NativeFaultException extends BackendException {
    public final NativeFault fault;
    public NativeFaultException(NativeFault fault) { super(fault.description()); this.fault = fault; }
    public NativeFaultException(NativeFault fault, Throwable cause) { super(fault.description(), cause); this.fault = fault; }

    public static NativeFaultException translateIllegal(Emulator<?> emulator, Backend backend, boolean wide, RuntimeException cause) {
        if (emulator == null || emulator.getSyscallHandler() == null || !emulator.getSyscallHandler().supportsNativeFaults()
                || cause.getMessage() == null || !cause.getMessage().contains("UC_ERR_INSN_INVALID")) { return null; }
        long pc = backend.reg_read(wide ? Arm64Const.UC_ARM64_REG_PC : ArmConst.UC_ARM_REG_PC).longValue();
        return new NativeFaultException(NativeFault.illegalInstruction(wide, pc), cause);
    }
}
