package com.github.unidbg.thread;

/** 在调度边界报告来宾退出，绝不结束宿主虚拟机。 */
public final class ProcessExitException extends RuntimeException {
    private final ProcessState state;
    public ProcessExitException(ProcessState state) {
        super(describe(state));
        if (!state.isExited()) { throw new IllegalArgumentException("只能报告已退出的模拟进程"); }
        this.state = state;
    }
    public ProcessState getProcessState() { return state; }
    private static String describe(ProcessState state) {
        if (state.getSignal() == 0) { return "模拟进程已退出，状态码=" + state.getExitCode(); }
        String message = "模拟进程被信号终止，信号=" + state.getSignal();
        if (state.getNativeFault() == null) { return message; }
        return message + "，故障线程=" + state.getFaultThreadId() + "，" + state.getNativeFault().description();
    }
}
