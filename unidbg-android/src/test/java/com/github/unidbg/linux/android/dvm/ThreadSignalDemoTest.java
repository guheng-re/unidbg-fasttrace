package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.EventMemHook;
import com.github.unidbg.arm.backend.NativeFault;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.linux.thread.MarshmallowThread;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ProcessExitException;
import com.github.unidbg.thread.ProcessState;
import com.github.unidbg.thread.Task;
import com.github.unidbg.thread.ThreadDispatcher;
import com.github.unidbg.unix.UnixEmulator;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** 仅运行自建来宾指令，信号仅发往模拟任务，不涉及宿主进程：交错/抢占唤醒、显式信号与访问故障判读、
 * 自身寻址、信号处理帧等待与来宾 FUTEX_WAKE 唤醒，以及 exit_group 对活动回调与等待主任务的统一清理。 */
public class ThreadSignalDemoTest {
    private static final int PID = 12345;
    private static final int WORKER = 24567;
    private static final int ROUNDS = 32;
    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide, int tid) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        TraceEnvironmentConfig config = TraceEnvironmentConfig.parse(
                "{\"process\":{\"pid\":" + PID + ",\"tid\":" + tid + "}}");
        AndroidEmulator e = builder.setEnvironmentConfig(config).addBackendFactory(new Unicorn2Factory(true)).build();
        e.getSyscallHandler().setEnableThreadDispatcher(true);
        e.setStrictExecution(true);
        return e;
    }

    @Test public void interleavedWorkersAndCallbackWakeTheSameMainOnce() throws Exception {
        exerciseCallbacks(0);
    }

    @Test public void preemptedWorkersAndCallbackWakeTheSameMainOnce() throws Exception {
        exerciseCallbacks(9);
    }

    private static void exerciseCallbacks(int quantum) throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide, PID)) {
                if (quantum > 0) { e.getBackend().registerEmuCountHook(quantum); }
                ThreadDispatcher d = e.getThreadDispatcher();
                DvmClass type = e.createDalvikVM().resolveClass("demo/Event");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                UnidbgPointer a = e.getMemory().mmap(4096, 3), b = e.getMemory().mmap(4096, 3);
                // 两个工作线程运行同一段代码，主动让出后各自取回不同的寄存器标记。
                UnidbgPointer worker = program(e,
                        "mov r5, r0; ldr r4, [r5]; mov r7, #158; svc #0; str r4, [r5, #4]; bx lr",
                        "mov x20, x0; ldr w19, [x20]; mov x8, #124; svc #0; str w19, [x20, #4]; ret");
                UnidbgPointer wait = program(e,
                        "push {r4, lr}; mov r4, #71; blx r0; mov r1, #0; mov r2, #0; mov r3, #0;"
                                + " mov r7, #240; svc #0; add r0, r0, r4; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; mov x19, #71; blr x0; mov x1, #0; mov x2, #0; mov x3, #0;"
                                + " mov x8, #98; svc #0; add x0, x0, x19; ldp x19, x30, [sp], #16; ret");
                // 共享区依次存放等待字、真实唤醒数、回调线程号。回调可能在主任务返回后才收尾。
                type.nativesMap.put("wake()V", program(e,
                        "ldr r4, =0x" + Long.toHexString(data.peer) + "; mov r7, #158; svc #0; mov r7, #224; svc #0;"
                                + " str r0, [r4, #8]; mov r0, r4; mov r1, #1; mov r2, #1; mov r7, #240; svc #0; str r0, [r4, #4]; bx lr",
                        "ldr x19, =0x" + Long.toHexString(data.peer) + "; mov x8, #124; svc #0; mov x8, #178; svc #0;"
                                + " str w0, [x19, #8]; mov x0, x19; mov x1, #1; mov x2, #1; mov x8, #98; svc #0; str w0, [x19, #4]; ret"));
                int[] calls = {0, 0};
                UnidbgPointer post = service(e, current -> {
                    calls[0]++;
                    d.addThread(new MarshmallowThread(e, worker, a, null, WORKER));
                    d.addThread(new MarshmallowThread(e, worker, b, null, WORKER + 1));
                    calls[1] = type.postStaticJniMethod(e, "wake()V");
                    return data.peer;
                });
                long sp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                for (int round = 1; round <= ROUNDS; round++) {
                    a.setInt(0, round);
                    b.setInt(0, -round);
                    data.setInt(4, -1);
                    Number result = e.eFunc(wait.peer, wide ? (Number) post.peer : (int) post.peer);
                    assertNotNull("主任务没有返回", result);
                    assertEquals(71, result.intValue());
                    d.runThreads(1, TimeUnit.SECONDS);
                    assertEquals(round, calls[0]);
                    assertEquals(1, data.getInt(4));
                    assertEquals(calls[1], data.getInt(8));
                    assertEquals(round, a.getInt(4));
                    assertEquals(-round, b.getInt(4));
                    assertEquals(0, d.getTaskCount());
                    assertEquals(sp, e.getContext().getStackPointer().peer);
                    assertEquals(mainTls, tls(e));
                }
                System.out.println(e.getPointerSize() * 8 + " 位：" + (quantum == 0 ? "主动让出" : "时间片指令数=" + quantum)
                        + "，交错调度 " + ROUNDS + " 轮，每轮唤醒一次，返回 71，无残留任务");
            }
        }
    }

    private static int lo(long value) {
        return (int) (value & 0xffff);
    }

    private static int hi(long value) {
        return (int) (value >>> 16);
    }

    private static ProcessState terminated(AndroidEmulator e, int signal, Runnable action) {
        try {
            action.run();
            throw new AssertionError("预期来宾因信号 " + signal + " 终止");
        } catch (ProcessExitException exit) {
            ProcessState state = exit.getProcessState();
            assertEquals(signal, state.getSignal());
            assertTrue(state.isExited());
            assertEquals(0, e.getThreadDispatcher().getTaskCount());
            System.out.println(e.getPointerSize() * 8 + " 位：" + exit.getMessage());
            return state;
        }
    }

    @Test public void explicitSignalIsNotAnEngineFault() throws Exception {
        for (boolean wide : WIDTHS) {
            for (int signal : new int[]{9, 11}) {
                try (AndroidEmulator e = create(wide, PID)) {
                    UnidbgPointer send = program(e, "mov r7, #268; svc #0; bx lr", "mov x8, #131; svc #0; ret");
                    assertEquals(-UnixEmulator.ESRCH, e.eFunc(send.peer, PID, WORKER, signal).intValue());
                    ProcessState state = terminated(e, signal, () -> e.eFunc(send.peer, PID, PID, signal));
                    assertNull(state.getNativeFault());
                }
            }
        }
    }

    @Test public void workerMemoryFaultsPreserveInstructionAndAddress() throws Exception {
        for (boolean wide : WIDTHS) {
            for (EventMemHook.UnmappedType kind : new EventMemHook.UnmappedType[]{
                    EventMemHook.UnmappedType.Read, EventMemHook.UnmappedType.Write,
                    EventMemHook.UnmappedType.ReadProtected, EventMemHook.UnmappedType.WriteProtected,
                    EventMemHook.UnmappedType.Fetch}) {
                try (AndroidEmulator e = create(wide, PID)) {
                    UnidbgPointer thread = e.getMemory().mmap(4096, 3);
                    boolean fetch = kind == EventMemHook.UnmappedType.Fetch;
                    boolean write = kind == EventMemHook.UnmappedType.Write || kind == EventMemHook.UnmappedType.WriteProtected;
                    long address = fetch ? 0 : 0x4000;
                    if (kind.isProtectionViolation()) {
                        address = e.getMemory().mmap(4096, write ? 1 : 2).peer;
                    }
                    // 故障位于同一翻译块的第二条指令；写失败时第三条指令绝不能执行。
                    thread.setLong(0, address);
                    String op = write ? "str" : "ldr";
                    UnidbgPointer worker = fetch ? program(e, "mov r1, #0; bx r1", "mov x1, #0; br x1")
                            : program(e, "ldr r1, [r0]; " + op + " r0, [r1]; str r0, [r0, #16]; bx lr",
                                    "ldr x1, [x0]; " + op + " w0, [x1]; str w0, [x0, #16]; ret");
                    ThreadDispatcher d = e.getThreadDispatcher();
                    long sp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                    d.addThread(new MarshmallowThread(e, worker, thread, null, WORKER));
                    ProcessState state = terminated(e, 11, () -> d.runThreads(1, TimeUnit.SECONDS));
                    assertEquals(WORKER, state.getFaultThreadId());
                    NativeFault fault = state.getNativeFault();
                    assertNotNull(fault);
                    assertEquals(kind, fault.access);
                    assertEquals(address, fault.address);
                    assertEquals(fetch ? 0 : worker.peer + 4, fault.programCounter);
                    assertEquals(0, thread.getInt(16));
                    assertEquals(sp, e.getContext().getStackPointer().peer);
                    assertEquals(mainTls, tls(e));
                }
            }
        }
    }

    @Test public void configuredThreadCanAddressItself() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide, PID + 1)) {
                UnidbgPointer getTid = program(e, "mov r7, #224; svc #0; bx lr", "mov x8, #178; svc #0; ret");
                UnidbgPointer group = program(e, "mov r7, #268; svc #0; bx lr", "mov x8, #131; svc #0; ret");
                UnidbgPointer single = program(e, "mov r7, #238; svc #0; bx lr", "mov x8, #130; svc #0; ret");
                int tid = e.eFunc(getTid.peer).intValue();
                assertEquals(PID + 1, tid);
                assertEquals("主线程必须可通过自身线程号查询", 0, e.eFunc(group.peer, PID, tid, 0).intValue());
                assertEquals(0, e.eFunc(single.peer, tid, 0).intValue());
                assertEquals(-UnixEmulator.EINVAL, e.eFunc(single.peer, 0, 0).intValue());
                assertEquals(-UnixEmulator.EINVAL, e.eFunc(group.peer, PID, 0, 0).intValue());
                assertEquals(-UnixEmulator.ESRCH, e.eFunc(group.peer, PID + 1, tid, 0).intValue());
                assertEquals(-UnixEmulator.ESRCH, e.eFunc(single.peer, WORKER, 0).intValue());
                terminated(e, 9, () -> e.eFunc(group.peer, PID, tid, 9));
            }
        }
    }

    @Test(timeout = 60000)
    public void signalHandlerFrameWaitsAndIsWokenByGuestFutexWake() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide, PID);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("demo/Signal");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                int dataLo = (int) (data.peer & 0xffff), dataHi = (int) (data.peer >>> 16);
                // 信号处理函数：在等待字上 futex 挂起；被唤醒后记录结果与完成标记再返回。
                UnidbgPointer handler = program(e,
                        "push {r4, lr}; movw r0, #" + dataLo + "; movt r0, #" + dataHi
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + dataLo + "; movt r4, #" + dataHi
                                + "; str r0, [r4, #8]; ldr r0, [r4, #16]; add r0, r0, #1; str r0, [r4, #16]"
                                + "; mov r0, #1; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x11, =0x" + Long.toHexString(data.peer)
                                + "; str w0, [x11, #8]; ldr w1, [x11, #16]; add w1, w1, #1; str w1, [x11, #16]"
                                + "; mov w0, #1; ldp x29, x30, [sp], #16; ret");
                // 唤醒回调：来宾代码自行执行 SYS_futex FUTEX_WAKE，命中正在等待的信号帧。
                UnidbgPointer wake = program(e,
                        "push {r4, lr}; movw r0, #" + dataLo + "; movt r0, #" + dataHi
                                + "; mov r1, #1; mov r2, #1; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + dataLo + "; movt r4, #" + dataHi + "; str r0, [r4, #24]; mov r0, #0; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #1; mov x2, #1; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x11, =0x" + Long.toHexString(data.peer) + "; str w0, [x11, #24]; mov w0, #0; ldp x29, x30, [sp], #16; ret");
                type.nativesMap.put("wake()V", wake);
                // 安装处理函数：32 位 {handler,mask,flags,restorer}，64 位 {handler,flags,mask,restorer}。
                UnidbgPointer struct = data.share(0x100, 0);
                struct.setInt(8, 0);
                if (wide) {
                    struct.setLong(0, handler.peer);
                } else {
                    struct.setInt(0, (int) handler.peer);
                }
                // 主入口：安装 24 号处理函数后向自身发信号；恢复后在无界等待字上挂起。
                UnidbgPointer main = program(e,
                        "push {r4, lr}; mov r0, #24; movw r1, #" + ((data.peer + 0x100) & 0xffff)
                                + "; movt r1, #" + ((data.peer + 0x100) >>> 16) + "; mov r2, #0; mov r7, #67; svc #0"
                                + "; mov r0, #" + PID + "; mov r1, #" + PID + "; mov r2, #24; mov r7, #268; svc #0"
                                + "; movw r0, #" + ((int) ((data.peer + 0x40) & 0xffff)) + "; movt r0, #" + ((data.peer + 0x40) >>> 16)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; mov x0, #24; ldr x1, =0x" + Long.toHexString(data.peer + 0x100)
                                + "; mov x2, #0; mov x8, #134; svc #0"
                                + "; mov x0, #" + PID + "; mov x1, #" + PID + "; mov x2, #24; mov x8, #131; svc #0"
                                + "; ldr x0, =0x" + Long.toHexString(data.peer + 0x40)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x29, x30, [sp], #16; ret");
                Number early = e.eFunc(main.peer);
                assertNull("信号帧等待中主入口应挂起返回", early);
                assertEquals(1, d.getTaskCount());
                assertEquals(0, data.getInt(16));  // 处理函数尚未完成
                assertEquals(0, data.getInt(24));  // 尚未发生唤醒
                // 宿主投递唤醒回调：由来宾代码的 SYS_futex FUTEX_WAKE 命中等待中的信号帧。
                int wakeTid = type.postStaticJniMethod(e, "wake()V");
                assertTrue(wakeTid > 0);
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(1, data.getInt(24));  // 来宾唤醒计数恰为一位
                assertEquals(0, data.getInt(8));   // 处理函数恢复后取得 futex 结果 0
                assertEquals(1, data.getInt(16));  // 处理函数完成一次
                assertEquals(1, d.getTaskCount()); // 主任务仍在等待字上挂起
                // 外部确认唤醒主任务：resume 返回 71，任务清零。
                UnidbgPointer waitWord = UnidbgPointer.pointer(e, data.peer + 0x40);
                Task mainTask = d.findTask(e.getPid());
                assertNotNull(mainTask);
                assertTrue(((FutexWaiter) mainTask.getWaiter()).wakeUp(waitWord));
                Number result = d.resume();
                assertNotNull("主任务应恢复并返回结果", result);
                assertEquals(71, result.intValue());
                assertEquals(0, d.getTaskCount());
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                System.out.println(e.getPointerSize() * 8 + " 位：信号帧挂起等待，由来宾 SYS_futex FUTEX_WAKE 唤醒后完成，主任务恢复返回 71，任务清零");
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void exitGroupCleansActiveCallbackAndWaitingMain() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide, PID);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("demo/Exit");
                StringObject network = new StringObject(vm, "network-exit");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                int[] postTid = {0};
                UnidbgPointer request = service(e, current -> {
                    postTid[0] = type.postStaticJniMethod(e, "bye(Ljava/lang/Object;)V", network);
                    return data.peer;
                });
                // 回调任务：在等待字上挂起，被唤醒后自行执行 SYS_exit_group。
                UnidbgPointer callback = program(e,
                        "push {r4, lr}; movw r0, #" + ((int) ((data.peer + 0x40) & 0xffff)) + "; movt r0, #" + ((data.peer + 0x40) >>> 16)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; mov r0, #42; mov r7, #248; svc #0; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x0, =0x" + Long.toHexString(data.peer + 0x40)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; mov x0, #42; mov x8, #94; svc #0; mov x0, #0; ret");
                type.nativesMap.put("bye(Ljava/lang/Object;)V", callback);
                // 主入口：登记请求后在无界等待字上挂起。
                UnidbgPointer main = program(e,
                        "push {r4, lr}; blx r0; movw r0, #" + ((int) (data.peer & 0xffff)) + "; movt r0, #" + ((data.peer >>> 16))
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; blr x0; ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x19, x30, [sp], #16; ret");
                assertNull("主入口应挂起等待", e.eFunc(main.peer, wide ? (Number) request.peer : (int) request.peer));
                assertEquals(2, d.getTaskCount()); // 等待中的主任务 + 挂起的回调任务
                // 宿主唤醒回调任务：其来宾代码执行 exit_group，进程在调度边界统一清理。
                Task active = d.findTask(postTid[0]);
                assertNotNull(active);
                assertTrue(((FutexWaiter) active.getWaiter()).wakeUp(UnidbgPointer.pointer(e, data.peer + 0x40)));
                try {
                    d.runThreads(1, TimeUnit.SECONDS);
                    fail("exit_group 应报告进程退出");
                } catch (ProcessExitException exit) {
                    ProcessState state = exit.getProcessState();
                    assertTrue(state.isExited());
                    assertEquals(0, state.getSignal());
                    assertEquals(42, state.getExitCode());
                    assertNull("显式退出没有引擎故障证据", state.getNativeFault());
                }
                assertEquals(0, d.getTaskCount());
                assertNull("回调帧销毁后 network 局部引用应清理", vm.getObject(network.hashCode()));
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                // 后续调用明确拒绝，且不重复清理。
                try {
                    d.runThreads(1, TimeUnit.SECONDS);
                    fail("进程退出后 runThreads 应明确拒绝");
                } catch (ProcessExitException expected) {
                    assertEquals(42, expected.getProcessState().getExitCode());
                }
                try {
                    e.eFunc(main.peer, wide ? (Number) request.peer : (int) request.peer);
                    fail("进程退出后新主入口应明确拒绝");
                } catch (ProcessExitException expected) {
                    assertEquals(42, expected.getProcessState().getExitCode());
                }
                assertEquals(0, d.getTaskCount());
                System.out.println(e.getPointerSize() * 8 + " 位：exit_group 清理活动回调与等待主任务，状态码 42，任务清零，后续调用明确拒绝");
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void blockedSignalStaysQueuedUntilUnblock() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide, PID);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                // data 布局：+0x000 sigaction、+0x100 掩码字、+0x200 待决输出、
                // +0x300 记录（标记/屏蔽期间标记/解除后标记）、+0x400 与 +0x410 掩码读回。
                UnidbgPointer handler = program(e,
                        "push {r4, lr}; movw r4, #" + lo(data.peer + 0x300) + "; movt r4, #" + hi(data.peer + 0x300)
                                + "; ldr r0, [r4]; add r0, r0, #1; str r0, [r4]; mov r0, #1; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x11, =0x" + Long.toHexString(data.peer + 0x300)
                                + "; ldr w0, [x11]; add w0, w0, #1; str w0, [x11]; mov w0, #1; ldp x29, x30, [sp], #16; ret");
                UnidbgPointer struct = data.share(0x0, 0);
                struct.setInt(8, 0); // flags
                if (wide) {
                    struct.setLong(0, handler.peer);
                } else {
                    struct.setInt(0, (int) handler.peer);
                }
                // 屏蔽 24 与 25 两位；解除只用 0x110 的单独 24 位，使"投递时掩码"与"原屏蔽掩码"可区分。
                if (wide) {
                    data.setLong(0x100, (1L << 23) | (1L << 24));
                    data.setLong(0x110, 1L << 23);
                } else {
                    data.setInt(0x100, (1 << 23) | (1 << 24));
                    data.setInt(0x110, 1 << 23);
                }
                // 主入口：装处理器 → 屏蔽 → 发信号 → 让出（不得投递）→ 解除屏蔽（触发投递）→
                // 读待决与恢复后的掩码 → 返回 71。
                UnidbgPointer main = program(e,
                        "push {r4, lr}; mov r0, #24; movw r1, #" + lo(data.peer) + "; movt r1, #" + hi(data.peer)
                                + "; mov r2, #0; mov r7, #67; svc #0"
                                + "; mov r0, #0; movw r1, #" + lo(data.peer + 0x100) + "; movt r1, #" + hi(data.peer + 0x100)
                                + "; mov r2, #0; mov r7, #175; svc #0"
                                + "; mov r0, #" + PID + "; mov r1, #" + PID + "; mov r2, #24; mov r7, #268; svc #0"
                                + "; mov r7, #158; svc #0"
                                + "; movw r4, #" + lo(data.peer + 0x300) + "; movt r4, #" + hi(data.peer + 0x300)
                                + "; ldr r5, [r4]; str r5, [r4, #4]"
                                + "; mov r0, #1; movw r1, #" + lo(data.peer + 0x110) + "; movt r1, #" + hi(data.peer + 0x110)
                                + "; movw r2, #" + lo(data.peer + 0x400) + "; movt r2, #" + hi(data.peer + 0x400)
                                + "; mov r7, #175; svc #0"
                                + "; movw r0, #" + lo(data.peer + 0x200) + "; movt r0, #" + hi(data.peer + 0x200)
                                + "; mov r7, #176; svc #0"
                                + "; ldr r5, [r4]; str r5, [r4, #8]"
                                + "; mov r0, #1; movw r1, #" + lo(data.peer + 0x110) + "; movt r1, #" + hi(data.peer + 0x110)
                                + "; movw r2, #" + lo(data.peer + 0x410) + "; movt r2, #" + hi(data.peer + 0x410)
                                + "; mov r7, #175; svc #0"
                                + "; mov r0, #71; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; mov x0, #24; ldr x1, =0x" + Long.toHexString(data.peer)
                                + "; mov x2, #0; mov x8, #134; svc #0"
                                + "; mov x0, #0; ldr x1, =0x" + Long.toHexString(data.peer + 0x100)
                                + "; mov x2, #0; mov x8, #135; svc #0"
                                + "; mov x0, #" + PID + "; mov x1, #" + PID + "; mov x2, #24; mov x8, #131; svc #0"
                                + "; mov x8, #124; svc #0"
                                + "; ldr x11, =0x" + Long.toHexString(data.peer + 0x300)
                                + "; ldr w0, [x11]; str w0, [x11, #4]"
                                + "; mov x0, #1; ldr x1, =0x" + Long.toHexString(data.peer + 0x110)
                                + "; ldr x2, =0x" + Long.toHexString(data.peer + 0x400)
                                + "; mov x8, #135; svc #0"
                                + "; ldr x0, =0x" + Long.toHexString(data.peer + 0x200) + "; mov x8, #136; svc #0"
                                + "; ldr w0, [x11]; str w0, [x11, #8]"
                                + "; mov x0, #1; ldr x1, =0x" + Long.toHexString(data.peer + 0x110)
                                + "; ldr x2, =0x" + Long.toHexString(data.peer + 0x410)
                                + "; mov x8, #135; svc #0"
                                + "; mov x0, #71; ldp x29, x30, [sp], #16; ret");
                Number result = e.eFunc(main.peer);
                assertNotNull("解除屏蔽后主入口应完成", result);
                assertEquals(71, result.intValue());
                assertEquals(0, data.getInt(0x304));    // 屏蔽期间让出后仍未执行
                assertEquals(1, data.getInt(0x308));    // 解除屏蔽后仅执行一次
                assertEquals(1, data.getInt(0x300));
                assertEquals(0, data.getInt(0x200));    // 第一次实际投递已清待决位
                assertEquals((1 << 23) | (1 << 24), wide ? data.getLong(0x400) : data.getInt(0x400)); // 解除屏蔽调用时掩码为两位
                assertEquals(1 << 24, wide ? data.getLong(0x410) : data.getInt(0x410)); // 处理完成后恢复到投递时掩码（仅剩 25）
                assertEquals(0, d.getTaskCount());
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                System.out.println(e.getPointerSize() * 8 + " 位：屏蔽信号入队不投递，解除屏蔽后仅执行一次，掩码与待决恢复");
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void deliveredSignalInterruptsWaiterWithEintrOrSaRestart() throws Exception {
        for (boolean wide : WIDTHS) {
            // 无 SA_RESTART：主任务 futex 等待被投递信号打断，返回 -EINTR 而非假成功或永久等待。
            try (AndroidEmulator e = create(wide, PID)) {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                UnidbgPointer handler = program(e,
                        "push {r4, lr}; movw r4, #" + lo(data.peer + 0x200) + "; movt r4, #" + hi(data.peer + 0x200)
                                + "; ldr r0, [r4]; add r0, r0, #1; str r0, [r4]; mov r0, #1; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x11, =0x" + Long.toHexString(data.peer + 0x200)
                                + "; ldr w0, [x11]; add w0, w0, #1; str w0, [x11]; mov w0, #1; ldp x29, x30, [sp], #16; ret");
                UnidbgPointer struct = data.share(0x0, 0);
                struct.setInt(8, 0); // 无 SA_RESTART
                if (wide) {
                    struct.setLong(0, handler.peer);
                } else {
                    struct.setInt(0, (int) handler.peer);
                }
                UnidbgPointer main = program(e,
                        "push {r4, lr}; mov r0, #24; movw r1, #" + lo(data.peer) + "; movt r1, #" + hi(data.peer)
                                + "; mov r2, #0; mov r7, #67; svc #0"
                                + "; movw r0, #" + lo(data.peer + 0x100) + "; movt r0, #" + hi(data.peer + 0x100)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + lo(data.peer + 0x200) + "; movt r4, #" + hi(data.peer + 0x200)
                                + "; str r0, [r4, #16]; ldr r0, [r4, #20]; add r0, r0, #1; str r0, [r4, #20]"
                                + "; mov r0, #71; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; mov x0, #24; ldr x1, =0x" + Long.toHexString(data.peer)
                                + "; mov x2, #0; mov x8, #134; svc #0"
                                + "; ldr x0, =0x" + Long.toHexString(data.peer + 0x100)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x11, =0x" + Long.toHexString(data.peer + 0x200)
                                + "; str w0, [x11, #16]; ldr w1, [x11, #20]; add w1, w1, #1; str w1, [x11, #20]"
                                + "; mov w0, #71; ldp x29, x30, [sp], #16; ret");
                UnidbgPointer send = program(e,
                        "mov r0, #" + PID + "; mov r1, #" + PID + "; mov r2, #24; mov r7, #268; svc #0; bx lr",
                        "mov x0, #" + PID + "; mov x1, #" + PID + "; mov x2, #24; mov x8, #131; svc #0; ret");
                assertNull("主任务应挂起在无界等待", e.eFunc(main.peer));
                assertEquals(1, d.getTaskCount());
                assertEquals(0, data.getInt(0x200));
                // 另一个线程发信号：处理函数执行一次，主任务被打断的 futex 返回 -EINTR。
                d.addThread(new MarshmallowThread(e, send, e.getMemory().mmap(4096, 3), null, WORKER));
                d.runThreads(1, TimeUnit.SECONDS);
                // 主任务先完成返回，发信线程的收尾指令在空闲时另行排空。
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                assertEquals(1, data.getInt(0x200));            // 处理函数恰好执行一次
                assertEquals(-UnixEmulator.EINTR, data.getInt(0x210)); // futex 返回 -EINTR
                assertEquals(1, data.getInt(0x214));            // 主任务完成一次
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
            }
            // 有 SA_RESTART：同一无界等待按原指令重试，继续等待直至显式唤醒。
            try (AndroidEmulator e = create(wide, PID)) {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                UnidbgPointer handler = program(e,
                        "push {r4, lr}; movw r4, #" + lo(data.peer + 0x200) + "; movt r4, #" + hi(data.peer + 0x200)
                                + "; ldr r0, [r4]; add r0, r0, #1; str r0, [r4]; mov r0, #1; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x11, =0x" + Long.toHexString(data.peer + 0x200)
                                + "; ldr w0, [x11]; add w0, w0, #1; str w0, [x11]; mov w0, #1; ldp x29, x30, [sp], #16; ret");
                UnidbgPointer struct = data.share(0x0, 0);
                struct.setInt(8, (int) 0x10000000L); // SA_RESTART
                if (wide) {
                    struct.setLong(0, handler.peer);
                } else {
                    struct.setInt(0, (int) handler.peer);
                }
                UnidbgPointer main = program(e,
                        "push {r4, lr}; mov r0, #24; movw r1, #" + lo(data.peer) + "; movt r1, #" + hi(data.peer)
                                + "; mov r2, #0; mov r7, #67; svc #0"
                                + "; movw r0, #" + lo(data.peer + 0x100) + "; movt r0, #" + hi(data.peer + 0x100)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + lo(data.peer + 0x200) + "; movt r4, #" + hi(data.peer + 0x200)
                                + "; str r0, [r4, #16]; ldr r0, [r4, #20]; add r0, r0, #1; str r0, [r4, #20]"
                                + "; mov r0, #71; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; mov x0, #24; ldr x1, =0x" + Long.toHexString(data.peer)
                                + "; mov x2, #0; mov x8, #134; svc #0"
                                + "; ldr x0, =0x" + Long.toHexString(data.peer + 0x100)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x11, =0x" + Long.toHexString(data.peer + 0x200)
                                + "; str w0, [x11, #16]; ldr w1, [x11, #20]; add w1, w1, #1; str w1, [x11, #20]"
                                + "; mov w0, #71; ldp x29, x30, [sp], #16; ret");
                UnidbgPointer send = program(e,
                        "mov r0, #" + PID + "; mov r1, #" + PID + "; mov r2, #24; mov r7, #268; svc #0; bx lr",
                        "mov x0, #" + PID + "; mov x1, #" + PID + "; mov x2, #24; mov x8, #131; svc #0; ret");
                assertNull("主任务应挂起在无界等待", e.eFunc(main.peer));
                d.addThread(new MarshmallowThread(e, send, e.getMemory().mmap(4096, 3), null, WORKER));
                d.runThreads(1, TimeUnit.SECONDS);
                // SA_RESTART 重试原指令：处理函数执行一次后主任务继续等待，没有假成功也没有永久卡死。
                assertEquals(1, d.getTaskCount());
                assertEquals(1, data.getInt(0x200));
                assertEquals(0, data.getInt(0x214));   // futex 尚未返回
                // 显式唤醒：等待中的 futex 返回 0，主任务完成。
                UnidbgPointer waitWord = UnidbgPointer.pointer(e, data.peer + 0x100);
                Task mainTask = d.findTask(e.getPid());
                assertNotNull(mainTask);
                assertTrue(((FutexWaiter) mainTask.getWaiter()).wakeUp(waitWord));
                Number result = d.resume();
                assertNotNull("显式唤醒后主任务应返回", result);
                assertEquals(71, result.intValue());
                assertEquals(0, d.getTaskCount());
                assertEquals(1, data.getInt(0x200));   // 处理函数仍只执行一次
                assertEquals(1, data.getInt(0x214));   // 主任务完成一次
                assertEquals(0, data.getInt(0x210));   // 唤醒后 futex 返回 0
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
            }
        }
    }
}
