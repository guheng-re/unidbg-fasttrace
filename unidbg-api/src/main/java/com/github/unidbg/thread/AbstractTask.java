package com.github.unidbg.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.signal.SigSet;
import com.github.unidbg.signal.SignalTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

abstract class AbstractTask extends BaseTask implements Task {

    protected final int id;

    public AbstractTask(int id) {
        this.id = id;
    }

    private SigSet sigMaskSet;
    private SigSet sigPendingSet;

    @Override
    public SigSet getSigMaskSet() {
        return sigMaskSet;
    }

    @Override
    public SigSet getSigPendingSet() {
        return sigPendingSet;
    }

    @Override
    public void setSigMaskSet(SigSet sigMaskSet) {
        this.sigMaskSet = sigMaskSet;
    }

    @Override
    public void setSigPendingSet(SigSet sigPendingSet) {
        this.sigPendingSet = sigPendingSet;
    }

    @Override
    public int getId() {
        return id;
    }

    private final List<SignalTask> signalTaskList = new ArrayList<>();

    @Override
    public final void addSignalTask(SignalTask task) {
        enqueueSignal(task, true, false);
    }

    @Override
    public final void addSignalTask(SignalTask task, boolean notifyWaiter) {
        enqueueSignal(task, notifyWaiter, true);
    }

    /** 入队信号：同类异步信号去重合并；notifyWaiter 决定是否打断当前等待者。 */
    private void enqueueSignal(SignalTask task, boolean notifyWaiter, boolean coalesce) {
        int signal = task.getSignalNumber();
        if (coalesce && !task.isSynchronous() && signal > 0 && signal < 32) {
            for (SignalTask queued : signalTaskList) {
                if (queued.getSignalNumber() == signal && !queued.isHandling()) {
                    return;
                }
            }
        }
        signalTaskList.add(task);

        Waiter waiter = getWaiter();
        if (notifyWaiter && waiter != null) {
            waiter.onSignal(task);
        }
    }

    @Override
    public void removeSignalTask(SignalTask task) {
        signalTaskList.remove(task);
    }

    @Override
    public List<SignalTask> getSignalTaskList() {
        return signalTaskList.isEmpty() ? Collections.<SignalTask>emptyList() : new ArrayList<>(signalTaskList);
    }

    @Override
    public boolean setErrno(Emulator<?> emulator, int errno) {
        return false;
    }

    @Override
    protected final String getStatus() {
        if (isFinish()) {
            return "Finished";
        } else if (canDispatch()) {
            return "Runnable";
        } else {
            return "Paused";
        }
    }

}
