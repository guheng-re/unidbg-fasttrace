package com.github.unidbg.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.arm.FunctionCall;

public interface RunnableTask {

    boolean canDispatch();

    void saveContext(Emulator<?> emulator);

    boolean isContextSaved();

    void restoreContext(Emulator<?> emulator);

    void destroy(Emulator<?> emulator);

    void setWaiter(Emulator<?> emulator, Waiter waiter);

    Waiter getWaiter();

    void setResult(Emulator<?> emulator, Number ret);

    void setDestroyListener(DestroyListener listener);

    void popContext(Emulator<?> emulator);

    void pushFunction(Emulator<?> emulator, FunctionCall call);
    FunctionCall popFunction(Emulator<?> emulator, long address);

    /** 异步任务没有同步返回值通道，不能把执行故障当成正常的数值返回。 */
    default boolean requiresStrictExecution() {
        return false;
    }

    /** 信号投递前把处理动作标志交给当前等待者，用于中断返回或系统调用重启语义。 */
    default void prepareSignalDelivery(Emulator<?> emulator, long actionFlags) {
    }

}
