package com.github.unidbg.linux.signal;

import com.github.unidbg.Emulator;
import com.github.unidbg.pointer.UnidbgStructure;
import com.sun.jna.Pointer;

public abstract class SigAction extends UnidbgStructure {

    private static final int SA_SIGINFO = 0x00000004;

    public static final int SA_NODEFER = 0x40000000;
    public static final int SA_RESETHAND = 0x80000000;

    /** 已安装真实处理函数：SIG_DFL(0)/SIG_IGN(1) 不算。 */
    public final boolean hasHandler() { return getSaHandler() != 0 && getSaHandler() != 1; }

    public static boolean isIgnored(int signal, SigAction action) {
        long handler = action == null ? 0 : action.getSaHandler();
        return handler == 1 || handler == 0 && (signal == 17 || signal == 18 || signal == 23 || signal == 28);
    }

    public static boolean isStop(int signal) { return signal == 19 || signal == 20 || signal == 21 || signal == 22; }

    public static boolean requestsCoreDump(int signal) {
        return signal == 3 || signal == 4 || signal == 5 || signal == 6 || signal == 7 || signal == 8
                || signal == 11 || signal == 24 || signal == 25 || signal == 31;
    }

    public static SigAction create(Emulator<?> emulator, Pointer ptr) {
        if (ptr == null) {
            return null;
        }
        SigAction action;
        if (emulator.is32Bit()) {
            action = new SigAction32(ptr);
        } else {
            action = new SigAction64(ptr);
        }
        action.unpack();
        return action;
    }

    public abstract long getSaHandler();
    public abstract void setSaHandler(long sa_handler);

    public abstract long getSaRestorer();
    public abstract void setSaRestorer(long sa_restorer);

    public boolean needSigInfo() {
        return (getFlags() & SA_SIGINFO) != 0;
    }

    public abstract long getMask();

    public abstract void setMask(long mask);

    public abstract int getFlags();

    public abstract void setFlags(int flags);

    public long getRawFlags() { return getFlags() & 0xffffffffL; }

    public void setRawFlags(long flags) { setFlags((int) flags); }

    public SigAction(Pointer p) {
        super(p);
    }

}
