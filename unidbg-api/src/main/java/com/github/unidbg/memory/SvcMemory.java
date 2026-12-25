package com.github.unidbg.memory;

import com.github.unidbg.Svc;
import com.github.unidbg.pointer.UnidbgPointer;

public interface SvcMemory extends StackMemory {

    UnidbgPointer allocate(int size, String label);

    UnidbgPointer allocateSymbolName(String name);

    UnidbgPointer registerSvc(Svc svc);

    Svc getSvc(int svcNumber);

    /**
     * 按名称查询 JNI 服务的 svc 编号（虚拟机创建后由 JNIEnv 函数表绑定流程登记）。
     * 名称精确匹配、区分大小写；未知、空、null 或虚拟机尚未创建时返回 -1。
     *
     * @param name JNI 函数名，例如 "GetMethodID"
     * @return 已登记的 svc 编号；未登记返回 -1
     */
    default int getJniSvcNumber(String name) {
        return -1;
    }

    /**
     * 按名称动态获取 JNI 服务对象：每次调用都按编号执行 {@link #getSvc(int)} 动态查询，不缓存对象。
     * 编号小于 0（即名称未登记）时返回 null。
     *
     * @param name JNI 函数名，精确匹配、区分大小写
     * @return 对应的 Svc 对象；未登记或虚拟机尚未创建时返回 null
     */
    default Svc getJniSvc(String name) {
        int number = getJniSvcNumber(name);
        return number < 0 ? null : getSvc(number);
    }

    /**
     * 跨模块内部绑定：把 JNI 函数名登记到已注册服务的入口地址上。
     * 默认实现不支持绑定，返回 false；支持绑定的 ARM 实现（ARMSvcMemory）在参数无效、
     * 地址未登记或重名冲突时抛 IllegalArgumentException，重名冲突拒绝覆盖且不改原绑定。
     *
     * @param name JNI 函数名
     * @param address 服务入口地址（内部忽略 thumb 位）
     * @return 默认实现不支持时返回 false；ARM 实现绑定成功或同编号重复绑定（幂等）返回 true
     * @throws IllegalArgumentException ARM 实现：名称无效、地址未登记或重名冲突
     */
    default boolean bindJniSvc(String name, long address) {
        return false;
    }

    MemRegion findRegion(long addr);

    long getBase();
    int getSize();

}
