package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.Svc;
import com.github.unidbg.arm.Arm64Svc;
import com.github.unidbg.arm.ArmSvc;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.memory.SvcMemory;
import com.github.unidbg.pointer.UnidbgPointer;
import org.junit.Test;

import java.io.IOException;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

/**
 * JNIEnv 函数表按名称查询 JNI 服务的测试：
 * 1. 表槽位首指令解码出的 svc 编号必须与 getJniSvcNumber 一致，getJniSvc 动态返回 getSvc(number) 的同一对象；
 * 2. 虚拟机创建前未登记任何绑定，查询返回 -1/null；
 * 3. 创建 VM 前额外 registerSvc(new Arm64Svc/ArmSvc...) 后，全部 JNI 编号整体 +1，且各实例（虚拟机）之间相互隔离；
 * 4. bindJniSvc：同编号重复绑定幂等返回 true，重名冲突抛 IllegalArgumentException（含名称诊断）
 *    且原绑定不变，未知地址或非法名称（含 null/空）同样抛 IllegalArgumentException。
 * 编号核对全部来自测试端解码真实首指令（64 位 instr>>>5&0xffff，32 位 instr&0xffffff），不反射、不猜槽位偏移。
 */
public class JniSvcLookupTest {

    /** JNIEnv 函数表槽位索引与对应 JNI 函数名。 */
    private static final Object[][] SLOTS = {
            {4, "GetVersion"},
            {33, "GetMethodID"},
            {34, "CallObjectMethod"},
            {35, "CallObjectMethodV"},
            {61, "CallVoidMethod"},
            {62, "CallVoidMethodV"}
    };

    @Test
    public void lookup64() throws IOException {
        AndroidEmulator base = newEmulator(true);
        AndroidEmulator extra = newEmulator(true);
        try {
            SvcMemory baseMemory = base.getSvcMemory();
            SvcMemory extraMemory = extra.getSvcMemory();

            // 创建 VM 前：未登记，查询 -1/null
            assertEquals(-1, extraMemory.getJniSvcNumber("GetVersion"));
            assertNull(extraMemory.getJniSvc("GetVersion"));

            VM baseVm = base.createDalvikVM();

            // 跨实例隔离：base 已创建 VM 并完成绑定，extra 仍未创建 VM，查不到
            assertEquals(-1, extraMemory.getJniSvcNumber("GetVersion"));
            assertNull(extraMemory.getJniSvc("GetVersion"));

            // 未知地址、非法名称绑定抛 IllegalArgumentException
            assertBindIllegalArgument(extraMemory, "GetVersion", 0x1234L);
            assertBindIllegalArgument(extraMemory, "1BadName", 0x1234L);

            // 创建 VM 前额外注册一个服务，之后所有 JNI 编号应整体 +1
            UnidbgPointer extraSvcPointer = extraMemory.registerSvc(new Arm64Svc("extra-before-vm") {
                @Override
                public long handle(Emulator<?> emulator) {
                    return 0;
                }
            });
            VM extraVm = extra.createDalvikVM();

            int[] baseNumbers = assertTableBindings(base, baseVm, baseMemory, true, null);
            int[] extraNumbers = assertTableBindings(extra, extraVm, extraMemory, true, baseNumbers);
            for (int i = 0; i < SLOTS.length; i++) {
                assertEquals("偏移+1: " + SLOTS[i][1], baseNumbers[i] + 1, extraNumbers[i]);
            }

            // 额外注册的服务本身可按地址绑定并查询
            int extraSvcNumber = decodeSvcNumber(true, extraSvcPointer);
            assertTrue(extraMemory.bindJniSvc("ExtraBound", extraSvcPointer.peer));
            assertEquals(extraSvcNumber, extraMemory.getJniSvcNumber("ExtraBound"));
            assertSame(extraMemory.getSvc(extraSvcNumber), extraMemory.getJniSvc("ExtraBound"));

            // 重复同编号绑定幂等（含带 thumb 位的奇数地址）
            UnidbgPointer extraGetVersion = tableSlot(extraVm, 4, extra);
            assertTrue(extraMemory.bindJniSvc("Conflicting", extraSvcPointer.peer));
            assertTrue(extraMemory.bindJniSvc("Conflicting", extraSvcPointer.peer | 1L));
            int conflictNumber = extraMemory.getJniSvcNumber("Conflicting");
            assertEquals(extraSvcNumber, conflictNumber);

            // 重名冲突：改绑到另一编号抛 IllegalArgumentException，异常信息含名称诊断，原绑定不变
            try {
                extraMemory.bindJniSvc("Conflicting", extraGetVersion.peer);
                fail("重名冲突应抛 IllegalArgumentException: Conflicting");
            } catch (IllegalArgumentException e) {
                String message = e.getMessage();
                assertTrue("冲突异常应含名称诊断: " + message, message != null && message.contains("Conflicting"));
            }
            assertEquals(conflictNumber, extraMemory.getJniSvcNumber("Conflicting"));
            assertSame(extraMemory.getSvc(conflictNumber), extraMemory.getJniSvc("Conflicting"));

            // 未知地址：已分配但未注册服务的地址
            UnidbgPointer unregistered = extraMemory.allocate(8, "unregistered-address");
            assertBindIllegalArgument(extraMemory, "SomeJniName", unregistered.peer);

            // 非法名称（地址已登记，排除地址因素）
            assertBindIllegalArgument(extraMemory, "1Bad", extraSvcPointer.peer);
            assertBindIllegalArgument(extraMemory, "Bad_Name", extraSvcPointer.peer);
            assertBindIllegalArgument(extraMemory, "", extraSvcPointer.peer);
            assertBindIllegalArgument(extraMemory, null, extraSvcPointer.peer);

            // base 实例：已绑定名称重复绑定幂等；自定义绑定不串到 extra 实例
            UnidbgPointer baseGetMethod = tableSlot(baseVm, 33, base);
            assertTrue(baseMemory.bindJniSvc("GetMethodID", baseGetMethod.peer));
            assertTrue(baseMemory.bindJniSvc("OnlyOnBase", baseGetMethod.peer));
            assertEquals(baseNumbers[1], baseMemory.getJniSvcNumber("OnlyOnBase"));
            assertEquals(-1, extraMemory.getJniSvcNumber("OnlyOnBase"));
            assertNull(extraMemory.getJniSvc("OnlyOnBase"));
            // extra 实例的绑定同样不串到 base
            assertEquals(-1, baseMemory.getJniSvcNumber("ExtraBound"));
            assertEquals(-1, baseMemory.getJniSvcNumber("Conflicting"));
        } finally {
            base.close();
            extra.close();
        }
    }

    @Test
    public void lookup32() throws IOException {
        AndroidEmulator base = newEmulator(false);
        AndroidEmulator extra = newEmulator(false);
        try {
            SvcMemory baseMemory = base.getSvcMemory();
            SvcMemory extraMemory = extra.getSvcMemory();

            // 创建 VM 前：未登记，查询 -1/null
            assertEquals(-1, extraMemory.getJniSvcNumber("GetMethodID"));
            assertNull(extraMemory.getJniSvc("GetMethodID"));

            VM baseVm = base.createDalvikVM();

            // 跨实例隔离：base 已绑定，extra 未创建 VM 仍查不到
            assertEquals(-1, extraMemory.getJniSvcNumber("GetMethodID"));
            assertNull(extraMemory.getJniSvc("GetMethodID"));

            // 创建 VM 前额外注册一个 ArmSvc，之后所有 JNI 编号应整体 +1
            extraMemory.registerSvc(new ArmSvc("extra-before-vm") {
                @Override
                public long handle(Emulator<?> emulator) {
                    return 0;
                }
            });
            VM extraVm = extra.createDalvikVM();

            int[] baseNumbers = assertTableBindings(base, baseVm, baseMemory, false, null);
            int[] extraNumbers = assertTableBindings(extra, extraVm, extraMemory, false, baseNumbers);
            for (int i = 0; i < SLOTS.length; i++) {
                assertEquals("偏移+1: " + SLOTS[i][1], baseNumbers[i] + 1, extraNumbers[i]);
            }

            // 重复同编号绑定幂等（含带 thumb 位的奇数地址）
            UnidbgPointer baseGetVersion = tableSlot(baseVm, 4, base);
            assertTrue(baseMemory.bindJniSvc("GetVersion", baseGetVersion.peer));
            assertTrue(baseMemory.bindJniSvc("GetVersion", baseGetVersion.peer | 1L));
            assertEquals(baseNumbers[0], baseMemory.getJniSvcNumber("GetVersion"));
        } finally {
            base.close();
            extra.close();
        }
    }

    private static AndroidEmulator newEmulator(boolean is64Bit) {
        return (is64Bit ? AndroidEmulatorBuilder.for64Bit() : AndroidEmulatorBuilder.for32Bit())
                .addBackendFactory(new Unicorn2Factory(true))
                .build();
    }

    /** 从 JNIEnv 函数表读取指定槽位的函数指针（两位宽：先取表指针，再按指针宽度取槽位）。 */
    private static UnidbgPointer tableSlot(VM vm, int slot, AndroidEmulator emulator) {
        UnidbgPointer env = (UnidbgPointer) vm.getJNIEnv();
        UnidbgPointer table = (UnidbgPointer) env.getPointer(0);
        return (UnidbgPointer) table.getPointer((long) slot * emulator.getPointerSize());
    }

    /** 解码服务入口真实首指令得到 svc 编号（64 位 svc #imm16，32 位 svc #imm24）。 */
    private static int decodeSvcNumber(boolean is64Bit, UnidbgPointer function) {
        int instr = function.getInt(0);
        if (is64Bit) {
            // ARM64: svc #imm16 编码为 0xd4000001 | (imm16 << 5)
            assertEquals("首指令不是 ARM64 svc: 0x" + Integer.toHexString(instr),
                    0xd4000001, instr & 0xffe0001f);
            return (instr >>> 5) & 0xffff;
        }
        // ARM32: svc #imm24 编码为 0xef000000 | imm24
        assertEquals("首指令不是 ARM32 svc: 0x" + Integer.toHexString(instr),
                0xef, (instr >>> 24) & 0xff);
        return instr & 0xffffff;
    }

    /**
     * 校验六个槽位：首指令解码编号与 getJniSvcNumber 一致，getJniSvc 动态返回 getSvc(number) 的同一对象；
     * 同时校验未命中（未知/空/null/大小写不一致）。按槽位顺序返回各编号。
     * expectedBase 非 null 时，额外校验每个编号等于基线实例编号 +1。
     */
    private static int[] assertTableBindings(AndroidEmulator emulator, VM vm, SvcMemory svcMemory,
                                             boolean is64Bit, int[] expectedBase) {
        int[] numbers = new int[SLOTS.length];
        for (int i = 0; i < SLOTS.length; i++) {
            String name = (String) SLOTS[i][1];
            UnidbgPointer function = tableSlot(vm, (Integer) SLOTS[i][0], emulator);
            int decoded = decodeSvcNumber(is64Bit, function);
            assertEquals(name + ": 首指令编号应与 getJniSvcNumber 一致",
                    decoded, svcMemory.getJniSvcNumber(name));
            Svc svc = svcMemory.getSvc(decoded);
            assertNotNull(name + ": 应有已注册服务", svc);
            assertSame(name + ": getJniSvc 应动态返回 getSvc(number) 同一对象",
                    svc, svcMemory.getJniSvc(name));
            assertSame(name + ": 重复调用仍为同一对象", svc, svcMemory.getJniSvc(name));
            if (expectedBase != null) {
                assertEquals("偏移+1: " + name, expectedBase[i] + 1, decoded);
            }
            numbers[i] = decoded;
        }
        // 未命中：未知名称、空、null、大小写不一致均 -1/null（精确匹配、区分大小写）
        assertEquals(-1, svcMemory.getJniSvcNumber("NoSuchJniFunction"));
        assertEquals(-1, svcMemory.getJniSvcNumber(""));
        assertEquals(-1, svcMemory.getJniSvcNumber(null));
        assertNull(svcMemory.getJniSvc("NoSuchJniFunction"));
        assertNull(svcMemory.getJniSvc(null));
        assertEquals(-1, svcMemory.getJniSvcNumber("getversion"));
        return numbers;
    }

    private static void assertBindIllegalArgument(SvcMemory svcMemory, String name, long address) {
        try {
            svcMemory.bindJniSvc(name, address);
            fail("应抛 IllegalArgumentException: name=" + name + ", address=0x" + Long.toHexString(address));
        } catch (IllegalArgumentException expected) {
            // 未知地址或非法名称
        }
    }
}
