package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.Module;
import com.github.unidbg.Symbol;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.android.AndroidResolver;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.Task;
import com.github.unidbg.thread.ThreadDispatcher;
import com.github.unidbg.thread.Waiter;
import com.sun.jna.Pointer;
import org.junit.Test;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** 真实 libc pthread_create 工作线程调用 JNI 并登记异步回调；验证帧隔离、join 唤醒、任务清理与重复运行。
 * 工作线程全部由样本库内部创建并自行 Attach/Detach 线程环境，宿主不直接构造线程任务替代 pthread_create。
 * 第 5 条为挂起/恢复等效验证：非空工作帧在外部确认唤醒后由 resume 恢复原线程，不重跑主入口（目标无逆向检查点引擎）。 */
public class NativePthreadJniTest {
    private static final int PID = 31321;
    private static final int ROUNDS = 3;
    private static final int YIELDS = 8;
    private static final int FAIL_SEED = -777;
    private static final int VERIFY_SEED = 999;
    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        TraceEnvironmentConfig config = TraceEnvironmentConfig.parse("{\"process\":{\"pid\":" + PID + ",\"tid\":" + PID + "}}");
        AndroidEmulator e = builder.setEnvironmentConfig(config).addBackendFactory(new Unicorn2Factory(true)).build();
        e.getMemory().setLibraryResolver(new AndroidResolver(23));
        e.getSyscallHandler().setEnableThreadDispatcher(true);
        e.setStrictExecution(true);
        return e;
    }

    private static Module load(AndroidEmulator e) {
        File file = new File("src/test/resources/reverse-threads/" + (e.is64Bit() ? "arm64-v8a" : "armeabi-v7a") + "/libreverse_threads.so");
        assertTrue("请先构建线程样本共享库: " + file, file.isFile());
        return e.getMemory().load(file, false);
    }

    private static UnidbgPointer function(Emulator<?> e, Module module, String name) {
        Symbol symbol = module.findSymbolByName(name, false);
        assertNotNull("缺少符号: " + name, symbol);
        return UnidbgPointer.pointer(e, symbol.getAddress() & ~1L);
    }

    private static int tid(Emulator<?> e) {
        Object task = e.get(Task.TASK_KEY);
        return task instanceof Task ? ((Task) task).getId() : 0;
    }

    /** 一套完整测试装置：模拟器、虚拟机、宿主 JNI 实现、样本库与回调登记。 */
    private static final class Fixture implements AutoCloseable {
        final AndroidEmulator e;
        final BaseVM vm;
        final DvmClass type;
        final DvmObject<?> shared;
        final DvmObject<?> probe;
        final Module module;
        final UnidbgPointer entry;
        final UnidbgPointer entryFutex;
        final List<Integer> callTids = new ArrayList<>();
        final long sp;
        final long mainTls;

        Fixture(boolean wide, boolean failProbe) {
            e = create(wide);
            vm = (BaseVM) e.createDalvikVM();
            type = vm.resolveClass("test/Threads");
            shared = type.newObject("shared");
            probe = type.newObject("probe-target");
            // 合法全局引用：共享对象与探针对象对主线程和全部工作线程可见。
            vm.addGlobalObject(shared);
            vm.addGlobalObject(probe);
            module = load(e);
            entry = function(e, module, "trace_threads_run");
            entryFutex = function(e, module, "trace_threads_futex_run");
            type.nativesMap.put("notify(II)V", function(e, module, "trace_threads_notify"));
            vm.setJni(new AbstractJni() {
                @Override public int callIntMethod(BaseVM current, DvmObject<?> dvmObject, DvmMethod method, VarArg args) {
                    callTids.add(tid(e));
                    if ("getId".equals(method.getMethodName())) {
                        // 当前线程帧内的 JNI 局部引用，线程退出时必须清理。
                        current.addLocalObject(type.newObject("call-local"));
                        return args.getIntArg(0) + 5;
                    }
                    if ("probe".equals(method.getMethodName())) {
                        if (failProbe && args.getIntArg(0) == FAIL_SEED) { throw new IllegalArgumentException("工作线程探针失败"); }
                        // 待定异常只落在当前工作线程帧。
                        current.throwException(type.newObject("worker-error"));
                        return 0;
                    }
                    if ("verify".equals(method.getMethodName())) {
                        // 主线程验证调用：不建局部引用，返回确定值。
                        return args.getIntArg(0) + 5;
                    }
                    throw new IllegalStateException("未预期的 JNI 方法: " + method.getSignature());
                }

                @Override public void callVoidMethod(BaseVM current, DvmObject<?> dvmObject, DvmMethod method, VarArg args) {
                    callTids.add(tid(e));
                    // 只登记异步回调（入队），不在服务内重入当前模拟；参数原样传给回调。
                    type.postStaticJniMethod(e, "notify(II)V", args.getIntArg(0), args.getIntArg(1));
                }
            });
            sp = e.getContext().getStackPointer().peer;
            mainTls = JniCallbackTaskTest.tls(e);
        }

        Pointer state() { return module.findSymbolByName("trace_thread_state", false).createPointer(e); }

        Pointer wakeWord() { return module.findSymbolByName("trace_thread_wake", false).createPointer(e); }

        Number run(int aSeed, int bSeed, int mode) {
            long env = UnidbgPointer.nativeValue(vm.getJNIEnv());
            int sharedHash = shared.hashCode();
            int probeHash = probe.hashCode();
            int classHash = type.hashCode();
            return e.is64Bit()
                    ? e.eFunc(entry.peer, env, sharedHash & 0xffffffffL, probeHash & 0xffffffffL,
                            classHash & 0xffffffffL, (long) aSeed, (long) bSeed, (long) mode)
                    : e.eFunc(entry.peer, (int) env, sharedHash, probeHash, classHash, aSeed, bSeed, mode);
        }

        Number runFutex(int seed) {
            long env = UnidbgPointer.nativeValue(vm.getJNIEnv());
            int sharedHash = shared.hashCode();
            int classHash = type.hashCode();
            return e.is64Bit()
                    ? e.eFunc(entryFutex.peer, env, sharedHash & 0xffffffffL, classHash & 0xffffffffL, (long) seed)
                    : e.eFunc(entryFutex.peer, (int) env, sharedHash, classHash, seed);
        }

        ThreadDispatcher dispatcher() { return e.getThreadDispatcher(); }

        @Override public void close() throws java.io.IOException { e.close(); }
    }

    @Test(timeout = 60000) public void nativePthreadWorkersWakeTheOriginalWaiterAndJoinDeterministically() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, false)) {
                for (int round = 1; round <= ROUNDS; round++) {
                    int aSeed = 10 + round;
                    int bSeed = 20 + round;
                    Number result = f.run(aSeed, bSeed, 0);
                    assertNotNull("主入口没有返回", result);
                    int expected = (aSeed + 5) * 3 + 1 + (bSeed + 5) * 5 + 2 + 1000;
                    assertEquals("第 " + round + " 轮确定结果", expected, result.intValue());
                    // 回调任务在唤醒主任务后收尾，必须有界排空。
                    f.dispatcher().runThreads(1, TimeUnit.SECONDS);
                    assertEquals(0, f.dispatcher().getTaskCount());
                    Pointer state = f.state();
                    assertEquals(round, state.getLong(0));        // 主入口每轮只执行一次
                    assertEquals(round, state.getLong(8));        // 回调只执行一次
                    assertEquals(2 * round, state.getLong(16));   // 工作线程 A 宿主 JNI 两次
                    assertEquals(2 * round, state.getLong(24));   // 工作线程 B 宿主 JNI 两次
                    assertEquals(YIELDS, state.getInt(64));       // B 让出足够次数后才退出
                    assertEquals(aSeed, state.getLong(48));       // join 收到 A 退出值
                    assertEquals(bSeed, state.getLong(56));       // join 收到 B 退出值
                    assertEquals(0, state.getInt(128));           // 主线程上下文看不到待定异常
                    assertEquals(1, state.getInt(96));            // A 看到自己的异常
                    assertTrue("A 的异常对象在释放后仍可见", state.getLong(88) != 0);
                    assertEquals(0, state.getInt(104));           // A 清除后为 0
                    assertEquals(0, state.getInt(112));           // B 在 A 持异常阻塞时检查自己帧为 0
                    assertEquals(bSeed, state.getLong(152));      // 回调参数与本轮种子一致
                    assertEquals(17, state.getLong(160));         // 回调参数标记一致
                    assertEquals(VERIFY_SEED + 5, state.getInt(136));  // 主线程验证全局引用存活
                    assertEquals(1, state.getInt(144));           // 主线程已执行 DeleteGlobalRef
                    assertEquals(f.probe.hashCode(), state.getInt(120)); // B 的全局引用句柄即探针对象
                    assertNull("工作线程 A 的局部引用应随线程退出清理", f.vm.getObject(state.getInt(72)));
                    assertNull("工作线程 B 的局部引用应随线程退出清理", f.vm.getObject(state.getInt(80)));
                    assertNotNull("探针对象的全局引用应跨轮存活", f.vm.getObject(f.probe.hashCode()));
                    assertNull(f.vm.pendingException());
                    assertEquals(f.sp, f.e.getContext().getStackPointer().peer);
                    assertEquals(f.mainTls, JniCallbackTaskTest.tls(f.e));
                    // 每轮五次宿主 JNI 调用：验证来自主线程，其余四次分属两个工作线程且各两次。
                    assertEquals(5 * round, f.callTids.size());
                    List<Integer> slice = f.callTids.subList((round - 1) * 5, round * 5);
                    assertEquals("验证调用应来自主线程上下文", PID, slice.get(4).intValue());
                    Set<Integer> workers = new HashSet<>(slice.subList(0, 4));
                    assertEquals("两个工作线程号", 2, workers.size());
                    assertFalse("工作线程号不得等于主线程号", workers.contains(PID));
                    Map<Integer, Integer> counts = new HashMap<>();
                    for (int i = 0; i < 4; i++) { counts.merge(slice.get(i), 1, Integer::sum); }
                    for (int seen : counts.values()) { assertEquals("每个工作线程各两次调用", 2, seen); }
                }
                System.out.println(e0(f) + "位：协作调度 " + ROUNDS + " 轮，pthread_create/join 与异步回调全部收敛，任务清零");
            }
        }
    }

    private static String e0(Fixture f) { return String.valueOf(f.e.getPointerSize() * 8); }

    @Test(timeout = 60000) public void preemptiveWorkersKeepTheSameDeterministicResult() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, false)) {
                f.e.getBackend().registerEmuCountHook(9);
                int aSeed = 77;
                int bSeed = 88;
                Number result = f.run(aSeed, bSeed, 0);
                assertNotNull("时间片抢占下主入口没有返回", result);
                assertEquals((aSeed + 5) * 3 + 1 + (bSeed + 5) * 5 + 2 + 1000, result.intValue());
                f.dispatcher().runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, f.dispatcher().getTaskCount());
                Pointer state = f.state();
                assertEquals(1, state.getLong(0));
                assertEquals(1, state.getLong(8));
                assertEquals(aSeed, state.getLong(48));
                assertEquals(bSeed, state.getLong(56));
                assertEquals(0, state.getInt(112));           // 交错下 B 仍看不到 A 的异常
                assertEquals(1, state.getInt(96));
                assertEquals(0, state.getInt(104));
                assertEquals(0, state.getInt(128));
                assertEquals(bSeed, state.getLong(152));      // 回调参数与本轮一致
                assertEquals(17, state.getLong(160));
                assertEquals(VERIFY_SEED + 5, state.getInt(136));
                assertEquals(1, state.getInt(144));
                assertEquals(f.sp, f.e.getContext().getStackPointer().peer);
                assertEquals(f.mainTls, JniCallbackTaskTest.tls(f.e));
                System.out.println(e0(f) + "位：时间片指令数=9 抢占交错，结果与协作调度一致");
            }
        }
    }

    @Test(timeout = 60000) public void workerHostFailureCleansItsFrameAndKeepsTheCallerIntact() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, true)) {
                Pointer state = f.state();
                try {
                    f.run(FAIL_SEED, 5, 0);
                    fail("工作线程宿主异常应上报");
                } catch (IllegalArgumentException expected) {
                    assertEquals("工作线程探针失败", expected.getMessage());
                }
                assertTrue("工作线程 A 失败前应已创建局部引用", state.getLong(72) != 0);
                assertNull("失败任务的帧应随任务销毁清理", f.vm.getObject(state.getInt(72)));
                assertNull(f.vm.pendingException());
                assertEquals(f.sp, f.e.getContext().getStackPointer().peer);
                assertEquals(f.mainTls, JniCallbackTaskTest.tls(f.e));
                // A 已销毁；主任务（等待中）与工作线程 B 仍留在调度队列。
                assertEquals(2, f.dispatcher().getTaskCount());
                System.out.println(e0(f) + "位：宿主异常按严格模式上报，失败工作线程帧已清理");
            }
        }
    }

    @Test(timeout = 60000) public void futexWakeCountsMatchWaitersAtTheSameAddress() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, false)) {
                for (int round = 1; round <= 2; round++) {
                    Number result = f.runFutex(100 + round);
                    assertNotNull("futex 计数入口没有返回", result);
                    assertEquals("第 " + round + " 轮计数结果", 110, result.intValue());
                    f.dispatcher().runThreads(1, TimeUnit.SECONDS);
                    assertEquals(0, f.dispatcher().getTaskCount());
                    Pointer state = f.state();
                    assertEquals(round, state.getLong(0));
                    assertEquals(1, state.getLong(168));      // 第一次唤醒至多一位
                    assertEquals(1, state.getLong(176));      // 第二次唤醒另一位
                    assertEquals(0, state.getLong(184));      // 没有等待者时不唤醒任何人
                    assertEquals(1, state.getInt(192));       // 工作线程 A 被唤醒并记录
                    assertEquals(1, state.getInt(200));       // 工作线程 B 被唤醒并记录
                }
                System.out.println(e0(f) + "位：同址两个等待者，计数唤醒 1/1/0，退出唤醒不越数");
            }
        }
    }

    @Test(timeout = 120000) public void blockedWorkerFramesSurviveSuspendAndResume() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, false)) {
                int aSeed = 31;
                int bSeed = 41;
                // 暂停模式：主任务等待唤醒字，A 持异常阻塞、B 阻塞在相位字；无人唤醒时主入口不返回。
                Number early = f.run(aSeed, bSeed, 1);
                assertNull("暂停模式主入口不应自行完成", early);
                assertEquals(3, f.dispatcher().getTaskCount());
                // 外部确认：唤醒前主入口只执行过一次；resume 恢复原线程后不得重跑。
                assertEquals(1, f.state().getLong(0));
                // 宿主唤醒：先置唤醒字非零，再唤醒主任务的 futex 等待者。
                Pointer wake = f.wakeWord();
                wake.setInt(0, 1);
                Task mainTask = f.dispatcher().findTask(PID);
                assertNotNull(mainTask);
                Waiter waiter = mainTask.getWaiter();
                assertTrue(waiter instanceof FutexWaiter);
                assertTrue(((FutexWaiter) waiter).wakeUp(wake));
                Number result = f.dispatcher().resume();
                assertNotNull("恢复后主入口应返回确定结果", result);
                assertEquals((aSeed + 5) * 3 + 1 + (bSeed + 5) * 5 + 2 + 1000, result.intValue());
                assertEquals(0, f.dispatcher().getTaskCount());
                Pointer state = f.state();
                assertEquals(1, state.getLong(0));            // 主入口仅一次，resume 不重跑
                assertEquals(0, state.getLong(8));            // 暂停模式不登记回调
                assertEquals(1, state.getInt(96));            // A 阻塞前看到自己的异常
                assertTrue("恢复后 A 的待定异常必须仍可取回（帧非浅层共享）", state.getLong(88) != 0);
                assertEquals(0, state.getInt(104));           // 清除后为 0
                assertEquals(0, state.getInt(112));           // B 看不到 A 的异常
                assertEquals(VERIFY_SEED + 5, state.getInt(136));
                assertEquals(1, state.getInt(144));
                assertNull(f.vm.getObject(state.getInt(72)));  // A 局部引用随退出清理
                assertNull(f.vm.getObject(state.getInt(80)));  // B 局部引用随退出清理
                assertNull(f.vm.pendingException());
                // resume 直接走调度器入口，不经过 runMainForResult 的栈点回填；
                // SP 寄存器保留来宾参数区残值属既有调度行为，框架栈跟踪以 memory.sp 为准。
                assertEquals(f.sp, f.e.getMemory().getStackPoint());
                assertEquals(f.mainTls, JniCallbackTaskTest.tls(f.e));
                System.out.println(e0(f) + "位：非空线程帧经挂起/外部确认/resume 恢复后，异常与引用状态完整收敛");
            }
        }
    }
}
