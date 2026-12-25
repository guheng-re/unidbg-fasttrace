package com.github.unidbg.linux.android;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.linux.thread.MarshmallowThread;
import com.github.unidbg.memory.MemoryBlock;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadDispatcher;
import keystone.Keystone;
import keystone.KeystoneArchitecture;
import keystone.KeystoneMode;
import org.junit.Test;
import unicorn.Arm64Const;
import unicorn.ArmConst;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.*;

/** dl_iterate_phdr 模块枚举的行为验证：独立普通模拟器、自有代码/数据/栈区域与既有线程样本库，不依赖逆向调试引擎。
 * 覆盖 32/64 位回调栈对齐、两线程交错按归属释放、同线程嵌套帧配对、空枚举空帧清理，
 * 以及提前非零返回原样传出且映射计数复原；归属不符时显式报错而不取用他人帧。 */
public class PhdrEnumerationTest {

    private static final boolean[] WIDTHS = {false, true};

    private static AndroidEmulator create(boolean wide) {
        AndroidEmulatorBuilder builder = wide ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit();
        AndroidEmulator e = builder.addBackendFactory(new Unicorn2Factory(true)).build();
        e.getMemory().setLibraryResolver(new AndroidResolver(23) {
            @Override
            public void onSetToLoader(Emulator<?> emulator) {
                ((AndroidEmulator) emulator).getSyscallHandler().addIOResolver(this);
            }
        });
        return e;
    }

    /** 一套测试装置：自有代码/数据/栈区域、基线映射计数与登记的 dl_iterate_phdr 跳板。 */
    private static final class Fixture implements AutoCloseable {
        final AndroidEmulator e;
        final UnidbgPointer code;
        final UnidbgPointer data;
        final UnidbgPointer stack;
        final long stop;
        final int baseline;
        final long iterate;

        Fixture(boolean wide, boolean loadModule) {
            e = create(wide);
            code = e.getMemory().mmap(4096, 7);      // RWX：来宾回调与入口
            data = e.getMemory().mmap(4096, 3);      // RW：枚举记录
            stack = e.getMemory().mmap(0x10000, 3);  // RW：来宾栈
            stop = code.peer + 0x900;                // emu_start 终点兼返回地址
            iterate = e.getDlfcn().hook(e.getSvcMemory(), "libdl.so", "dl_iterate_phdr", 0);
            assertNotEquals("libdl.so 应命中 dl_iterate_phdr 钩子", 0, iterate);
            if (loadModule) {
                File file = new File("src/test/resources/reverse-threads/" + (wide ? "arm64-v8a" : "armeabi-v7a") + "/libreverse_threads.so");
                assertTrue("请先构建线程样本共享库: " + file, file.isFile());
                e.getMemory().load(file, false);
            }
            baseline = e.getMemory().getMemoryMap().size();
        }

        void write(UnidbgPointer place, String arm, String arm64) {
            boolean wide = e.is64Bit();
            try (Keystone assembler = new Keystone(wide ? KeystoneArchitecture.Arm64 : KeystoneArchitecture.Arm,
                    wide ? KeystoneMode.LittleEndian : KeystoneMode.Arm)) {
                place.write(assembler.assemble(wide ? arm64 : arm).getMachineCode());
            }
        }

        /** 直接调用来宾函数：写参数、16 字节对齐栈顶与返回地址，执行后读回 r0。 */
        long call(long function, long... args) {
            boolean wide = e.is64Bit();
            for (int i = 0; i < args.length; i++) {
                e.getBackend().reg_write(wide ? Arm64Const.UC_ARM64_REG_X0 + i : ArmConst.UC_ARM_REG_R0 + i, args[i]);
            }
            e.getBackend().reg_write(wide ? Arm64Const.UC_ARM64_REG_X30 : ArmConst.UC_ARM_REG_LR, stop);
            long top = (stack.peer + 0x10000) & -16L;
            e.getBackend().reg_write(wide ? Arm64Const.UC_ARM64_REG_SP : ArmConst.UC_ARM_REG_SP, top);
            e.getBackend().emu_start(function, stop, 5000000, 0);
            Number result = e.getBackend().reg_read(wide ? Arm64Const.UC_ARM64_REG_X0 : ArmConst.UC_ARM_REG_R0);
            return wide ? result.longValue() : result.longValue() & 0xffffffffL;
        }

        @Override
        public void close() throws java.io.IOException {
            e.close();
        }
    }

    @Test(timeout = 60000)
    public void iteratePhdrCallbackStackIsAligned() throws Exception {
        for (boolean wide : WIDTHS) {
            try (Fixture f = new Fixture(wide, true)) {
                UnidbgPointer callback = f.code.share(0x100, 0);
                // 回调记录自身调用点的 SP 并提前非零返回：结果应原样传出，帧在后回调后释放。
                f.write(callback,
                        "mov r3, sp; str r3, [r2]; mov r0, #7; bx lr",
                        "mov x3, sp; str x3, [x2]; mov w0, #7; ret");
                long result = f.call(f.iterate, callback.peer, f.data.peer);
                assertEquals("提前非零返回应作为枚举结果传出", 7L, result);
                long sp = wide ? f.data.getLong(0) : f.data.getInt(0) & 0xffffffffL;
                assertNotEquals(0, sp);
                if (wide) {
                    assertEquals("回调调用点 SP 应 16 字节对齐（入口垫字 + 终止字合计 16 字节）", 0, sp & 15);
                } else {
                    assertEquals("回调调用点 SP 应 8 字节对齐（入口压栈 20 + 终止字 4 = 24）", 0, sp & 7);
                }
                assertEquals("枚举帧应在后回调后释放", f.baseline, f.e.getMemory().getMemoryMap().size());
            }
        }
    }

    @Test(timeout = 60000)
    public void interleavedPhdrCallbacksReleaseOnlyTheReturningThreadsBuffer() throws Exception {
        for (boolean wide : WIDTHS) {
            Fixture f = new Fixture(wide, true);
            try {
                f.e.getSyscallHandler().setEnableThreadDispatcher(true);
                f.e.setStrictExecution(true);
                UnidbgPointer entry = f.code.share(0x100, 0);
                UnidbgPointer callback = f.code.share(0x200, 0);
                f.write(entry,
                        "mov r1, r0; ldr ip, [r1]; ldr r0, [r1, #8]; bx ip",
                        "mov x1, x0; ldr x16, [x1]; ldr x0, [x1, #8]; br x16");
                // 两线程依次进入并让出，再按进入顺序返回；后返回者必须仍能访问自己帧内的记录。
                f.write(callback,
                        "push {r4, r5, r7, lr}; mov r4, r0; mov r5, r2; mov r7, #158; svc #0;"
                                + " ldr r3, [r4]; str r3, [r5, #16]; mov r0, #1; pop {r4, r5, r7, pc}",
                        "stp x19, x20, [sp, #-16]!; mov x19, x0; mov x20, x2; mov x8, #124; svc #0;"
                                + " ldr x3, [x19]; str x3, [x20, #16]; mov w0, #1; ldp x19, x20, [sp], #16; ret");
                ThreadDispatcher d = f.e.getThreadDispatcher();
                for (int i = 0; i < 2; i++) {
                    UnidbgPointer buffer = f.data.share(0x400L * i, 0);
                    buffer.setPointer(0, UnidbgPointer.pointer(f.e, f.iterate));
                    buffer.setPointer(8, UnidbgPointer.pointer(f.e, callback.peer));
                    d.addThread(new MarshmallowThread(f.e, UnidbgPointer.pointer(f.e, entry.peer), buffer, null, 801 + i));
                }
                d.runThreads(2, TimeUnit.SECONDS);
                assertEquals(0, d.getTaskCount());
                long first = f.data.getLong(16);
                long second = f.data.share(0x400, 0).getLong(16);
                assertNotEquals("每个线程的回调都应记录到自己帧内的模块地址", 0, first);
                assertEquals("两线程应读到相同的模块记录", first, second);
                assertEquals("两个枚举帧都应按归属配对释放", f.baseline, f.e.getMemory().getMemoryMap().size());
            } finally {
                f.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void nestedEnumerationsPairFramesByCallOwnership() throws Exception {
        for (boolean wide : WIDTHS) {
            Fixture f = new Fixture(wide, true);
            try {
                UnidbgPointer leaf = f.code.share(0x100, 0);
                UnidbgPointer nested = f.code.share(0x200, 0);
                f.write(leaf,
                        "ldr r3, [r2]; add r3, r3, #1; str r3, [r2]; mov r0, #0; bx lr",
                        "ldr w3, [x2]; add w3, w3, #1; str w3, [x2]; mov w0, #0; ret");
                // 外层回调内嵌套一次枚举：同线程嵌套帧必须按归属配对，记录嵌套返回值后令外层提前停止。
                f.write(nested,
                        "push {r4-r6, lr}; mov r4, r2; ldr r0, [r4]; ldr r1, [r4, #4]; ldr r5, [r4, #8];"
                                + " blx r5; str r0, [r4, #0x100]; mov r0, #1; pop {r4-r6, pc}",
                        "stp x29, x30, [sp, #-16]!; mov x19, x2; ldr x0, [x19]; ldr x1, [x19, #8]; ldr x16, [x19, #16];"
                                + " blr x16; str w0, [x19, #0x100]; mov w0, #1; ldp x19, x30, [sp], #16; ret");
                int p = wide ? 8 : 4;
                f.data.setPointer(0, UnidbgPointer.pointer(f.e, leaf.peer));
                f.data.setPointer(p, UnidbgPointer.pointer(f.e, f.data.share(0x800, 0).peer));
                f.data.setPointer(2 * p, UnidbgPointer.pointer(f.e, f.iterate));
                f.data.setInt(0x800, 0);
                f.data.setInt(0x100, -1);
                long result = f.call(f.iterate, nested.peer, f.data.peer);
                assertEquals("外层枚举应在回调非零返回时提前停止", 1L, result);
                assertTrue("嵌套枚举应实际回调过叶子回调", f.data.share(0x800, 0).getInt(0) >= 1);
                assertEquals("嵌套枚举耗尽后应返回 0", 0, f.data.getInt(0x100));
                assertEquals("内外两个帧都应按归属配对释放", f.baseline, f.e.getMemory().getMemoryMap().size());
            } finally {
                f.close();
            }
        }
    }

    @Test(timeout = 60000)
    public void emptyEnumerationCallsNoCallbackAndFreesNullFrame() throws Exception {
        for (boolean wide : WIDTHS) {
            Fixture f = new Fixture(wide, false); // 不加载任何模块：枚举为空，回调不得被调用。
            try {
                UnidbgPointer leaf = f.code.share(0x100, 0);
                f.write(leaf,
                        "ldr r3, [r2]; add r3, r3, #1; str r3, [r2]; mov r0, #0; bx lr",
                        "ldr w3, [x2]; add w3, w3, #1; str w3, [x2]; mov w0, #0; ret");
                f.data.setInt(0, 0);
                long result = f.call(f.iterate, leaf.peer, f.data.peer);
                assertEquals("空枚举应返回 0", 0L, result);
                assertEquals("回调不应被调用", 0, f.data.getInt(0));
                assertEquals("空帧也应配对清理且无残留映射", f.baseline, f.e.getMemory().getMemoryMap().size());
            } finally {
                f.close();
            }
        }
    }

    @Test(timeout = 30000)
    public void ownershipMismatchFailsExplicitlyWithoutTakingOthersFrame() throws Exception {
        try (Fixture f = new Fixture(false, false)) {
            List<MemoryBlock> frames = new ArrayList<>();
            List<Integer> owners = new ArrayList<>();
            frames.add(null);
            owners.add(5);
            // 无调度任务（归属为 null）：不得匹配他人帧（归属=5），也不得把帧移出栈。
            try {
                PhdrOwnership.takeOwnedFrame(f.e, frames, owners);
                fail("归属不符应显式报错");
            } catch (IllegalStateException expected) {
                assertTrue("诊断应包含归属说明: " + expected.getMessage(), expected.getMessage().contains("phdr.owner"));
            }
            assertEquals(1, frames.size());
            assertEquals(1, owners.size());
            assertEquals(5, owners.get(0).intValue());
            assertNull(frames.get(0));
        }
    }
}
