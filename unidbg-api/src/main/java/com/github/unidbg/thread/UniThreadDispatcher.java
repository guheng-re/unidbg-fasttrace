package com.github.unidbg.thread;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.signal.SigSet;
import com.github.unidbg.signal.SignalOps;
import com.github.unidbg.signal.SignalTask;
import com.github.unidbg.signal.UnixSigSet;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * 抢占式调度
 */
public class UniThreadDispatcher implements ThreadDispatcher {

    private static final Logger log = LoggerFactory.getLogger(UniThreadDispatcher.class);

    private final List<Task> taskList = new ArrayList<>();
    private final AbstractEmulator<?> emulator;

    public UniThreadDispatcher(AbstractEmulator<?> emulator) {
        this.emulator = emulator;
    }

    private final List<ThreadTask> threadTaskList = new ArrayList<>();

    /** 模拟进程状态机：终止/退出只影响来宾，在调度边界统一清理并报告。 */
    private volatile ProcessState processState = ProcessState.running();
    private boolean mainThreadExited;

    @Override
    public void addThread(ThreadTask task) {
        // 进程已退出后不再接受新任务；重复投递同样得到明确拒绝。
        if (processState.isExited()) {
            throw new ProcessExitException(processState);
        }
        threadTaskList.add(task);
    }

    @Override
    public List<Task> getTaskList() {
        return taskList;
    }

    @Override
    public List<Task> getAllTasks() {
        List<Task> tasks = new ArrayList<>(taskList);
        tasks.addAll(threadTaskList);
        return tasks;
    }

    @Override
    public Task findTask(int tid) {
        Task task = ThreadDispatcher.super.findTask(tid);
        if (task != null) {
            return task;
        }
        // 排队中尚未入列的任务同样占用线程号。
        for (Task pending : threadTaskList) {
            if (pending.getId() == tid) {
                return pending;
            }
        }
        return null;
    }

    @Override
    public boolean sendSignal(int tid, int sig, SignalTask signalTask) {
        return sendSignalInternal(tid, sig, signalTask);
    }

    private boolean sendSignalInternal(int tid, int sig, SignalTask signalTask) {
        List<Task> list = new ArrayList<>();
        list.addAll(taskList);
        list.addAll(threadTaskList);
        boolean ret = false;
        for (Task task : list) {
            SignalOps signalOps = null;
            if (tid == task.getId() || tid == 0 && task.isMainThread()) {
                signalOps = task.isMainThread() ? this : task;
            }
            if (signalOps == null) {
                continue;
            }
            SigSet sigSet = signalOps.getSigMaskSet();
            SigSet sigPendingSet = signalOps.getSigPendingSet();
            if (sigPendingSet == null) {
                sigPendingSet = new UnixSigSet(0);
                signalOps.setSigPendingSet(sigPendingSet);
            }
            // 屏蔽与否只决定返回值；信号一律记入待决集合，处理函数投递不打断既有等待者。
            boolean blocked = sigSet != null && sigSet.containsSigNumber(sig);
            sigPendingSet.addSigNumber(sig);
            if (signalTask != null) {
                task.addSignalTask(signalTask, false);
                if (log.isTraceEnabled()) {
                    emulator.attach().debug("Signal dispatched: sig=" + sig);
                }
            } else {
                sigPendingSet.addSigNumber(sig);
            }
            ret = !blocked;
            break;
        }
        return ret;
    }

    private RunnableTask runningTask;
    private int nextTaskIndex;

    @Override
    public RunnableTask getRunningTask() {
        return runningTask;
    }

    @Override
    public ProcessState getProcessState() {
        return processState;
    }

    @Override
    public void stopProcess(int signal) {
        if (!processState.isExited()) {
            processState = ProcessState.stopped(signal);
        }
    }

    @Override
    public void continueProcess() {
        if (processState.isStopped()) {
            processState = ProcessState.running();
        }
    }

    @Override
    public void terminateProcess(int signal, boolean core) {
        if (!processState.isExited()) {
            processState = ProcessState.signaled(signal, core);
        }
    }

    @Override
    public void terminateOnFault(int signal, boolean core, int tid, com.github.unidbg.arm.backend.NativeFault fault) {
        if (!processState.isExited()) {
            processState = ProcessState.faulted(signal, core, tid, fault);
        }
    }

    @Override
    public void exitProcess(int status) {
        if (!processState.isExited()) {
            processState = ProcessState.exited(status);
        }
    }

    @Override
    public void exitThread(Task task, int status) {
        if (task instanceof ThreadTask) {
            ((ThreadTask) task).setExitStatus(status);
        } else if (task instanceof MainTask) {
            ((MainTask) task).setExitStatus(status);
            mainThreadExited = true;
        } else {
            processState = ProcessState.exited(status);
            return;
        }
        // 主线程退出且没有其它存活任务时，整个模拟进程随之退出。
        if (mainThreadExited && !hasOtherLiveTask(task)) {
            processState = ProcessState.exited(status);
        }
    }

    private boolean hasOtherLiveTask(Task current) {
        for (Task task : getAllTasks()) {
            if (task != current && !task.isFinish()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Number runMainForResult(MainTask main) {
        // 进程已退出/暂停时在改动调度列表之前明确拒绝。
        checkProcessExecutionAllowed();
        if (mainThreadExited) {
            throw new IllegalStateException("主线程已经退出，不能启动新的主线程入口；可继续其它线程");
        }
        // 在修改调度列表或清理局部引用之前，挡住同步重入与重复主入口。
        if (emulator.isRunning()) {
            throw new IllegalStateException("模拟执行中不能启动主入口；请改用 postStaticJniMethod/postJniMethod 登记异步回调");
        }
        for (Task task : taskList) {
            if (task.isMainThread() && !task.isFinish()) {
                throw new IllegalStateException("主任务已挂起；请用 postStaticJniMethod/postJniMethod 登记回调，并调用 resume() 继续原调用");
            }
        }
        taskList.add(0, main);
        nextTaskIndex = 0;

        log.debug("runMainForResult main={}", main);

        Number ret = run(0, null);
        // 逆序清理已结束任务（连同其信号任务），并收敛调度位置。
        for (int i = taskList.size() - 1; i >= 0; i--) {
            if (taskList.get(i).isFinish()) {
                log.debug("Finish task={}", taskList.get(i));
                destroyTask(taskList.remove(i));
            }
        }
        nextTaskIndex = Math.min(nextTaskIndex, taskList.size());
        return ret;
    }

    @Override
    public void runThreads(long timeout, TimeUnit unit) {
        if (timeout <= 0 || unit == null) {
            throw new IllegalArgumentException("Invalid timeout.");
        }
        if (emulator.isRunning()) {
            throw new IllegalStateException("不能在模拟执行中重入线程调度");
        }
        // 进程已退出时即使没有任务也要进入调度：在边界完成清理并报告退出证据。
        if (getTaskCount() == 0 && !processState.isExited()) {
            return; // 无任务可排空，直接返回不报错。
        }
        run(timeout, unit);
    }

    @Override
    public Number resume() {
        if (emulator.isRunning()) {
            throw new IllegalStateException("模拟执行中不能重入 resume；请在宿主线程的调度边界调用");
        }
        return run(0, null);
    }

    /** 只保存调度入口处的处理器状态与栈点，不回滚内存、不复活已完成任务。 */
    private final class CallerContext implements AutoCloseable {
        private final Backend backend = emulator.getBackend();
        private final long sp = emulator.getMemory().getStackPoint();
        private final long context;
        private boolean restore = true;

        CallerContext() {
            long allocated = backend.context_alloc();
            try {
                backend.context_save(allocated);
            } catch (RuntimeException | Error e) {
                backend.context_free(allocated);
                throw e;
            }
            this.context = allocated;
        }

        @Override
        public void close() {
            try {
                if (!restore) {
                    return;
                }
                if (emulator.getMemory().getStackPoint() != sp) {
                    emulator.getMemory().setStackPoint(sp);
                }
                backend.context_restore(context);
            } finally {
                backend.context_free(context);
            }
        }
    }

    private Number run(long timeout, TimeUnit unit) {
        // 主任务直接完成时保留其返回寄存器；只有切到工作线程后才需要额外的调用者快照。
        CallerContext caller = timeout > 0 ? new CallerContext() : null;
        try {
            long start = System.nanoTime();
            long budget = timeout > 0 && unit != null ? unit.toNanos(timeout) : 0;
            while (true) {
                // 进程终止/退出统一在调度边界处理：先清理全部活动与排队任务，再报告退出证据。
                if (processState.isExited()) {
                    finishProcessExit();
                }
                if (processState.isStopped()) {
                    return null;
                }
                if (nextTaskIndex >= taskList.size()) {
                    // 轮次边界：把排队任务按 FIFO 顺序并入调度列首。
                    taskList.addAll(0, threadTaskList);
                    threadTaskList.clear();
                    nextTaskIndex = 0;
                    if (taskList.isEmpty()) {
                        return null;
                    }
                    if (budget > 0 && System.nanoTime() - start >= budget) {
                        return null;
                    }
                    long idle = idleWaitNanos();
                    if (idle >= 0) {
                        // 全部任务都在等待：不忙转。无界等待或虚拟时钟冻结时归还调度权，原调用可稍后由 resume() 继续。
                        if (idle == Long.MAX_VALUE || Thread.currentThread().isInterrupted()) {
                            return null;
                        }
                        // 有限宿主期限（nanosleep/futex timeout）：停到期限再继续调度，
                        // 让原调用拿到真实结果，而不是提前返回 null 或忙等。
                        long wait = idle;
                        if (timeout > 0 && unit != null) {
                            long remaining = budget - (System.nanoTime() - start);
                            if (remaining <= 0) {
                                return null;
                            }
                            wait = Math.min(idle, remaining);
                        }
                        LockSupport.parkNanos(wait);
                        continue;
                    }
                }
                Task task = taskList.get(nextTaskIndex);
                if (task.isFinish()) {
                    taskList.remove(nextTaskIndex);
                    destroyTask(task);
                    continue;
                }
                // 信号守卫：有信号帧正在处理且没有可投递信号（含屏蔽与待决核对）时，
                // 父任务本轮不得续跑，否则会用处理函数的现场继续父任务上下文。
                boolean handling = false;
                for (SignalTask signal : task.getSignalTaskList()) {
                    handling |= signal.isHandling();
                }
                if (nextSignal(task) == null && (handling || !task.canDispatch())) {
                    log.debug("Skip dispatch task={}", task);
                    nextTaskIndex++;
                    continue;
                }
                log.debug("Start dispatch task={}", task);
                emulator.set(Task.TASK_KEY, task);
                if (timeout == 0) {
                    if (caller == null && !task.isMainThread()) {
                        caller = new CallerContext();
                    }
                    if (caller != null) {
                        // 主任务作为最后执行者时自身寄存器即当前状态，无需额外恢复。
                        caller.restore = !task.isMainThread();
                    }
                }
                if (task.isContextSaved()) {
                    task.restoreContext(emulator);
                    // 一次只投递一个信号帧：屏蔽中的信号留在队列，解除屏蔽后由统一选取尽快派发；
                    // 处理后进入下一轮调度，父任务不在同一轮沿处理函数现场续跑。
                    SignalTask signalTask = nextSignal(task);
                    if (signalTask != null) {
                        log.debug("Start run signalTask={}", signalTask);
                        SignalOps ops = task.isMainThread() ? this : task;
                        try {
                            this.runningTask = signalTask;
                            Number ret = signalTask.callHandler(ops, emulator);
                            log.debug("End run signalTask={}, ret={}", signalTask, ret);
                            if (ret != null) {
                                signalTask.setResult(emulator, ret);
                                signalTask.destroy(emulator);
                                task.removeSignalTask(signalTask);
                            } else {
                                signalTask.saveContext(emulator);
                            }
                        } catch (PopContextException e) {
                            this.runningTask.popContext(emulator);
                        }
                        this.runningTask = null;
                        continue;
                    }
                }
                Number value;
                try {
                    this.runningTask = task;
                    value = task.dispatch(emulator);
                    log.debug("End dispatch task={}, ret={}", task, value);
                    if (value != null) {
                        task.setResult(emulator, value);
                    }
                } catch (PopContextException e) {
                    task.popContext(emulator);
                    value = null;
                } catch (ThreadContextSwitchException e) {
                    throw e;
                } catch (ProcessExitException e) {
                    // 进程退出证据直接上报宿主，不按普通失败清理任务。
                    throw e;
                } catch (RuntimeException failure) {
                    // 无论严格与否都不保留失败入口，否则下一次调度会从头再次执行它。
                    int failed = identityIndex(taskList, task);
                    if (failed >= 0) {
                        taskList.remove(failed);
                        nextTaskIndex = failed;
                    }
                    try {
                        destroyTask(task);
                    } catch (RuntimeException cleanup) {
                        failure.addSuppressed(cleanup);
                    }
                    throw failure;
                }
                int index = identityIndex(taskList, task);
                if (value != null || task.isFinish()) {
                    if (value != null && task instanceof ThreadTask && !task.isFinish()) {
                        ((ThreadTask) task).setExitStatus(0);
                    }
                    // 主线程已退出后，最后一个存活任务完成时整个模拟进程随之退出。
                    if (value != null && mainThreadExited && !hasOtherLiveTask(task)) {
                        if (task instanceof ThreadTask) {
                            ((ThreadTask) task).setExitStatus(0);
                        }
                        processState = ProcessState.exited(0);
                    }
                    destroyTask(task);
                    if (index >= 0) {
                        taskList.remove(index);
                    }
                    nextTaskIndex = Math.max(0, index);
                } else {
                    task.saveContext(emulator);
                    nextTaskIndex = index + 1;
                }
                this.runningTask = null;
                if (value != null && task.isMainThread()) {
                    return value;
                }
            }
        } finally {
            this.runningTask = null;
            emulator.set(Task.TASK_KEY, null);
            if (caller != null) {
                caller.close();
            }
        }
    }

    private static int identityIndex(List<Task> list, Task task) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i) == task) {
                return i;
            }
        }
        return -1;
    }

    private void destroyTask(Task task) {
        task.destroy(emulator);
        for (SignalTask signalTask : task.getSignalTaskList()) {
            signalTask.destroy(emulator);
            task.removeSignalTask(signalTask);
        }
    }

    /**
     * 进程终止边界的统一清理：为线程任务记录退出状态，销毁全部活动与排队任务
     * （栈、原生上下文、局部引用帧、信号帧一并释放），清空信号集合后报告退出证据。
     * 只执行一次语义：清理后列表为空，重复进入不会二次释放；宿主绝不会被结束。
     */
    private void finishProcessExit() {
        ProcessState terminal = processState;
        Set<Task> unique = Collections.newSetFromMap(new IdentityHashMap<Task, Boolean>());
        unique.addAll(taskList);
        unique.addAll(threadTaskList);
        for (Task task : unique) {
            if (task instanceof ThreadTask) {
                // 信号终止按 128+信号 约定记录，普通退出记录状态码。
                ((ThreadTask) task).setExitStatus(terminal.getSignal() == 0 ? terminal.getExitCode() : 128 + terminal.getSignal());
            }
            destroyTask(task);
        }
        taskList.clear();
        threadTaskList.clear();
        nextTaskIndex = 0;
        mainThreadSigMaskSet = null;
        mainThreadSigPendingSet = null;
        throw new ProcessExitException(terminal);
    }

    /** 后端销毁前释放仍被挂起任务持有的原生上下文；不再次调用销毁监听器，也不复活任务。 */
    public void releaseContexts() {
        Set<BaseTask> tasks = Collections.newSetFromMap(new IdentityHashMap<BaseTask, Boolean>());
        for (Task task : taskList) {
            if (task instanceof BaseTask) {
                tasks.add((BaseTask) task);
            }
        }
        tasks.addAll(threadTaskList);
        if (runningTask instanceof BaseTask) {
            tasks.add((BaseTask) runningTask);
        }
        for (BaseTask task : new ArrayList<>(tasks)) {
            if (task instanceof Task) {
                for (SignalTask signal : ((Task) task).getSignalTaskList()) {
                    if (signal instanceof BaseTask) {
                        tasks.add((BaseTask) signal);
                    }
                }
            }
        }
        for (BaseTask task : tasks) {
            task.releaseContext(emulator);
        }
        taskList.clear();
        threadTaskList.clear();
        runningTask = null;
        emulator.set(Task.TASK_KEY, null);
    }

    /** 所有任务都不可运行时的宿主等待时长；-1 表示仍有工作可做或无已知期限。 */
    private long idleWaitNanos() {
        if (taskList.isEmpty() || !threadTaskList.isEmpty()) {
            return -1;
        }
        long remaining = Long.MAX_VALUE;
        for (Task task : taskList) {
            // 有可投递信号或最内层帧可运行都表示仍有工作；空闲期限按最内层信号帧的等待者计。
            if (task.isFinish() || nextSignal(task) != null || waitingTask(task).canDispatch()) {
                return -1;
            }
            Waiter waiter = waitingTask(task).getWaiter();
            if (waiter == null || !waiter.canYieldWhenIdle()) {
                return -1;
            }
            remaining = Math.min(remaining, Math.max(0, waiter.idleWaitNanos()));
        }
        return remaining;
    }

    /**
     * 统一信号选取，供调度选择与空闲判定共用：同步故障信号优先；
     * 异步信号仅在有效掩码未屏蔽且等待者未同步消费时投递；已启动的信号帧可继续运行。
     * 掩码取有效 SignalOps：主任务用调度器，工作线程用自身。
     */
    private SignalTask nextSignal(Task task) {
        for (SignalTask signal : task.getSignalTaskList()) {
            if (signal.isSynchronous() && !signal.isHandling() && signal.canDispatch()) {
                return signal;
            }
        }
        SignalOps ops = task.isMainThread() ? this : task;
        SigSet blocked = ops.getSigMaskSet();
        Waiter waiter = waitingTask(task).getWaiter();
        SignalTask innermost = null;
        for (SignalTask signal : task.getSignalTaskList()) {
            if (signal.isHandling()) {
                innermost = signal;
                continue;
            }
            int number = signal.getSignalNumber();
            // 同步等待（如 rt_sigtimedwait）优先消费的信号不派发为处理函数。
            if (waiter != null && waiter.isWaitingForSignal(number)) {
                continue;
            }
            if (signal.canDispatch() && (number <= 0 || blocked == null || !blocked.containsSigNumber(number))) {
                return signal;
            }
        }
        return innermost != null && innermost.canDispatch() ? innermost : null;
    }

    /** 最内层正在处理的信号帧：其等待者才是该任务的实际空闲期限。 */
    private static RunnableTask waitingTask(Task task) {
        RunnableTask waiting = task;
        for (SignalTask signal : task.getSignalTaskList()) {
            if (signal.isHandling()) {
                waiting = signal;
            }
        }
        return waiting;
    }

    @Override
    public int getTaskCount() {
        return taskList.size() + threadTaskList.size();
    }

    private SigSet mainThreadSigMaskSet;
    private SigSet mainThreadSigPendingSet;

    @Override
    public SigSet getSigMaskSet() {
        return mainThreadSigMaskSet;
    }

    @Override
    public void setSigMaskSet(SigSet sigMaskSet) {
        this.mainThreadSigMaskSet = sigMaskSet;
    }

    @Override
    public SigSet getSigPendingSet() {
        return mainThreadSigPendingSet;
    }

    @Override
    public void setSigPendingSet(SigSet sigPendingSet) {
        this.mainThreadSigPendingSet = sigPendingSet;
    }
}
