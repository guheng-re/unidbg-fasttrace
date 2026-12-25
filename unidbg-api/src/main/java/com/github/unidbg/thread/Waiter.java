package com.github.unidbg.thread;

import com.github.unidbg.Emulator;
import com.github.unidbg.signal.SignalTask;

public interface Waiter {

    boolean canDispatch();

    void onContinueRun(Emulator<?> emulator);

    void onSignal(SignalTask task);

    /** 首次实际投递时移交处理动作标志；默认留待续跑时判定，FutexWaiter 据此记录重启意图。 */
    default void onSignalDelivery(Emulator<?> emulator, long actionFlags) {
    }

    /** 同步信号等待优先消费匹配项，不将它派发为处理函数。 */
    default boolean isWaitingForSignal(int signal) {
        return false;
    }

    /** 没有可运行任务时允许把控制权交回调用方，等待外部输入或时钟推进。 */
    default boolean canYieldWhenIdle() {
        return false;
    }

    /** 可由宿主时间唤醒的剩余时长；最大值表示须等待外部输入或虚拟时钟。 */
    default long idleWaitNanos() {
        return Long.MAX_VALUE;
    }
}
