package com.github.unidbg.spi;

import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.InterruptHook;
import com.github.unidbg.debugger.Breaker;
import com.github.unidbg.file.FileIO;
import com.github.unidbg.file.IOResolver;
import com.github.unidbg.file.NewFileIO;
import com.github.unidbg.serialize.Serializable;
import com.github.unidbg.thread.MainTask;
import com.github.unidbg.unix.FileListener;

/**
 * syscall handler
 * Created by zhkl0228 on 2017/5/9.
 */

public interface SyscallHandler<T extends NewFileIO> extends InterruptHook, Serializable {

    int DARWIN_SWI_SYSCALL = 0x80;

    /**
     * 后面添加的优先级高
     */
    void addIOResolver(IOResolver<T> resolver);

    int open(Emulator<T> emulator, String pathname, int oflags);

    void setVerbose(boolean verbose);
    boolean isVerbose();
    void setFileListener(FileListener fileListener);

    void setBreaker(Breaker breaker);

    void setEnableThreadDispatcher(boolean threadDispatcherEnabled);

    MainTask createSignalHandlerTask(Emulator<?> emulator, int sig);

    FileIO getFileIO(int fd);

    void closeFileIO(int fd);

    int addFileIO(T io);

    void destroy();

    /** 信号首次实际投递时的处理层副作用：SA_RESETHAND 生效、待决集合清理。 */
    default void onSignalDelivery(Emulator<?> emulator, int signal) { }

    /** 是否支持把引擎原生故障（未映射/权限/非法指令）转换为来宾信号。 */
    default boolean supportsNativeFaults() { return false; }

    /** 处理一次原生故障：返回 true 表示已转为来宾信号或进程终止，执行方返回 null 等待调度。 */
    default boolean handleNativeFault(Emulator<?> emulator, com.github.unidbg.arm.backend.NativeFault fault) { return false; }

}
