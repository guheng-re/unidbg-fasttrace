package com.github.unidbg.thread;

import com.github.unidbg.arm.backend.NativeFault;

/** 不可变的模拟进程状态；退出仅影响来宾，快照保留原状态引用即可。 */
public final class ProcessState {
    public enum Status { RUNNING, STOPPED, EXITED }
    private static final ProcessState RUNNING = new ProcessState(Status.RUNNING, 0, 0, false);
    private final Status status;
    private final int signal, exitCode;
    private final boolean coreDumpRequested;
    // 只保留本次执行的故障证据，不从信号编号推断故障，不改变持久镜像格式。
    private final int faultThreadId;
    private final NativeFault nativeFault;

    private ProcessState(Status status, int signal, int exitCode, boolean coreDumpRequested) {
        this(status, signal, exitCode, coreDumpRequested, 0, null);
    }
    private ProcessState(Status status, int signal, int exitCode, boolean coreDumpRequested, int tid, NativeFault fault) {
        this.status = status; this.signal = signal; this.exitCode = exitCode; this.coreDumpRequested = coreDumpRequested;
        this.faultThreadId = tid; this.nativeFault = fault;
    }
    public static ProcessState running() { return RUNNING; }
    public static ProcessState stopped(int signal) { return new ProcessState(Status.STOPPED, signal, 0, false); }
    public static ProcessState exited(int code) { return new ProcessState(Status.EXITED, 0, code & 255, false); }
    public static ProcessState signaled(int signal, boolean core) { return new ProcessState(Status.EXITED, signal, 0, core); }
    static ProcessState faulted(int signal, boolean core, int tid, NativeFault fault) {
        return new ProcessState(Status.EXITED, signal, 0, core, tid, fault);
    }
    public int getFaultThreadId() { return faultThreadId; }
    public NativeFault getNativeFault() { return nativeFault; }
    public Status getStatus() { return status; }
    public int getSignal() { return signal; }
    public int getExitCode() { return exitCode; }
    public boolean isCoreDumpRequested() { return coreDumpRequested; }
    public boolean isStopped() { return status == Status.STOPPED; }
    public boolean isExited() { return status == Status.EXITED; }
}
