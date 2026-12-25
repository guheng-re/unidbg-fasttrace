package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.Arm64Svc;
import com.github.unidbg.arm.ArmSvc;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.linux.thread.MarshmallowThread;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadDispatcher;
import keystone.Keystone;
import keystone.KeystoneArchitecture;
import keystone.KeystoneMode;
import org.junit.Test;
import unicorn.Arm64Const;
import unicorn.ArmConst;

import java.util.concurrent.TimeUnit;
import java.util.function.ToLongFunction;

import static org.junit.Assert.*;

/** 只使用自建指令和本地服务，验证实际调度及系统调用，不依赖外部应用。 */
public class JniCallbackTaskTest {
    private static final String EVENT = "event(ILjava/lang/Object;Ljava/lang/Object;)V";
    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator emulator = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        emulator.getSyscallHandler().setEnableThreadDispatcher(true);
        return emulator;
    }

    static UnidbgPointer program(Emulator<?> emulator, String arm, String arm64) {
        boolean wide = emulator.is64Bit();
        UnidbgPointer code = emulator.getMemory().mmap(4096, 7);
        try (Keystone assembler = new Keystone(wide ? KeystoneArchitecture.Arm64 : KeystoneArchitecture.Arm,
                wide ? KeystoneMode.LittleEndian : KeystoneMode.Arm)) {
            code.write(assembler.assemble(wide ? arm64 : arm).getMachineCode());
        }
        return code;
    }

    static UnidbgPointer service(Emulator<?> e, ToLongFunction<Emulator<?>> action) {
        return e.getSvcMemory().registerSvc(e.is64Bit() ? new Arm64Svc() {
            @Override public long handle(Emulator<?> current) { return action.applyAsLong(current); }
        } : new ArmSvc() {
            @Override public long handle(Emulator<?> current) { return action.applyAsLong(current); }
        });
    }

    static long tls(Emulator<?> e) {
        return e.getBackend().reg_read(e.is64Bit() ? Arm64Const.UC_ARM64_REG_TPIDR_EL0 : ArmConst.UC_ARM_REG_C13_C0_3)
                .longValue() & (e.is64Bit() ? -1L : 0xffffffffL);
    }

    @Test public void configuredMainTidDoesNotReplaceWorkerAndCallbackIds() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
            TraceEnvironmentConfig config = TraceEnvironmentConfig.parse("{\"process\":{\"pid\":12345,\"tid\":12346}}");
            try (AndroidEmulator e = builder.setEnvironmentConfig(config).addBackendFactory(new Unicorn2Factory(true)).build()) {
                e.getSyscallHandler().setEnableThreadDispatcher(true);
                e.setStrictExecution(true);
                BaseVM vm = (BaseVM) e.createDalvikVM();
                AbstractJni jni = new AbstractJni() {};
                vm.setJni(jni);
                DvmClass process = vm.resolveClass("android/os/Process");
                int[] ids = new int[2];
                UnidbgPointer capture = service(e, current -> {
                    ids[0] = current.getContext().getIntArg(0);
                    ids[1] = jni.callStaticIntMethod(vm, process, "android/os/Process->myTid()I", (VarArg) null);
                    return 0;
                });
                // 先在来宾中读取线程号，再在同一任务中查询框架返回值。
                UnidbgPointer probe = program(e,
                        "mov r7, #224; svc #0; movw r1, #" + (capture.peer & 65535)
                                + "; movt r1, #" + (capture.peer >>> 16) + "; bx r1",
                        "mov x8, #178; svc #0; ldr x1, =0x" + Long.toHexString(capture.peer) + "; br x1");
                e.eFunc(probe.peer);
                assertArrayEquals(new int[]{12346, 12346}, ids);
                ThreadDispatcher dispatcher = e.getThreadDispatcher();
                dispatcher.addThread(new MarshmallowThread(e, probe, e.getMemory().mmap(4096, 3), null, 987));
                dispatcher.runThreads(1, TimeUnit.SECONDS);
                assertArrayEquals(new int[]{987, 987}, ids);
                DvmClass type = vm.resolveClass("test/Callbacks");
                type.nativesMap.put(EVENT, probe);
                int tid = type.postStaticJniMethod(e, EVENT, 0, null, null);
                assertNotEquals(12346, tid);
                dispatcher.runThreads(1, TimeUnit.SECONDS);
                assertArrayEquals(new int[]{tid, tid}, ids);
                e.eFunc(probe.peer);
                assertArrayEquals(new int[]{12346, 12346}, ids);
            }
        }
    }

    @Test public void ordinaryWorkerCannotLeakRegistersIntoNextHostCall() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                UnidbgPointer readSp = program(e, "mov r0, sp; bx lr", "mov x0, sp; ret");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                long before = e.eFunc(readSp.peer).longValue() & (wide ? -1L : 0xffffffffL);
                long mainTls = tls(e);
                ThreadDispatcher d = e.getThreadDispatcher();
                d.addThread(new MarshmallowThread(e, program(e, "str sp, [r0]; bx lr", "mov x1, sp; str x1, [x0]; ret"), data, null, 987));
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                assertNotEquals(before, data.getPointer(0).peer);
                assertEquals(before, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                assertEquals(before, e.eFunc(readSp.peer).longValue() & (wide ? -1L : 0xffffffffL));
            }
        }
    }

    @Test public void callbackPostedInServiceWakesOriginalWaiterExactlyOnce() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/Callbacks");
                DvmObject<?> event = type.newObject("event"), parent = type.newObject("parent");
                int parentId = vm.addLocalObject(parent);
                vm.throwException(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                int[] runs = new int[2];
                UnidbgPointer probe = service(e, current -> {
                    runs[1]++;
                    RegisterContext ctx = current.getContext();
                    assertTrue(d.findTask(e.getPid()).getWaiter() instanceof FutexWaiter);
                    assertSame(type, vm.getObject(ctx.getIntArg(1)));
                    assertEquals(42, ctx.getIntArg(2));
                    assertSame(event, vm.getObject(ctx.getIntArg(3)));
                    assertEquals(0, ctx.getIntArg(4));
                    assertNull(vm.getObject(parentId));
                    assertNull(vm.pendingException());
                    assertNotEquals(mainTls, tls(e));
                    assertNotEquals(mainSp, ctx.getStackPointer().peer);
                    return data.peer;
                });
                // 唤醒操作自身会让出执行权，回调必须能够从系统调用之后继续。
                UnidbgPointer callback = program(e,
                        "push {r4, lr}; movw r4, #" + (probe.peer & 65535) + "; movt r4, #" + (probe.peer >>> 16)
                        + "; blx r4; mov r4, r0; mov r1, #1; mov r2, #1; mov r7, #240; svc #0; str r0, [r4, #4]; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; ldr x19, =0x" + Long.toHexString(probe.peer)
                        + "; blr x19; mov x19, x0; mov x1, #1; mov x2, #1; mov x8, #98; svc #0; str w0, [x19, #4]; ldp x19, x30, [sp], #16; ret");
                type.nativesMap.put(EVENT, callback);
                UnidbgPointer post = service(e, current -> {
                    runs[0]++;
                    assertTrue(e.isRunning());
                    try { type.callStaticJniMethod(e, EVENT, 42, event, null); fail("同步重入应被拒绝"); }
                    catch (IllegalStateException expected) { assertSame(parent, vm.getObject(parentId)); }
                    int id = type.postStaticJniMethod(e, EVENT, 42, event, null);
                    assertNotNull(d.findTask(id));
                    assertEquals(0, runs[1]);
                    assertSame(parent, vm.getObject(parentId));
                    return data.peer;
                });
                UnidbgPointer main = program(e,
                        "push {r4, lr}; blx r0; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; blr x0; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x19, x30, [sp], #16; ret");
                assertEquals(71, e.eFunc(main.peer, wide ? (Number) post.peer : (int) post.peer).intValue());
                assertSame(parent, vm.getObject(parentId));
                assertSame(parent, vm.pendingException());
                d.runThreads(1, TimeUnit.SECONDS);
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(1, data.getInt(4));
                assertArrayEquals(new int[] {1, 1}, runs);
                assertEquals(0, d.getTaskCount());
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                assertNull(vm.getObject(event.hashCode()));
            }
        }
    }

    @Test public void instanceCallbacksKeepTheirArgumentsAndRunInOrder() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/Handler");
                DvmObject<?> receiver = type.newObject("receiver");
                String method = "handle(IJ)V";
                int[] calls = {0};
                type.nativesMap.put(method, service(e, current -> {
                    RegisterContext ctx = current.getContext();
                    assertSame(receiver, vm.getObject(ctx.getIntArg(1)));
                    assertEquals(++calls[0], ctx.getIntArg(2));
                    assertEquals(0x1122334455667788L, wide ? ctx.getLongArg(3) : ctx.getStackPointer().getLong(0));
                    return 0;
                }));
                int first = receiver.postJniMethod(e, method, 1, 0x1122334455667788L);
                int second = receiver.postJniMethod(e, method, 2, 0x1122334455667788L);
                assertNotEquals(first, second);
                e.getThreadDispatcher().runThreads(1, TimeUnit.SECONDS);
                assertEquals(2, calls[0]);
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            }
        }
    }

    @Test public void failureIsNotZeroAndDoesNotLeaveARetryOrWorkerStack() throws Exception {
        try (AndroidEmulator e = create(true)) {
            DvmClass type = e.createDalvikVM().resolveClass("test/Failure");
            ThreadDispatcher d = e.getThreadDispatcher();
            long sp = e.getContext().getStackPointer().peer, mainTls = tls(e);
            UnidbgPointer fault = service(e, current -> { throw new IllegalArgumentException("测试错误"); });
            type.nativesMap.put("fail()V", fault);
            type.postStaticJniMethod(e, "fail()V");
            try { d.runThreads(1, TimeUnit.SECONDS); fail("异步错误不应被吞掉"); }
            catch (IllegalArgumentException expected) { assertEquals("测试错误", expected.getMessage()); }
            assertEquals(0, d.getTaskCount());
            assertEquals(sp, e.getContext().getStackPointer().peer);
            assertEquals(mainTls, tls(e));
            e.setStrictExecution(true);
            try { e.eFunc(fault.peer); fail("严格模式不能吞掉执行错误"); }
            catch (IllegalArgumentException expected) { assertEquals("测试错误", expected.getMessage()); }
            assertEquals(0, d.getTaskCount());
            assertEquals(0, e.eFunc(service(e, current -> 0).peer).intValue());
        }
    }

    @Test public void unrelatedCallbackCannotWakeTheParentOrLeakItsThreadState() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                DvmClass type = e.createDalvikVM().resolveClass("test/Unrelated");
                UnidbgPointer wait = program(e,
                        "mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; bx lr",
                        "mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; ret");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                long mainTls = tls(e), mainSp = e.getContext().getStackPointer().peer;
                ThreadDispatcher d = e.getThreadDispatcher();
                type.nativesMap.put("noop()V", program(e, "bx lr", "ret"));
                type.postStaticJniMethod(e, "noop()V");
                assertNull(e.eFunc(wait.peer, wide ? (Number) data.peer : (int) data.peer));
                assertEquals(1, d.getTaskCount());
                assertEquals(mainTls, tls(e));
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                FutexWaiter waiter = (FutexWaiter) d.findTask(e.getPid()).getWaiter();
                assertFalse(waiter.canDispatch());
                assertTrue(waiter.wakeUp(data));
                assertEquals(0, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
            }
        }
    }

    @Test public void invalidCallbacksAreRejectedBeforeQueuing() throws Exception {
        try (AndroidEmulator e = create(true)) {
            DvmClass type = e.createDalvikVM().resolveClass("test/Invalid");
            type.nativesMap.put(EVENT, program(e, "bx lr", "ret"));
            for (String bad : new String[] { "event(I;Ljava/lang/Object;Ljava/lang/Object;)V",
                    "event(ILjava/lang/Object;Ljava/lang/Object;)I", "missing(ILjava/lang/Object;Ljava/lang/Object;)V" }) {
                try { type.postStaticJniMethod(e, bad, 42, null, null); fail("不合法的回调被加入了队列"); }
                catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains(bad)); }
            }
            try { type.postStaticJniMethod(e, EVENT, 42); fail("不能遗漏参数"); }
            catch (IllegalArgumentException expected) { assertTrue(expected.getMessage().contains(EVENT)); }
            e.getSyscallHandler().setEnableThreadDispatcher(false);
            try { type.postStaticJniMethod(e, EVENT, 42, null, null); fail("没有启用调度"); }
            catch (IllegalStateException expected) { assertTrue(expected.getMessage().contains("线程调度")); }
            assertEquals(0, e.getThreadDispatcher().getTaskCount());
        }
    }

    @Test public void callbackFailureLeavesOnlyTheOriginalWaiterAndPreservesItsException() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/Throwing");
                DvmObject<?> original = type.newObject("original");
                vm.throwException(original);
                long mainTls = tls(e), mainSp = e.getContext().getStackPointer().peer;
                int[] runs = {0};
                type.nativesMap.put("throwing()V", service(e, current -> {
                    runs[0]++;
                    vm.throwException(type.newObject("error"));
                    return 0;
                }));
                ThreadDispatcher d = e.getThreadDispatcher();
                UnidbgPointer wait = program(e,
                        "mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; mov r0, #33; bx lr",
                        "mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; mov x0, #33; ret");
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                type.postStaticJniMethod(e, "throwing()V");
                try { e.eFunc(wait.peer, wide ? (Number) data.peer : (int) data.peer); fail("回调异常必须向宿主报告"); }
                catch (IllegalStateException expected) { assertTrue(expected.getMessage().contains("throwing()V")); }
                assertSame(original, vm.pendingException());
                assertEquals(mainTls, tls(e));
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertEquals(33, d.resume().intValue());
                assertEquals(1, runs[0]);
                assertEquals(0, d.getTaskCount());
            }
        }
    }
}
