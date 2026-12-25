package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.Task;
import com.github.unidbg.thread.ThreadDispatcher;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** 网络事件演示：主入口登记请求后挂起等待；宿主稍后投递携带 network 对象的异步回调（int,Object,Object），
 * 由 resume 唤醒原任务并返回结果。不访问真实网络，不在 SVC 内重入，全部使用自建小段来宾指令。
 * 第二个场景加强验证：请求服务在登记时即入队回调，主入口 5 秒有限等待在期限前被回调唤醒；
 * 无界等待挂起后由宿主投递回调，回调来宾代码自行执行 SYS_futex FUTEX_WAKE 唤醒原等待者（非宿主侧 wakeUp）。 */
public class NetworkCallbackDemoTest {

    private static final String EVENT = "onAvailable(ILjava/lang/Object;Ljava/lang/Object;)V";
    private static final String NETWORK = "network-available";
    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator emulator = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        emulator.getSyscallHandler().setEnableThreadDispatcher(true);
        return emulator;
    }

    @Test(timeout = 60000)
    public void deferredNetworkCallbackWakesSuspendedMainOnce() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("demo/Network");
                StringObject network = new StringObject(vm, NETWORK);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                int[] requests = {0}, callbacks = {0};
                boolean[] resumeRejected = {false};
                // 请求服务：登记本次网络请求；服务内部（模拟执行中）调用 resume 应被拒绝。
                UnidbgPointer request = service(e, current -> {
                    requests[0]++;
                    try {
                        d.resume();
                        resumeRejected[0] = false;
                    } catch (IllegalStateException expected) {
                        resumeRejected[0] = true;
                    }
                    return data.peer;
                });
                // 回调服务：核对参数与 network 对象内容，再在宿主侧显式唤醒原任务的 futex 等待者。
                UnidbgPointer callback = service(e, current -> {
                    callbacks[0]++;
                    RegisterContext ctx = current.getContext();
                    assertEquals(0, ctx.getIntArg(2));
                    DvmObject<?> got = vm.getObject(ctx.getIntArg(3));
                    assertSame(network, got);
                    assertEquals(NETWORK, ((StringObject) got).getValue());
                    assertNull(vm.getObject(ctx.getIntArg(4)));
                    Task mainTask = d.findTask(e.getPid());
                    assertNotNull(mainTask);
                    assertTrue(((FutexWaiter) mainTask.getWaiter()).wakeUp(data));
                    return 0;
                });
                type.nativesMap.put(EVENT, callback);
                // 主入口：登记请求后 futex 挂起，等待网络事件。
                UnidbgPointer main = program(e,
                        "push {r4, lr}; blx r0; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; blr x0; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x19, x30, [sp], #16; ret");
                Number early = e.eFunc(main.peer, wide ? (Number) request.peer : (int) request.peer);
                // 挂起而非超时：请求已登记、回调未投递、任务未清零。
                assertNull("主入口应挂起等待网络事件，而不是自行超时或返回", early);
                assertEquals(1, requests[0]);
                assertEquals(0, callbacks[0]);
                assertTrue("服务内部 resume 应被拒绝", resumeRejected[0]);
                assertEquals(1, d.getTaskCount());
                // 挂起中再启动一次主入口应被拒绝，且不影响挂起状态与后续 resume。
                try {
                    e.eFunc(main.peer, wide ? (Number) request.peer : (int) request.peer);
                    fail("挂起中的第二主入口应被拒绝");
                } catch (IllegalStateException expected) {
                    assertTrue("提示应引导使用 post/resume: " + expected.getMessage(),
                            expected.getMessage().contains("resume"));
                }
                assertEquals(1, d.getTaskCount());
                assertEquals(1, requests[0]);
                // 宿主投递携带 network 对象的回调，随后 resume 唤醒原任务并返回结果。
                int tid = type.postStaticJniMethod(e, EVENT, 0, network, null);
                assertTrue(tid > 0);
                Number result = d.resume();
                assertNotNull("resume 后主入口应返回结果", result);
                assertEquals(71, result.intValue());
                assertEquals(1, requests[0]);
                assertEquals(1, callbacks[0]);
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                assertNull("回调帧销毁后 network 局部引用应清理", vm.getObject(network.hashCode()));
                System.out.println(e.getPointerSize() * 8 + " 位：延迟网络回调一次唤醒原挂起主任务，返回 71，任务清零");
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void callbackEnqueuedAtRegistrationWakesFiniteWaitAndGuestFutexWakeResumesSuspendedMain() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("demo/Network");
                StringObject network = new StringObject(vm, NETWORK);
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                // 5 秒 timespec：阶段一有限等待必须在期限前被登记时入队的回调唤醒。
                if (wide) {
                    data.setLong(0x200, 5);
                    data.setLong(0x208, 0);
                } else {
                    data.setInt(0x200, 5);
                    data.setInt(0x204, 0);
                }
                ThreadDispatcher d = e.getThreadDispatcher();
                long mainSp = e.getContext().getStackPointer().peer, mainTls = tls(e);
                int[] requests = {0};
                final long[] waitAddr = {0};
                // 回调探针：在回调任务上下文核对 int 参数与 network 对象，并返回本阶段等待字地址。
                UnidbgPointer probe = service(e, current -> {
                    RegisterContext ctx = current.getContext();
                    assertSame(type, vm.getObject(ctx.getIntArg(1)));
                    assertEquals(42, ctx.getIntArg(2));
                    DvmObject<?> got = vm.getObject(ctx.getIntArg(3));
                    assertSame(network, got);
                    assertEquals(NETWORK, ((StringObject) got).getValue());
                    return waitAddr[0];
                });
                int dataLo = (int) (data.peer & 0xffff), dataHi = (int) (data.peer >>> 16);
                int probeLo = (int) (probe.peer & 0xffff), probeHi = (int) (probe.peer >>> 16);
                int tsLo = (int) ((data.peer + 0x200) & 0xffff), tsHi = (int) ((data.peer + 0x200) >>> 16);
                // 回调来宾代码：计数、记录参数与对象哈希，再自行执行 SYS_futex FUTEX_WAKE 唤醒等待者。
                UnidbgPointer callback = program(e,
                        "push {r4, r5, r6, r7, lr}; movw r6, #" + dataLo + "; movt r6, #" + dataHi
                                + "; ldr r0, [r6, #32]; add r0, r0, #1; str r0, [r6, #32]"
                                + "; mov r4, r2; mov r5, r3"
                                + "; movw r0, #" + probeLo + "; movt r0, #" + probeHi + "; blx r0"
                                + "; str r4, [r6, #8]; str r5, [r6, #16]"
                                + "; mov r1, #1; mov r2, #1; mov r3, #0; mov r7, #240; svc #0"
                                + "; str r0, [r6, #24]; mov r0, #0; pop {r4, r5, r6, r7, pc}",
                        // 仅使用 caller-saved 寄存器：x9/x10 暂存参数，x11 常驻记录区地址。
                        "stp x29, x30, [sp, #-16]!; mov x9, x2; mov x10, x3; ldr x11, =0x" + Long.toHexString(data.peer)
                                + "; ldr w0, [x11, #32]; add w0, w0, #1; str w0, [x11, #32]"
                                + "; ldr x0, =0x" + Long.toHexString(probe.peer) + "; blr x0"
                                + "; str w9, [x11, #8]; str w10, [x11, #16]"
                                + "; mov x1, #1; mov x2, #1; mov x3, #0; mov x8, #98; svc #0"
                                + "; str w0, [x11, #24]; mov w0, #0; ldp x29, x30, [sp], #16; ret");
                type.nativesMap.put(EVENT, callback);
                // 阶段一：请求服务在登记时即入队回调；主入口 5 秒有限等待应在期限前被唤醒。
                UnidbgPointer requestAndPost = service(e, current -> {
                    requests[0]++;
                    assertTrue("登记请求时应同步入队回调", type.postStaticJniMethod(e, EVENT, 42, network, null) > 0);
                    return data.peer;
                });
                waitAddr[0] = data.peer;
                UnidbgPointer mainFinite = program(e,
                        "push {r4, lr}; blx r0; mov r1, #0; mov r2, #0; movw r3, #" + tsLo
                                + "; movt r3, #" + tsHi + "; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; blr x0; mov x1, #0; mov x2, #0; ldr x3, =0x"
                                + Long.toHexString(data.peer + 0x200) + "; mov x8, #98; svc #0; add x0, x0, #71; ldp x19, x30, [sp], #16; ret");
                long start = System.nanoTime();
                Number woken = e.eFunc(mainFinite.peer, wide ? (Number) requestAndPost.peer : (int) requestAndPost.peer);
                long elapsedMs = (System.nanoTime() - start) / 1000000;
                assertNotNull("登记时入队的回调应在 5 秒期限前唤醒有限等待", woken);
                assertEquals(71, woken.intValue());
                assertTrue("不应等到期限超时才回调: " + elapsedMs + "ms", elapsedMs < 5000);
                assertEquals(1, requests[0]);
                assertEquals(1, data.getInt(32));    // 回调执行一次（入口计数）
                assertEquals(42, data.getInt(8));    // int 参数记录一致
                assertEquals(network.hashCode(), data.getInt(16)); // 对象哈希记录一致
                // 回调任务在唤醒 svc 后按既有语义让出调度（TCSE），主任务返回后需排空收尾。
                assertEquals(1, d.getTaskCount());
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                assertEquals(1, data.getInt(24));    // 来宾 SYS_futex FUTEX_WAKE 至多唤醒一位
                // 阶段二：无界等待挂起；宿主投递回调，回调来宾代码自行执行 SYS_futex FUTEX_WAKE 恢复原任务。
                UnidbgPointer requestOnly = service(e, current -> {
                    requests[0]++;
                    return data.peer + 0x100;
                });
                UnidbgPointer mainInfinite = program(e,
                        "push {r4, lr}; blx r0; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x19, x30, [sp, #-16]!; blr x0; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x19, x30, [sp], #16; ret");
                waitAddr[0] = data.peer + 0x100;
                Number early = e.eFunc(mainInfinite.peer, wide ? (Number) requestOnly.peer : (int) requestOnly.peer);
                assertNull("无界等待无人唤醒时应挂起返回", early);
                assertEquals(2, requests[0]);
                assertEquals(1, d.getTaskCount());
                assertEquals(1, data.getInt(32));    // 回调尚未执行
                int tid = type.postStaticJniMethod(e, EVENT, 42, network, null);
                assertTrue(tid > 0);
                assertEquals(2, d.getTaskCount());
                Number result = d.resume();
                assertNotNull("宿主投递回调后应以来宾代码自己的 FUTEX_WAKE 恢复原任务", result);
                assertEquals(71, result.intValue());
                assertEquals(2, data.getInt(32));    // 阶段二回调执行一次
                assertEquals(42, data.getInt(8));
                assertEquals(network.hashCode(), data.getInt(16));
                assertEquals(1, d.getTaskCount());   // 回调任务在唤醒 svc 后让出调度
                d.runThreads(1, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                assertEquals(1, data.getInt(24));    // 唤醒计数仍为一位
                assertEquals(mainSp, e.getContext().getStackPointer().peer);
                assertEquals(mainTls, tls(e));
                assertNull("回调帧销毁后 network 局部引用应清理", vm.getObject(network.hashCode()));
                System.out.println(e.getPointerSize() * 8 + " 位：登记时入队的回调在期限前唤醒有限等待；无界等待由回调来宾代码 SYS_futex FUTEX_WAKE 恢复，返回 71，任务清零");
            } finally {
                e.close();
            }
        }
    }
}
