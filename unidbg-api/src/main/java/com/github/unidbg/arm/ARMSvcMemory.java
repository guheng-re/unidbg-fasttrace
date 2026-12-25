package com.github.unidbg.arm;

import com.github.unidbg.Emulator;
import com.github.unidbg.Svc;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.memory.MemRegion;
import com.github.unidbg.memory.SvcMemory;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.spi.SyscallHandler;
import org.apache.commons.codec.binary.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import unicorn.UnicornConst;

import java.io.DataOutput;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class ARMSvcMemory implements SvcMemory {

    private static final Logger log = LoggerFactory.getLogger(ARMSvcMemory.class);

    private final Emulator<?> emulator;
    private UnidbgPointer base;

    public ARMSvcMemory(long base, int size, Emulator<?> emulator) {
        this.emulator = emulator;
        this.base = UnidbgPointer.pointer(emulator, base);
        assert this.base != null;
        this.base.setSize(size);

        this.baseAddr = base;
        this.size = size;

        Backend backend = emulator.getBackend();
        try {
            backend.mem_map(base, size, UnicornConst.UC_PROT_READ | UnicornConst.UC_PROT_EXEC);
        } catch (RuntimeException e) {
            if (base >= AndroidArm64Addresses.HEAP_BASE) {
                throw new IllegalStateException(AndroidArm64Addresses.unicornRequiredMessage(base), e);
            }
            throw e;
        }
    }

    @Override
    public void serialize(DataOutput out) {
        throw new UnsupportedOperationException();
    }

    private final long baseAddr;
    private final int size;

    @Override
    public long getBase() {
        return baseAddr;
    }

    @Override
    public int getSize() {
        return size;
    }

    private final List<MemRegion> memRegions = new ArrayList<>();

    @Override
    public MemRegion findRegion(long addr) {
        if (addr >= baseAddr && addr < baseAddr + size) {
            for (MemRegion region : memRegions) {
                if (addr >= region.begin && addr < region.end) {
                    return region;
                }
            }
        }
        return null;
    }

    @Override
    public UnidbgPointer allocate(int size, final String label) {
        size = ARM.alignSize(size);
        UnidbgPointer pointer = base.share(0, size);
        base = (UnidbgPointer) base.share(size);
        if (log.isDebugEnabled()) {
            log.debug("allocate size={}, label={}, base={}", size, label, base);
        }
        memRegions.add(new MemRegion(pointer.peer, pointer.peer, pointer.peer + size, UnicornConst.UC_PROT_READ | UnicornConst.UC_PROT_EXEC, null, 0) {
            @Override
            public String getName() {
                return label;
            }
        });
        return pointer;
    }

    private final Map<String, UnidbgPointer> symbolMap = new HashMap<>();

    @Override
    public UnidbgPointer allocateSymbolName(String name) {
        UnidbgPointer ptr = symbolMap.get(name);
        if (ptr == null) {
            byte[] nameBytes = name.getBytes();
            int size = nameBytes.length + 1;
            ptr = allocate(size, "Symbol." + name);
            ptr.write(0, Arrays.copyOf(nameBytes, size), 0, size);
            symbolMap.put(name, ptr);
        }
        return ptr;
    }

    private int thumbSvcNumber = 0;
    private int armSvcNumber = 0xff;

    private final Map<Integer, Svc> svcMap = new HashMap<>();

    /** JNI 服务入口地址（去掉 thumb 位）到实际 svc 编号的映射，registerSvc 时登记。 */
    private final Map<Long, Integer> jniSvcAddressMap = new HashMap<>();

    /** JNI 函数名到 svc 编号的映射，bindJniSvc 时登记。 */
    private final Map<String, Integer> jniSvcNameMap = new HashMap<>();

    @Override
    public Svc getSvc(int svcNumber) {
        return svcMap.get(svcNumber);
    }

    @Override
    public int getJniSvcNumber(String name) {
        if (name == null || name.isEmpty()) {
            return -1;
        }
        Integer number = jniSvcNameMap.get(name); // 精确匹配、区分大小写
        return number == null ? -1 : number;
    }

    @Override
    public boolean bindJniSvc(String name, long address) {
        if (name == null || !name.matches("[A-Za-z][A-Za-z0-9]*")) {
            throw new IllegalArgumentException("无效的 JNI 函数名: " + name);
        }
        Integer number = jniSvcAddressMap.get(address & ~1L); // 忽略 thumb 位反查已登记地址
        if (number == null) {
            throw new IllegalArgumentException("未知的 JNI 服务地址: 0x" + Long.toHexString(address));
        }
        Integer old = jniSvcNameMap.get(name);
        if (old != null) {
            if (old.intValue() == number.intValue()) {
                return true; // 同编号重复绑定，幂等
            }
            // 重名冲突：拒绝覆盖，保留原绑定不改
            throw new IllegalArgumentException("JNI 函数名冲突: " + name + " 已绑定编号 " + old + "，新地址对应编号 " + number);
        }
        jniSvcNameMap.put(name, number);
        return true;
    }

    @Override
    public UnidbgPointer registerSvc(Svc svc) {
        final int number;
        if (svc instanceof ThumbSvc) {
            if (emulator.is64Bit()) {
                throw new IllegalStateException("is 64 bit mode");
            }

            if (++thumbSvcNumber == SyscallHandler.DARWIN_SWI_SYSCALL) {
                thumbSvcNumber++;
            }
            number = thumbSvcNumber;
        } else if (svc instanceof ArmSvc || svc instanceof Arm64Svc) {
            if (svc instanceof ArmSvc && emulator.is64Bit()) {
                throw new IllegalStateException("is 64 bit mode");
            }
            if (svc instanceof Arm64Svc && !emulator.is64Bit()) {
                throw new IllegalStateException("is 32 bit mode");
            }

            if (++armSvcNumber == SyscallHandler.DARWIN_SWI_SYSCALL) {
                armSvcNumber++;
            }
            number = armSvcNumber;
        } else {
            throw new IllegalStateException("svc=" + svc);
        }
        if (svcMap.put(number, svc) != null) {
            throw new IllegalStateException();
        }
        UnidbgPointer pointer = svc.onRegister(this, number);
        if (pointer != null) {
            // 记录入口地址（忽略 thumb 位）到实际编号，供 bindJniSvc 反查
            jniSvcAddressMap.put(pointer.peer & ~1L, number);
        }
        return pointer;
    }

    @Override
    public final UnidbgPointer writeStackString(String str) {
        byte[] data = str.getBytes(StandardCharsets.UTF_8);
        return writeStackBytes(Arrays.copyOf(data, data.length + 1));
    }

    @Override
    public final UnidbgPointer writeStackBytes(byte[] data) {
        UnidbgPointer pointer = allocate(data.length, "writeStackBytes: " + Hex.encodeHexString(data));
        assert pointer != null;
        pointer.write(0, data, 0, data.length);
        return pointer;
    }

}
