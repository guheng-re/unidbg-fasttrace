package com.github.unidbg.linux.signal;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.memory.MemoryBlock;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.signal.AbstractSignalTask;
import com.github.unidbg.signal.SignalOps;
import com.github.unidbg.thread.RunnableTask;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public class SignalTask extends AbstractSignalTask {

    private final SigAction action;

    /** 信号帧正在处理：调度守卫与 clear_tid/计数唤醒都按此识别等待中的信号帧。 */
    private boolean handling;
    /** 故障路径外挂的 siginfo 块；随信号帧销毁释放。 */
    private MemoryBlock ownedSigInfo;
    /** 投递掩码范围：跨让出保持，完成或失败恢复原掩码。 */
    private final SignalMaskState mask = new SignalMaskState();
    /** 首次投递时确定的被中断对象：父任务或最内层处理中的信号帧。 */
    private RunnableTask interrupted;

    public SignalTask(int signum, SigAction action) {
        this(signum, action, null);
    }

    public SignalTask(int signum, SigAction action, Pointer sig_info) {
        super(signum);
        this.action = action;
        this.sig_info = sig_info;
    }

    /** 挂接外部 siginfo 块并接管其释放。 */
    public SignalTask withOwnedSigInfo(MemoryBlock block) {
        this.ownedSigInfo = block;
        this.sig_info = block.getPointer();
        return this;
    }

    /** 已记录的 siginfo 块指针；无记录时为 null，供同步消费拷贝输出。 */
    public Pointer getSigInfo() {
        return sig_info;
    }

    /** 同步故障信号（挂接外部 siginfo 块）不参与同类异步信号的合并去重。 */
    @Override
    public boolean isSynchronous() {
        return ownedSigInfo != null;
    }

    private Pointer sig_info;
    private UnidbgPointer stack;

    @Override
    public boolean isHandling() {
        return handling;
    }

    @Override
    public Number callHandler(SignalOps signalOps, AbstractEmulator<?> emulator) {
        // 首次进入即标记信号帧活动；挂起等待时掩码状态与被中断对象跨轮保持。
        handling = true;
        if (!mask.active()) {
            // 第一次实际投递的处理层副作用只发生一次：SA_RESETHAND 生效、待决清理、通知被中断者。
            emulator.getSyscallHandler().onSignalDelivery(emulator, signum);
            if (action == null || !action.hasHandler()) {
                // 默认动作信号（如解除屏蔽后送达）：按内核语义处置，不进入处理函数。
                if (SigAction.isIgnored(signum, action)) {
                    return 0;
                }
                if (SigAction.isStop(signum)) {
                    emulator.getThreadDispatcher().stopProcess(signum);
                } else {
                    emulator.getThreadDispatcher().terminateProcess(signum, SigAction.requestsCoreDump(signum));
                }
                return 0;
            }
            com.github.unidbg.thread.Task parent = emulator.get(com.github.unidbg.thread.Task.TASK_KEY);
            interrupted = parent;
            if (parent != null) {
                for (com.github.unidbg.signal.SignalTask signal : parent.getSignalTaskList()) {
                    if (signal != this && signal.isHandling()) {
                        interrupted = signal;
                    }
                }
            }
            if (interrupted != null && interrupted != parent) {
                interrupted.restoreContext(emulator);
            }
            // 标记被中断的等待者并移交处理动作标志：无 SA_RESTART 续跑返回 -EINTR，有 SA_RESTART 重试原指令。
            if (interrupted != null && interrupted.getWaiter() != null) {
                interrupted.getWaiter().onSignal(this);
            }
            if (interrupted != null) {
                interrupted.prepareSignalDelivery(emulator, action.getRawFlags());
            }
        }
        return mask.call(signalOps, signum, action, () -> {
            if (isContextSaved()) {
                return continueRun(emulator, emulator.getReturnAddress());
            }
            return runHandler(emulator);
        });
    }

    private MemoryBlock ucontext;

    private Number runHandler(AbstractEmulator<?> emulator) {
        Backend backend = emulator.getBackend();
        if (stack == null) {
            stack = allocateStack(emulator);
        }
        if (action.needSigInfo() && infoBlock == null && sig_info == null) {
            infoBlock = emulator.getMemory().malloc(128, true);
            infoBlock.getPointer().setInt(0, signum);
            sig_info = infoBlock.getPointer();
        }
        if (ucontext == null) {
            ucontext = emulator.getMemory().malloc(0x1000, true);
        }
        if (emulator.is32Bit()) {
            backend.reg_write(ArmConst.UC_ARM_REG_SP, stack.peer);
            backend.reg_write(ArmConst.UC_ARM_REG_R0, signum);
            backend.reg_write(ArmConst.UC_ARM_REG_R1, UnidbgPointer.nativeValue(sig_info)); // siginfo_t *info
            backend.reg_write(ArmConst.UC_ARM_REG_R2, UnidbgPointer.nativeValue(ucontext.getPointer()));
            backend.reg_write(ArmConst.UC_ARM_REG_LR, emulator.getReturnAddress());
        } else {
            backend.reg_write(Arm64Const.UC_ARM64_REG_SP, stack.peer);
            backend.reg_write(Arm64Const.UC_ARM64_REG_X0, signum);
            backend.reg_write(Arm64Const.UC_ARM64_REG_X1, UnidbgPointer.nativeValue(sig_info)); // siginfo_t *info
            backend.reg_write(Arm64Const.UC_ARM64_REG_X2, UnidbgPointer.nativeValue(ucontext.getPointer()));
            backend.reg_write(Arm64Const.UC_ARM64_REG_LR, emulator.getReturnAddress());
        }
        return emulator.emulate(action.getSaHandler(), emulator.getReturnAddress());
    }

    @Override
    public String toThreadString() {
        return "SignalTask sa_handler=0x" + Long.toHexString(action.getSaHandler()) + ", stack=" + stack + ", signum=" + signum;
    }

    private MemoryBlock infoBlock;

    @Override
    public void destroy(Emulator<?> emulator) {
        super.destroy(emulator);

        if (ucontext != null) {
            ucontext.free();
            ucontext = null;
        }
        if (infoBlock != null) {
            infoBlock.free();
            infoBlock = null;
        }
        if (ownedSigInfo != null) {
            ownedSigInfo.free();
            ownedSigInfo = null;
        }
    }

}
