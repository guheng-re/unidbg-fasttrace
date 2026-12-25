package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.signal.SigAction;
import com.github.unidbg.linux.signal.SignalTask;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.signal.SigSet;
import com.github.unidbg.thread.ThreadDispatcher;
import com.github.unidbg.unix.UnixEmulator;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** rt_sigtimedwait 双架构同步信号等待：无效参数即时拒绝、空超时 -EAGAIN、有限超时到期 -EAGAIN、
 * 异步回调发送相匹配信号解除原等待并返回真实信号号；信号由等待者消费，不重复派发处理函数。 */
public class RtSigTimedWaitTest {

    private static final boolean[] WIDTHS = {false, true};
    private static final int SIG = 24;

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator e = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        e.getSyscallHandler().setEnableThreadDispatcher(true);
        e.setStrictExecution(true);
        return e;
    }

    private static int lo(long value) {
        return (int) (value & 0xffff);
    }

    private static int hi(long value) {
        return (int) (value >>> 16);
    }

    /** rt_sigtimedwait(set, info, timeout, 8) 的来宾程序；timed 为假时 timeout 传空指针（无限等待）。 */
    private static String waitProgram(long data, boolean wide, boolean timed) {
        String set = wide ? "ldr x0, =0x" + Long.toHexString(data)
                : "movw r0, #" + lo(data) + "; movt r0, #" + hi(data);
        String info = wide ? "ldr x1, =0x" + Long.toHexString(data + 0x100)
                : "movw r1, #" + lo(data + 0x100) + "; movt r1, #" + hi(data + 0x100);
        String timeout;
        if (!timed) {
            timeout = wide ? "mov x2, #0" : "mov r2, #0";
        } else {
            timeout = wide ? "ldr x2, =0x" + Long.toHexString(data + 0x200)
                    : "movw r2, #" + lo(data + 0x200) + "; movt r2, #" + hi(data + 0x200);
        }
        String tail = wide ? "mov x3, #8; mov x8, #137; svc #0; ret"
                : "mov r3, #8; mov r7, #177; svc #0; bx lr";
        return set + "; " + info + "; " + timeout + "; " + tail;
    }

    private static String timedWaitProgram(long data, boolean wide) {
        return waitProgram(data, wide, true);
    }

    private static String infiniteWaitProgram(long data, boolean wide) {
        return waitProgram(data, wide, false);
    }

    private static String badSizeProgram(long data, boolean wide) {
        String set = wide ? "ldr x0, =0x" + Long.toHexString(data)
                : "movw r0, #" + lo(data) + "; movt r0, #" + hi(data);
        String info = wide ? "ldr x1, =0x" + Long.toHexString(data + 0x100)
                : "movw r1, #" + lo(data + 0x100) + "; movt r1, #" + hi(data + 0x100);
        return wide ? set + "; " + info + "; mov x2, #0; mov x3, #4; mov x8, #137; svc #0; ret"
                : set + "; " + info + "; mov r2, #0; mov r3, #4; mov r7, #177; svc #0; bx lr";
    }

    private static String nullSetProgram(long data, boolean wide) {
        String info = wide ? "ldr x1, =0x" + Long.toHexString(data + 0x100)
                : "movw r1, #" + lo(data + 0x100) + "; movt r1, #" + hi(data + 0x100);
        return wide ? "mov x0, #0; " + info + "; mov x2, #0; mov x3, #8; mov x8, #137; svc #0; ret"
                : "mov r0, #0; " + info + "; mov r2, #0; mov r3, #8; mov r7, #177; svc #0; bx lr";
    }

    private static void writeTimeout(UnidbgPointer data, boolean wide, long seconds, long nanos) {
        if (wide) {
            data.setLong(0x200, seconds);
            data.setLong(0x208, nanos);
        } else {
            data.setInt(0x200, (int) seconds);
            data.setInt(0x204, (int) nanos);
        }
    }

    @Test(timeout = 30000)
    public void zeroTimeoutReturnsEagainWithoutSignal() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                e.createDalvikVM();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setLong(0, 1L << (SIG - 1));
                writeTimeout(data, wide, 0, 0);
                // 空超时且无待决信号：即时 -EAGAIN，不挂起。
                Number result = e.eFunc(program(e,
                        timedWaitProgram(data.peer, false), timedWaitProgram(data.peer, true)).peer);
                assertEquals(-UnixEmulator.EAGAIN, result.intValue());
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            }
        }
    }

    @Test(timeout = 30000)
    public void finiteTimeoutExpiresWithEagain() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                e.createDalvikVM();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setLong(0, 1L << (SIG - 1));
                writeTimeout(data, wide, 0, 50 * 1000 * 1000L);
                // 有限超时无人发信号：宿主停到期限后续跑，返回 -EAGAIN 且有界结束。
                long start = System.nanoTime();
                Number result = e.eFunc(program(e,
                        timedWaitProgram(data.peer, false), timedWaitProgram(data.peer, true)).peer);
                assertEquals(-UnixEmulator.EAGAIN, result.intValue());
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
                assertTrue("有限超时应按期限结束而不是忙等", System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
            }
        }
    }

    @Test(timeout = 30000)
    public void invalidArgumentsAreRejectedImmediately() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                e.createDalvikVM();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setLong(0, 1L << (SIG - 1));
                // sigsetsize 不为 8：-EINVAL。
                assertEquals(-UnixEmulator.EINVAL, e.eFunc(program(e,
                        badSizeProgram(data.peer, false), badSizeProgram(data.peer, true)).peer).intValue());
                // set 空指针：-EFAULT。
                assertEquals(-UnixEmulator.EFAULT, e.eFunc(program(e,
                        nullSetProgram(data.peer, false), nullSetProgram(data.peer, true)).peer).intValue());
                // 超时秒分为负：-EINVAL。
                writeTimeout(data, wide, -1, 0);
                assertEquals(-UnixEmulator.EINVAL, e.eFunc(program(e,
                        timedWaitProgram(data.peer, false), timedWaitProgram(data.peer, true)).peer).intValue());
                // 纳秒分量越界：-EINVAL。
                writeTimeout(data, wide, 0, 1000000000L);
                assertEquals(-UnixEmulator.EINVAL, e.eFunc(program(e,
                        timedWaitProgram(data.peer, false), timedWaitProgram(data.peer, true)).peer).intValue());
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            }
        }
    }

    @Test(timeout = 30000)
    public void callbackSignalReleasesTheWaitWithRealSignum() throws Exception {
        for (boolean wide : WIDTHS) {
            try (AndroidEmulator e = create(wide)) {
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("test/SigWait");
                ThreadDispatcher d = e.getThreadDispatcher();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                data.setLong(0, 1L << (SIG - 1));
                // 处理函数只写标记：若信号被误派发为处理函数则标记置位。
                UnidbgPointer marker = program(e,
                        "movw r0, #" + lo(data.peer + 0x300) + "; movt r0, #" + hi(data.peer + 0x300)
                                + "; mov r1, #1; str r1, [r0]; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer + 0x300) + "; mov w1, #1; str w1, [x0]; ret");
                // 处理动作结构：handler 指向标记函数，flags=0；由宿主写入来宾内存后解包。
                if (wide) {
                    data.setLong(0x40, marker.peer);
                    data.setInt(0x48, 0);
                } else {
                    data.setInt(0x40, (int) marker.peer);
                    data.setInt(0x48, 0);
                }
                SigAction action = SigAction.create(e, data.share(0x40, 32));
                assertTrue(action.hasHandler());
                // 主任务无限等待相匹配信号；eFunc 挂起返回 null。
                assertNull("无信号时原等待应挂起返回 null", e.eFunc(program(e,
                        infiniteWaitProgram(data.peer, false), infiniteWaitProgram(data.peer, true)).peer));
                assertEquals(1, d.getTaskCount());
                // 异步回调经调度路径发送相匹配信号解除原等待。
                int pid = e.getPid();
                type.nativesMap.put("wake()V", service(e, current -> {
                    current.getThreadDispatcher().sendSignal(pid, SIG, new SignalTask(SIG, action));
                    return 0;
                }));
                int callbackTid = type.postStaticJniMethod(e, "wake()V");
                assertNotNull(d.findTask(callbackTid));
                Number result = d.resume();
                assertNotNull("回调发信后原等待应完成并给出结果", result);
                assertEquals("命中应返回真实信号号", SIG, result.intValue());
                assertEquals(0, d.getTaskCount());
                assertEquals("信号由等待者消费，处理函数不应被派发", 0, data.getInt(0x300));
                assertEquals("siginfo 输出应写入真实信号号", SIG, data.getInt(0x100));
                SigSet pending = d.getSigPendingSet();
                assertEquals("待决位应随消费清除", 0, pending == null ? 0 : pending.getMask());
            }
        }
    }
}
