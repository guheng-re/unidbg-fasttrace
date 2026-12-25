package com.github.unidbg.linux.signal;

import com.github.unidbg.signal.SigSet;
import com.github.unidbg.signal.SignalOps;
import com.github.unidbg.signal.UnixSigSet;
import com.github.unidbg.thread.PopContextException;

import java.util.function.Supplier;

/** 屏蔽范围跨越处理函数让出：首次进入复制并保存原掩码，叠加 sa_mask 与自身信号位；
 * 完成或失败恢复原掩码，挂起等待期间保持投递范围不被回写。 */
final class SignalMaskState {
    private boolean active;
    private SignalOps owner;
    private SigSet previous;
    private long previousBits;

    boolean active() { return active; }

    Number call(SignalOps ops, int signal, SigAction action, Supplier<Number> body) {
        if (!active) {
            owner = ops;
            SigSet current = ops.getSigMaskSet();
            long blocked = current == null ? 0 : current.getMask();
            // 旧集合按引用保存并记录位数；新集合专用于投递范围，避免直接回写原引用。
            previous = current;
            previousBits = blocked;
            active = true;
            long self = (action.getFlags() & SigAction.SA_NODEFER) == 0 ? 1L << (signal - 1) : 0;
            // 9、19 不可被屏蔽；sa_mask 与自身信号位叠加进投递范围。
            long unmaskable = (1L << 8) | (1L << 18);
            ops.setSigMaskSet(new UnixSigSet((blocked | action.getMask() | self) & ~unmaskable));
        } else if (owner != ops) {
            throw new IllegalStateException("信号处理函数的屏蔽范围所属线程发生变化");
        }
        try {
            Number result = body.get();
            if (result != null) {
                finish();
            }
            return result;
        } catch (PopContextException e) {
            throw e;
        } catch (RuntimeException | Error e) {
            // 失败同样恢复原掩码，不把投递范围遗留在任务上。
            finish();
            throw e;
        }
    }

    void finish() {
        if (!active) {
            return;
        }
        if (previous != null) {
            previous.setMask(previousBits);
        }
        owner.setSigMaskSet(previous);
        active = false;
        owner = null;
        previous = null;
        previousBits = 0;
    }
}
