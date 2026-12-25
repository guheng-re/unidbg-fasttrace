package com.github.unidbg.signal;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.thread.RunnableTask;

public interface SignalTask extends RunnableTask {

    Number callHandler(SignalOps signalOps, AbstractEmulator<?> emulator);

    default int getSignalNumber() { return 0; }

    /** 是否正处于最内层信号处理中；clear_tid 唤醒等待者时只扫描处理中的信号帧。 */
    default boolean isHandling() {
        return false;
    }

    /** 同步故障信号不参与同类合并去重。 */
    default boolean isSynchronous() {
        return false;
    }

}
