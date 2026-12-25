package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadDispatcher;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** 同步高层入口的重入与挂起语义：重入检查必须早于任何局部引用变化；挂起主任务在队列中时
 * 类型化入口给出明确诊断（含 resume 指引）而不是伪 0 或 NPE；挂起帧不被无条件清理；
 * 正常同步调用的返回值与引用清理行为保持不变；严格失败照旧清理帧并上报。 */
public class SynchronousEntryTest {

    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator emulator = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        emulator.getSyscallHandler().setEnableThreadDispatcher(true);
        return emulator;
    }

    private static int lo(long value) {
        return (int) (value & 0xffff);
    }

    private static int hi(long value) {
        return (int) (value >>> 16);
    }

    /** 无界 futex 等待后返回 33 的来宾函数：uaddr 取 data 首字。 */
    private static String waitingProgram(long data, boolean wide) {
        return wide
                ? "ldr x0, =0x" + Long.toHexString(data) + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; mov x0, #33; ret"
                : "movw r0, #" + lo(data) + "; movt r0, #" + hi(data) + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; mov r0, #33; bx lr";
    }

    /** 连续两次无界 futex 等待后返回 33：用于验证多次挂起恢复途中引用持续有效。 */
    private static String doubleWaitingProgram(long data, boolean wide) {
        return wide
                ? "ldr x0, =0x" + Long.toHexString(data) + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                        + "; ldr x0, =0x" + Long.toHexString(data + 0x100) + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                        + "; mov x0, #33; ret"
                : "movw r0, #" + lo(data) + "; movt r0, #" + hi(data) + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                        + "; movw r0, #" + lo(data + 0x100) + "; movt r0, #" + hi(data + 0x100) + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                        + "; mov r0, #33; bx lr";
    }

    /** 连续两次无界 futex 等待后返回 data+0x300 处的值：对象入口挂起恢复用返回值当作局部引用号。 */
    private static String doubleWaitingReturning(long data, boolean wide) {
        return wide
                ? "ldr x0, =0x" + Long.toHexString(data) + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                        + "; ldr x0, =0x" + Long.toHexString(data + 0x100) + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                        + "; ldr x0, =0x" + Long.toHexString(data + 0x300) + "; ldr x0, [x0]; ret"
                : "movw r0, #" + lo(data) + "; movt r0, #" + hi(data) + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                        + "; movw r0, #" + lo(data + 0x100) + "; movt r0, #" + hi(data + 0x100) + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                        + "; movw r4, #" + lo(data + 0x300) + "; movt r4, #" + hi(data + 0x300) + "; ldr r0, [r4]; bx lr";
    }

    @Test(timeout = 30000)
    public void typedEntryThatSuspendsOnItsOwnWaitDiagnosesInsteadOfNpe() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncSuspend");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                // 类型化入口自身的调用挂起：应抛含 resume 指引的诊断异常，而不是对 null 取 intValue 造成 NPE。
                type.nativesMap.put("wait()I", program(e, doubleWaitingProgram(data.peer, false), doubleWaitingProgram(data.peer, true)));
                try {
                    type.callStaticJniMethodInt(e, "wait()I");
                    fail("挂起等待的同步调用应给出诊断异常，而不是返回伪值");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起与 resume: " + expected.getMessage(),
                            expected.getMessage().contains("挂起等待") && expected.getMessage().contains("resume"));
                }
                // 挂起状态成立：主任务在队列中；调用帧与 parent 引用完整保留（未被清理）。
                assertEquals(1, d.getTaskCount());
                assertSame("挂起调用的帧引用应保留", parent, vm.getObject(parentId));
                // 挂起中的第二次类型化入口同样被拒绝，帧与任务数不受影响。
                try {
                    type.callStaticJniMethodInt(e, "wait()I");
                    fail("挂起中的第二次类型化入口应被拒绝");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起主任务: " + expected.getMessage(), expected.getMessage().contains("挂起的主任务"));
                    assertTrue("诊断应给出继续方式: " + expected.getMessage(), expected.getMessage().contains("resume"));
                }
                assertSame(parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                // 第一次唤醒：恢复后仍挂起在第二次等待，原对象引用途中保持有效。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertNull("第一次恢复后应仍在第二次等待中挂起", d.resume());
                assertSame("多次恢复途中对象引用应持续有效", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                // 第二次唤醒：恢复完成返回 33；帧引用由主任务销毁的清理动作自动释放，无需包私有清理。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(UnidbgPointer.pointer(e, data.peer + 0x100)));
                assertEquals(33, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
                assertNull("主任务销毁的清理动作应已释放帧引用", vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void suspendedMainRejectsTypedEntryWithoutClearingFrame() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncRejected");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                // 裸 eFunc 主入口挂起在无界等待；parent 引用在调用帧中。
                UnidbgPointer main = program(e, waitingProgram(data.peer, false), waitingProgram(data.peer, true));
                assertNull("无界等待无人唤醒时主入口应挂起返回 null", e.eFunc(main.peer));
                assertEquals(1, d.getTaskCount());
                assertSame(parent, vm.getObject(parentId));
                // 挂起中的类型化入口必须被拒绝：诊断明确、帧引用与任务数不变、上下文不被破坏。
                type.nativesMap.put("wait()I", program(e, "mov r0, #33; bx lr", "mov x0, #33; ret"));
                try {
                    type.callStaticJniMethodInt(e, "wait()I");
                    fail("挂起主任务存在时类型化入口应被拒绝");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起主任务: " + expected.getMessage(), expected.getMessage().contains("挂起的主任务"));
                    assertTrue("诊断应给出继续方式: " + expected.getMessage(), expected.getMessage().contains("resume"));
                }
                assertSame("拒绝不得清理挂起帧", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                // 外部唤醒后 resume 仍恢复原调用返回 33；裸 eFunc 手动管理的引用不被自动清理。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertEquals(33, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
                assertSame("手动管理的引用在 resume 后应仍在", parent, vm.getObject(parentId));
                vm.deleteLocalRefs();
                assertNull(vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void normalSynchronousCallStillReturnsValueAndCleansRefs() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncNormal");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                int[] seen = {0};
                type.nativesMap.put("value()I", service(e, current -> {
                    seen[0]++;
                    RegisterContext ctx = current.getContext();
                    assertSame(type, vm.getObject(ctx.getIntArg(1)));
                    return 7;
                }));
                assertEquals("正常同步调用应返回转换后的值", 7, type.callStaticJniMethodInt(e, "value()I"));
                assertEquals(1, seen[0]);
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
                assertNull("正常完成的调用应照旧清理局部引用", vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void failingTypedCallStillCleansFrameAndReportsFailure() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                e.setStrictExecution(true);
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncFailure");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                type.nativesMap.put("fail()I", service(e, current -> { throw new IllegalArgumentException("测试错误"); }));
                try {
                    type.callStaticJniMethodInt(e, "fail()I");
                    fail("严格模式的同步失败应上报");
                } catch (IllegalArgumentException expected) {
                    assertEquals("测试错误", expected.getMessage());
                }
                assertNull("失败调用的帧仍应照旧清理", vm.getObject(parentId));
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void failingAsyncCallbackLeavesSuspendedParentFrameIntact() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncCallbackFail");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                // 父任务挂起在无界等待；parent 引用在调用者帧中。
                UnidbgPointer main = program(e, waitingProgram(data.peer, false), waitingProgram(data.peer, true));
                assertNull(e.eFunc(main.peer));
                assertEquals(1, d.getTaskCount());
                // 异步回调失败：只清理自己的独占帧，不得误删挂起父任务的局部引用。
                type.nativesMap.put("fail()V", service(e, current -> {
                    throw new IllegalArgumentException("回调错误");
                }));
                int callbackTid = type.postStaticJniMethod(e, "fail()V");
                assertNotNull(d.findTask(callbackTid));
                try {
                    d.runThreads(1, TimeUnit.SECONDS);
                    fail("异步回调错误不应被吞掉");
                } catch (IllegalArgumentException expected) {
                    assertEquals("回调错误", expected.getMessage());
                }
                assertSame("回调失败不得误删父任务局部引用", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                // 父帧可继续：外部唤醒后 resume 恢复原调用返回 33。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertEquals(33, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
                // 手动引用仍由调用者管理：显式清理。
                vm.deleteLocalRefs();
                assertNull(vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void objectEntryRepeatedSuspendResumeReturnsSameObjectAndReleasesAfterRead() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncObjectResume");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                // 对象返回入口挂起在连续两次等待；guest 最终返回 data+0x300 处存放的局部引用号。
                data.setInt(0x300, parentId);
                type.nativesMap.put("wait()I", program(e,
                        doubleWaitingReturning(data.peer, false), doubleWaitingReturning(data.peer, true)));
                try {
                    type.callStaticJniMethodObject(e, "wait()I");
                    fail("挂起的对象返回同步调用应给出诊断异常");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起: " + expected.getMessage(), expected.getMessage().contains("挂起等待"));
                }
                assertEquals(1, d.getTaskCount());
                assertSame(parent, vm.getObject(parentId));
                // 第一次唤醒：仍在第二次等待中挂起，恢复方法返回 null；对象引用途中保持有效。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertNull("第一次恢复后应仍在挂起", type.resumeStaticJniCallObject(e));
                assertSame("多次挂起恢复途中对象引用应持续有效", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                // 传错实例：拒绝且不改变任何一方状态。
                AndroidEmulator other = create(wide);
                try {
                    other.getSyscallHandler().setEnableThreadDispatcher(true);
                    other.createDalvikVM();
                    try {
                        type.resumeStaticJniCallObject(other);
                        fail("传入其它模拟器实例应被拒绝");
                    } catch (IllegalStateException expected) {
                        assertTrue("诊断应指明实例归属: " + expected.getMessage(), expected.getMessage().contains("不属于本虚拟机"));
                    }
                    assertEquals(1, d.getTaskCount());
                    assertSame(parent, vm.getObject(parentId));
                    assertEquals(0, other.getThreadDispatcher().getTaskCount());
                } finally {
                    other.close();
                }
                // 第二次唤醒：完成并取回同一个非空对象；引用在取到之后才释放。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(UnidbgPointer.pointer(e, data.peer + 0x100)));
                DvmObject<?> got = type.resumeStaticJniCallObject(e);
                assertSame("应取回同一个非空对象", parent, got);
                assertEquals(0, d.getTaskCount());
                assertNull("对象取到后帧应已释放", vm.getObject(parentId));
                // 已无挂起调用：再次恢复给出准确诊断而不是含混的 null。
                try {
                    type.resumeStaticJniCallObject(e);
                    fail("无挂起调用时的恢复应给出诊断");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明无挂起: " + expected.getMessage(), expected.getMessage().contains("没有挂起的主任务"));
                }
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void typedCallPostingFailingCallbackKeepsSuspendedParentFrame() throws Exception {
        for (boolean wide : WIDTHS) {
            // 非严格模式：失败入口同样不得残留重跑。
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncPostFail");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                type.nativesMap.put("fail()V", service(e, current -> {
                    throw new IllegalArgumentException("回调错误");
                }));
                // 请求服务在登记时即入队失败回调；guest 随后无界等待。
                UnidbgPointer request = service(e, current -> {
                    assertTrue(type.postStaticJniMethod(current, "fail()V") > 0);
                    return data.peer;
                });
                type.nativesMap.put("wait()I", program(e,
                        "push {r4, lr}; movw r4, #" + lo(request.peer) + "; movt r4, #" + hi(request.peer) + "; blx r4"
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; mov r0, #33; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x4, =0x" + Long.toHexString(request.peer) + "; blr x4"
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; mov x0, #33; ldp x29, x30, [sp], #16; ret"));
                // 回调错误经同步入口上报宿主；主任务仍挂起，父帧引用不被误删。
                try {
                    type.callStaticJniMethodInt(e, "wait()I");
                    fail("回调错误应上报宿主");
                } catch (IllegalArgumentException expected) {
                    assertEquals("回调错误", expected.getMessage());
                }
                assertSame("主任务挂起中，父帧引用应保留", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                // 失败回调已被移出调度，不会残留重跑；唤醒后原父任务正常完成并自动清理。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertEquals(33, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
                assertNull("挂接到主任务销毁的清理动作应已执行", vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void objectEntryFailingCallbackResumeReturnsSameObject() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncObjectPostFailResume");
                ThreadDispatcher d = e.getThreadDispatcher();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                type.nativesMap.put("fail()V", service(e, current -> {
                    throw new IllegalArgumentException("回调错误");
                }));
                // 请求服务在登记时即入队失败回调；guest 等待一次后返回 data+0x300 处的局部引用号。
                UnidbgPointer request = service(e, current -> {
                    assertTrue(type.postStaticJniMethod(current, "fail()V") > 0);
                    return data.peer;
                });
                type.nativesMap.put("wait()I", program(e,
                        "push {r4, lr}; movw r4, #" + lo(request.peer) + "; movt r4, #" + hi(request.peer) + "; blx r4"
                                + "; movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + lo(data.peer + 0x300) + "; movt r4, #" + hi(data.peer + 0x300)
                                + "; ldr r0, [r4]; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; ldr x4, =0x" + Long.toHexString(request.peer) + "; blr x4"
                                + "; ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x4, =0x" + Long.toHexString(data.peer + 0x300) + "; ldr x0, [x4]; ldp x29, x30, [sp], #16; ret"));
                // 静态对象入口：回调错误上报宿主；父任务保留，帧引用不提前清理。
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                data.setInt(0x300, parentId);
                try {
                    type.callStaticJniMethodObject(e, "wait()I");
                    fail("回调错误应上报宿主");
                } catch (IllegalArgumentException expected) {
                    assertEquals("回调错误", expected.getMessage());
                }
                assertSame("父任务挂起中，对象帧引用应保留", parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                DvmObject<?> gotStatic = type.resumeStaticJniCallObject(e);
                assertNotNull("类型化恢复必须取到非空对象", gotStatic);
                assertSame("静态恢复应取回同一个局部对象", parent, gotStatic);
                assertEquals(0, d.getTaskCount());
                assertNull("静态取到对象之后帧才释放", vm.getObject(parentId));
                // 实例对象入口：同一 guest 与失败回调，经实例恢复取回同一对象。
                DvmObject<?> item = type.newObject("made-item");
                int itemId = vm.addLocalObject(item);
                data.setInt(0x300, itemId);
                DvmObject<?> receiver = type.newObject("receiver");
                try {
                    receiver.callJniMethodObject(e, "wait()I");
                    fail("回调错误应上报宿主");
                } catch (IllegalArgumentException expected) {
                    assertEquals("回调错误", expected.getMessage());
                }
                assertSame("父任务挂起中，对象帧引用应保留", item, vm.getObject(itemId));
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                DvmObject<?> gotInstance = receiver.resumeJniCallObject(e);
                assertNotNull("类型化恢复必须取到非空对象", gotInstance);
                assertSame("实例恢复应取回同一个局部对象", item, gotInstance);
                assertEquals(0, d.getTaskCount());
                assertNull("实例取到对象之后帧才释放", vm.getObject(itemId));
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void objectResumeWhenMainFailsItselfCleansFrameAndRethrows() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            e.setStrictExecution(true);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncObjectResumeFail");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setInt(0x300, parentId);
                ThreadDispatcher d = e.getThreadDispatcher();
                // boom 服务：恢复后由主任务自身调用并抛出——主任务自身失败。
                UnidbgPointer boom = service(e, current -> {
                    throw new IllegalArgumentException("主任务错误");
                });
                type.nativesMap.put("wait()I", program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + lo(boom.peer) + "; movt r4, #" + hi(boom.peer) + "; blx r4"
                                + "; movw r4, #" + lo(data.peer + 0x300) + "; movt r4, #" + hi(data.peer + 0x300)
                                + "; ldr r0, [r4]; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x4, =0x" + Long.toHexString(boom.peer) + "; blr x4"
                                + "; ldr x4, =0x" + Long.toHexString(data.peer + 0x300) + "; ldr x0, [x4]; ret"));
                try {
                    type.callStaticJniMethodObject(e, "wait()I");
                    fail("挂起的对象返回同步调用应给出诊断异常");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起: " + expected.getMessage(), expected.getMessage().contains("挂起等待"));
                }
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                // 恢复中主任务自身抛异常：错误原样上报，主任务已移出调度，局部引用随之清理。
                try {
                    type.resumeStaticJniCallObject(e);
                    fail("主任务自身错误应上报宿主");
                } catch (IllegalArgumentException expected) {
                    assertEquals("主任务错误", expected.getMessage());
                }
                assertNull("主任务自身失败后帧应被清理", vm.getObject(parentId));
                assertEquals(0, d.getTaskCount());
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void objectResumeForeignCallbackFailureKeepsSuspendedFrame() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SyncObjectForeignFail");
                DvmObject<?> parent = type.newObject("parent-frame");
                int parentId = vm.addLocalObject(parent);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setInt(0x300, parentId);
                ThreadDispatcher d = e.getThreadDispatcher();
                // guest 等待一次后返回 data+0x300 处的局部引用号。
                type.nativesMap.put("wait()I", program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0"
                                + "; movw r4, #" + lo(data.peer + 0x300) + "; movt r4, #" + hi(data.peer + 0x300)
                                + "; ldr r0, [r4]; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0"
                                + "; ldr x4, =0x" + Long.toHexString(data.peer + 0x300) + "; ldr x0, [x4]; ret"));
                try {
                    type.callStaticJniMethodObject(e, "wait()I");
                    fail("挂起的对象返回同步调用应给出诊断异常");
                } catch (IllegalStateException expected) {
                    assertTrue("诊断应指明挂起: " + expected.getMessage(), expected.getMessage().contains("挂起等待"));
                }
                assertEquals(1, d.getTaskCount());
                // 宿主另投递失败回调：恢复时回调错误先上报，父任务仍挂起。
                type.nativesMap.put("fail()V", service(e, current -> {
                    throw new IllegalArgumentException("回调错误");
                }));
                assertNotNull(d.findTask(type.postStaticJniMethod(e, "fail()V")));
                assertEquals(2, d.getTaskCount());
                try {
                    type.resumeStaticJniCallObject(e);
                    fail("回调错误应上报宿主");
                } catch (IllegalArgumentException expected) {
                    assertEquals("回调错误", expected.getMessage());
                }
                // 错误来自其它任务且父任务仍挂起：引用不得误删，稍后仍可恢复。
                assertSame(parent, vm.getObject(parentId));
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                DvmObject<?> got = type.resumeStaticJniCallObject(e);
                assertSame(parent, got);
                assertEquals(0, d.getTaskCount());
                assertNull(vm.getObject(parentId));
            } finally {
                e.close();
            }
        }
    }
}
