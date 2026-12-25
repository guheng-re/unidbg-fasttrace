package com.github.unidbg.thread;

import com.github.unidbg.signal.SignalOps;
import com.github.unidbg.signal.SignalTask;

import java.util.List;
import java.util.concurrent.TimeUnit;

public interface ThreadDispatcher extends SignalOps {

    void addThread(ThreadTask task);

    List<Task> getTaskList();

    Number runMainForResult(MainTask main);

    void runThreads(long timeout, TimeUnit unit);

    int getTaskCount();

    boolean sendSignal(int tid, int sig, SignalTask signalTask);

    RunnableTask getRunningTask();

    /** 包含已经创建但尚未加入可运行队列的线程；返回独立列表。 */
    default List<Task> getAllTasks() {
        return new java.util.ArrayList<>(getTaskList());
    }

    default Task findTask(int tid) {
        for (Task task : getTaskList()) {
            if (task.getId() == tid || tid == 0 && task.isMainThread()) {
                return task;
            }
        }
        return null;
    }

    /** 从先前返回的调度位置继续跑，包括当前原生调用和随后就绪的线程。 */
    default Number resume() {
        throw new UnsupportedOperationException("线程调度器不支持恢复后续跑");
    }

    /** 进程状态机：只影响来宾进程，不结束宿主虚拟机；默认实现保持旧兼容行为。 */
    default ProcessState getProcessState() { return ProcessState.running(); }
    default void stopProcess(int signal) { throw new UnsupportedOperationException("调度器不支持进程暂停"); }
    default void continueProcess() { throw new UnsupportedOperationException("调度器不支持进程继续"); }
    default void terminateProcess(int signal, boolean core) { throw new UnsupportedOperationException("调度器不支持信号终止"); }
    default void terminateOnFault(int signal, boolean core, int tid, com.github.unidbg.arm.backend.NativeFault fault) {
        terminateProcess(signal, core);
    }
    default void exitProcess(int status) { throw new UnsupportedOperationException("调度器不支持进程退出"); }
    default void exitThread(Task task, int status) {
        if (task instanceof ThreadTask) { ((ThreadTask) task).setExitStatus(status); }
        else { exitProcess(status); }
    }
    default void checkProcessExecutionAllowed() {
        ProcessState state = getProcessState();
        if (state.isExited()) { throw new ProcessExitException(state); }
        if (state.isStopped()) { throw new IllegalStateException("模拟进程已暂停，请先发送继续信号"); }
    }

}
