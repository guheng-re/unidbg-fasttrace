package com.github.unidbg.thread;

import com.github.unidbg.AbstractEmulator;

public abstract class MainTask extends AbstractTask implements Task {

    private boolean finished;
    private int exitStatus;

    /** 主线程经 SYS_exit 退出：记录状态码并标记完成；进程是否随之退出由调度器判定。 */
    public final void setExitStatus(int status) { exitStatus = status; finished = true; }

    protected final long until;

    protected MainTask(int pid, long until) {
        super(pid);
        this.until = until;
    }

    @Override
    public Number dispatch(AbstractEmulator<?> emulator) throws PopContextException {
        if (isContextSaved()) {
            return continueRun(emulator, until);
        }
        return run(emulator);
    }

    protected abstract Number run(AbstractEmulator<?> emulator);

    public abstract long getAddress();

    @Override
    public boolean isMainThread() {
        return true;
    }

    @Override
    public boolean isFinish() {
        return finished;
    }

}
