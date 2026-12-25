package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadDispatcher;
import org.junit.Test;

import java.util.concurrent.TimeUnit;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** 有限等待回归：有限宿主期限的 nanosleep/futex timeout 不因 timeout=0 分支提前返回 null；
 * 虚拟时钟冻结时允许挂起；无界等待有界归还调度权且 resume 可继续；runThreads 不空转满预算。 */
public class FiniteWaitTimeoutTest {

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

    /** 在 data 中布置 50ms timespec：32 位 {int,int}，64 位 {long,long}。 */
    private static void writeFiftyMillis(AndroidEmulator e, UnidbgPointer data, int offset) {
        if (e.is64Bit()) {
            data.setLong(offset, 0);
            data.setLong(offset + 8, 50000000);
        } else {
            data.setInt(offset, 0);
            data.setInt(offset + 4, 50000000);
        }
    }

    @Test(timeout = 30000)
    public void finiteNanosleepReturnsResultInsteadOfEarlyNull() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                writeFiftyMillis(e, data, 0);
                UnidbgPointer sleep = program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer) + "; mov r1, #0; mov r7, #162; svc #0; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer) + "; mov x1, #0; mov x8, #101; svc #0; ret");
                long start = System.nanoTime();
                Number result = e.eFunc(sleep.peer);
                long elapsedMs = (System.nanoTime() - start) / 1000000;
                assertNotNull("有限宿主期限的 nanosleep 不应提前返回 null", result);
                assertEquals(0, result.intValue());
                assertTrue("应真实等到期限而非忙等或立即返回: " + elapsedMs + "ms", elapsedMs >= 40);
                assertTrue("不应超过期限太多: " + elapsedMs + "ms", elapsedMs < 5000);
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void finiteFutexTimeoutReturnsEtimedout() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                writeFiftyMillis(e, data, 16);
                UnidbgPointer futex = program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0"
                                + "; movw r3, #" + lo(data.peer + 16) + "; movt r3, #" + hi(data.peer + 16)
                                + "; mov r7, #240; svc #0; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0"
                                + "; ldr x3, =0x" + Long.toHexString(data.peer + 16)
                                + "; mov x8, #98; svc #0; ret");
                long start = System.nanoTime();
                Number result = e.eFunc(futex.peer);
                long elapsedMs = (System.nanoTime() - start) / 1000000;
                assertNotNull("有限宿主期限的 futex timeout 不应提前返回 null", result);
                assertEquals(-110, result.intValue());
                assertTrue("应真实等到期限: " + elapsedMs + "ms", elapsedMs >= 40);
                assertTrue("不应超过期限太多: " + elapsedMs + "ms", elapsedMs < 5000);
                assertEquals(0, e.getThreadDispatcher().getTaskCount());
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void virtualClockFreezeSuspendsAndResumeContinues() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
            TraceEnvironmentConfig config = TraceEnvironmentConfig.parse("{\"time\":{\"monotonicNanos\":1000000000}}");
            AndroidEmulator e = builder.setEnvironmentConfig(config).addBackendFactory(new Unicorn2Factory(true)).build();
            e.getSyscallHandler().setEnableThreadDispatcher(true);
            try {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                writeFiftyMillis(e, data, 16);
                UnidbgPointer futex = program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0"
                                + "; movw r3, #" + lo(data.peer + 16) + "; movt r3, #" + hi(data.peer + 16)
                                + "; mov r7, #240; svc #0; mov r0, #33; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0"
                                + "; ldr x3, =0x" + Long.toHexString(data.peer + 16)
                                + "; mov x8, #98; svc #0; mov x0, #33; ret");
                Number early = e.eFunc(futex.peer);
                // 虚拟时钟冻结：期限不随宿主时间推进，挂起归还调度权而不是等待或伪成功。
                assertNull("虚拟时钟冻结时应挂起返回 null", early);
                ThreadDispatcher d = e.getThreadDispatcher();
                assertEquals(1, d.getTaskCount());
                // 外部确认后 resume 可继续原调用。
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                Number result = d.resume();
                assertNotNull("resume 后原调用应继续并返回", result);
                assertEquals(33, result.intValue());
                assertEquals(0, d.getTaskCount());
            } finally {
                e.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void runThreadsDoesNotSpinWhileOnlyUnboundedWaiters() throws Exception {
        for (boolean wide : WIDTHS) {
            AndroidEmulator e = create(wide);
            try {
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                UnidbgPointer wait = program(e,
                        "movw r0, #" + lo(data.peer) + "; movt r0, #" + hi(data.peer)
                                + "; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; mov r0, #33; bx lr",
                        "ldr x0, =0x" + Long.toHexString(data.peer)
                                + "; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; mov x0, #33; ret");
                assertNull("无界等待无人唤醒时主入口应挂起返回 null", e.eFunc(wait.peer, wide ? (Number) data.peer : (int) data.peer));
                ThreadDispatcher d = e.getThreadDispatcher();
                assertEquals(1, d.getTaskCount());
                long start = System.nanoTime();
                d.runThreads(1, TimeUnit.SECONDS);
                long elapsedMs = (System.nanoTime() - start) / 1000000;
                assertTrue("只剩无界等待者时 runThreads 应有界归还调度权: " + elapsedMs + "ms", elapsedMs < 900);
                assertEquals(1, d.getTaskCount());
                assertTrue(((FutexWaiter) d.findTask(e.getPid()).getWaiter()).wakeUp(data));
                assertEquals(33, d.resume().intValue());
                assertEquals(0, d.getTaskCount());
            } finally {
                e.close();
            }
        }
    }
}
