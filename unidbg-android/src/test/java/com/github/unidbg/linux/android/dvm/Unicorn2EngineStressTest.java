package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.Task;
import com.github.unidbg.thread.ThreadDispatcher;
import org.junit.Test;

import static com.github.unidbg.linux.android.dvm.JniCallbackTaskTest.*;
import static org.junit.Assert.*;

/** 引擎压力回归：Windows 64 位当前后端下两架构交替创建并关闭多轮，
 * 每轮带真实预抢占与回调唤醒的上下文切换，验证无原生崩溃、无任务残留。 */
public class Unicorn2EngineStressTest {

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator e = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        e.getSyscallHandler().setEnableThreadDispatcher(true);
        e.setStrictExecution(true);
        return e;
    }

    @Test(timeout = 120000)
    public void alternatingWidthsSurviveRepeatedCreateDestroyWithPreemptionAndCallbackWake() throws Exception {
        for (int round = 0; round < 6; round++) {
            boolean wide = (round & 1) == 1;
            AndroidEmulator e = create(wide);
            try {
                // 真实预抢占：每 9 条来宾指令切出，迫使主任务与回调交错执行。
                e.getBackend().registerEmuCountHook(9);
                BaseVM vm = (BaseVM) e.createDalvikVM();
                DvmClass type = vm.resolveClass("stress/Event");
                ThreadDispatcher d = e.getThreadDispatcher();
                UnidbgPointer data = e.getMemory().mmap(4096, 3);
                long mainSp = e.getContext().getStackPointer().peer;
                int[] calls = {0};
                // 回调服务：唤醒原等待任务（上下文切换的另一侧）。
                type.nativesMap.put("wake()V", service(e, current -> {
                    calls[0]++;
                    Task mainTask = d.findTask(e.getPid());
                    assertNotNull(mainTask);
                    assertTrue(((FutexWaiter) mainTask.getWaiter()).wakeUp(data));
                    return 0;
                }));
                // 请求服务：登记时即入队回调；guest 随后无界等待。
                UnidbgPointer request = service(e, current -> {
                    assertTrue(type.postStaticJniMethod(current, "wake()V") > 0);
                    return data.peer;
                });
                UnidbgPointer main = program(e,
                        "push {r4, lr}; blx r0; mov r1, #0; mov r2, #0; mov r3, #0; mov r7, #240; svc #0; add r0, r0, #71; pop {r4, pc}",
                        "stp x29, x30, [sp, #-16]!; blr x0; mov x1, #0; mov x2, #0; mov x3, #0; mov x8, #98; svc #0; add x0, x0, #71; ldp x29, x30, [sp], #16; ret");
                Number result = e.eFunc(main.peer, wide ? (Number) request.peer : (int) request.peer);
                assertNotNull("回调唤醒后主入口应返回结果", result);
                assertEquals(71, result.intValue());
                assertEquals(1, calls[0]);
                assertEquals("任务不得残留", 0, d.getTaskCount());
                assertEquals("调用者栈点应还原", mainSp, e.getContext().getStackPointer().peer);
            } finally {
                // close 走 Unicorn2Backend.destroy → closeAll(true) → nativeDestroy。
                e.close();
            }
        }
    }
}
