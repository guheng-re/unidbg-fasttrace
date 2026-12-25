package com.github.unidbg.linux.thread;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.linux.android.dvm.BaseVM;
import com.github.unidbg.linux.android.dvm.JniThreadTask;
import com.github.unidbg.linux.android.dvm.VM;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadTask;
import com.sun.jna.Pointer;
import unicorn.Arm64Const;
import unicorn.ArmConst;

public class MarshmallowThread extends ThreadTask implements JniThreadTask {

    /** 本线程独占的局部引用帧：工作线程内的 JNI 局部引用与待定异常不和主线程 callerFrame 混用。 */
    final BaseVM.LocalFrame frame = new BaseVM.LocalFrame();

    @Override
    public BaseVM.LocalFrame jniFrame() {
        return frame;
    }

    @Override
    public void destroy(Emulator<?> emulator) {
        // 线程结束清理：释放该线程帧持有的局部引用和异常，与异步回调任务的清理方式一致。
        if (emulator instanceof AndroidEmulator) {
            VM vm = ((AndroidEmulator) emulator).getDalvikVM();
            if (vm instanceof BaseVM) {
                ((BaseVM) vm).deleteLocalRefs(frame);
            }
        }
        super.destroy(emulator);
    }

    private final UnidbgPointer fn;
    private final UnidbgPointer thread;

    public MarshmallowThread(Emulator<?> emulator, UnidbgPointer fn, UnidbgPointer thread, Pointer tidptr, int tid) {
        super(tid, emulator.getReturnAddress());
        this.fn = fn;
        this.thread = thread;
        this.tidptr = tidptr;
    }

    @Override
    public void setExitStatus(int status) {
        super.setExitStatus(status);

        if (tidptr != null) {
            // set tid
            tidptr.setInt(0, 0);
        }
    }

    private Pointer errno;

    @Override
    public boolean setErrno(Emulator<?> emulator, int errno) {
        if (this.errno != null) {
            this.errno.setInt(0, errno);
            return true;
        }
        return super.setErrno(emulator, errno);
    }

    @Override
    public String toThreadString() {
        return String.format("MarshmallowThread tid=%d, fn=%s, arg=%s", id, fn, thread);
    }

    @Override
    protected Number runThread(AbstractEmulator<?> emulator) {
        Backend backend = emulator.getBackend();
        UnidbgPointer stack = allocateStack(emulator);
        if (emulator.is32Bit()) {
            Pointer tls = thread.share(0x48);
            this.errno = tls.share(8);
            backend.reg_write(ArmConst.UC_ARM_REG_R0, UnidbgPointer.nativeValue(thread));
            backend.reg_write(ArmConst.UC_ARM_REG_SP, stack.peer);
            backend.reg_write(ArmConst.UC_ARM_REG_C13_C0_3, UnidbgPointer.nativeValue(tls));
            backend.reg_write(ArmConst.UC_ARM_REG_LR, until);
        } else {
            Pointer tls = thread.share(0xb0);
            this.errno = tls.share(16);
            backend.reg_write(Arm64Const.UC_ARM64_REG_X0, UnidbgPointer.nativeValue(thread));
            backend.reg_write(Arm64Const.UC_ARM64_REG_SP, stack.peer);
            backend.reg_write(Arm64Const.UC_ARM64_REG_TPIDR_EL0, UnidbgPointer.nativeValue(tls));
            backend.reg_write(Arm64Const.UC_ARM64_REG_LR, until);
        }
        return emulator.emulate(this.fn.peer, until);
    }

    private Pointer tidptr;

    public void set_tid_address(Pointer tidptr) {
        this.tidptr = tidptr;
    }

    /** 线程号字（ctid）指针；线程退出时系统调用层按 CLONE_CHILD_CLEARTID 语义清零并唤醒等待者。 */
    public Pointer getTidptr() {
        return tidptr;
    }

}
