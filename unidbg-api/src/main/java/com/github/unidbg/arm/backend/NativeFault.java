package com.github.unidbg.arm.backend;

/** 来自引擎事件的不可变故障信息，不从宿主异常文字猜测地址或访问类型。 */
public final class NativeFault {
    public final EventMemHook.UnmappedType access;
    public final long programCounter, address, value;
    public final int size;

    private NativeFault(EventMemHook.UnmappedType access, long programCounter, long address, int size, long value) {
        this.access = access; this.programCounter = programCounter; this.address = address; this.size = size; this.value = value;
    }
    public static NativeFault memory(boolean wide, long pc, long address, int size, long value, EventMemHook.UnmappedType access) {
        if (access == null) { throw new IllegalArgumentException("内存故障缺少访问类型"); }
        return new NativeFault(access, wide ? pc : pc & 0xfffffffeL, wide ? address : address & 0xffffffffL, size, value);
    }
    public static NativeFault illegalInstruction(boolean wide, long pc) {
        long address = wide ? pc : pc & 0xfffffffeL;
        return new NativeFault(null, address, address, 0, 0);
    }
    public boolean isIllegalInstruction() { return access == null; }

    /** 仅核对原生拒绝码，避免把用户回调的宿主异常误当成来宾故障。 */
    public boolean matchesEngineFailure(Throwable failure) {
        String expected = access == null ? "UC_ERR_INSN_INVALID" : access.engineError();
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if ("unicorn.UnicornException".equals(cause.getClass().getName()) && cause.getMessage() != null) {
                return cause.getMessage().contains(expected) || access == null && cause.getMessage().contains("UC_ERR_EXCEPTION");
            }
        }
        return false;
    }
    public String description() {
        return "来宾原生故障: 类型=" + (access == null ? "非法指令" : access + "（内存访问）")
                + ", 指令地址=0x" + Long.toHexString(programCounter) + ", 故障地址=0x" + Long.toHexString(address) + ", 字节数=" + size;
    }
}
