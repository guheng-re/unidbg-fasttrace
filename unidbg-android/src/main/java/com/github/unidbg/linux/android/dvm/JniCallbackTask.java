package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.linux.AndroidSyscallHandler;
import com.github.unidbg.linux.android.dvm.jni.ProxyDvmObject;
import com.github.unidbg.linux.thread.PThreadInternal;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.thread.ThreadTask;
import unicorn.Arm64Const;
import unicorn.ArmConst;

import java.util.ArrayList;
import java.util.List;

/** 一次性本地回调。登记时只解析入口和参数，首次调度才建立独立的线程栈及局部引用。 */
final class JniCallbackTask extends ThreadTask implements JniThreadTask {
    final BaseVM.LocalFrame frame = new BaseVM.LocalFrame();

    @Override public BaseVM.LocalFrame jniFrame() { return frame; }
    private final BaseVM vm;
    private final long entry;
    private final String signature;
    private final Object[] args;
    private final DvmObject<?> receiver;
    private UnidbgPointer tls;

    static int post(Emulator<?> emulator, DvmClass type, DvmObject<?> receiver, String method, Object[] args) {
        if (type.vm.getEmulator() != emulator || !(emulator.getSyscallHandler() instanceof AndroidSyscallHandler)) {
            throw new IllegalArgumentException("回调与虚拟机必须属于同一个安卓模拟器");
        }
        int start = method == null ? -1 : method.indexOf('(');
        if (start < 1 || !method.endsWith(")V")) {
            throw new IllegalArgumentException("异步回调需要完整的无返回值方法签名: " + method);
        }
        DvmMethod descriptor = new DvmMethod(type, method.substring(0, start), method.substring(start), receiver == type);
        Shorty[] types;
        try { types = descriptor.decodeArgsShorty(); }
        catch (IllegalStateException e) { throw new IllegalArgumentException("回调签名不合法: " + method, e); }
        Object[] values = args == null ? new Object[0] : java.util.Arrays.copyOf(args, args.length, Object[].class);
        if (values.length != types.length || values.length > 255) {
            throw new IllegalArgumentException("回调参数数量不匹配: " + method + ", 实际=" + values.length);
        }
        StringBuilder checked = new StringBuilder("(");
        for (int i = 0; i < types.length; i++) {
            checked.append(types[i]);
            if ("L;".equals(types[i].toString().replace("[", ""))) {
                throw new IllegalArgumentException("回调签名缺少对象类型: " + method);
            }
            Object value = values[i];
            switch (types[i].getType()) {
                case 'L':
                    if (value != null) {
                        DvmObject<?> object = ProxyDvmObject.createObject(type.vm, value);
                        DvmClass owner = object instanceof DvmClass ? (DvmClass) object : object.getObjectType();
                        if (owner == null || owner.vm != type.vm) { throw new IllegalArgumentException("回调对象不属于当前虚拟机"); }
                        values[i] = object;
                    }
                    break;
                case 'Z':
                    if (value instanceof Boolean) { values[i] = (Boolean) value ? 1 : 0; break; }
                    throw new IllegalArgumentException("回调参数应为布尔值: " + i);
                case 'C':
                    if (value instanceof Character) { values[i] = (int) (Character) value; break; }
                    throw new IllegalArgumentException("回调参数应为字符: " + i);
                case 'B': case 'S': case 'I': case 'J':
                    if (!(value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)) {
                        throw new IllegalArgumentException("回调参数应为整数: " + i);
                    }
                    long number = ((Number) value).longValue();
                    char kind = types[i].getType();
                    if (kind == 'B' && number != (byte) number || kind == 'S' && number != (short) number
                            || kind == 'I' && number != (int) number) {
                        throw new IllegalArgumentException("回调整数超出参数范围: " + i);
                    }
                    if (kind == 'J') { values[i] = number; }
                    else { values[i] = (int) number; }
                    break;
                default: throw new UnsupportedOperationException("异步回调暂不支持浮点参数: " + method);
            }
        }
        if (!checked.append(")V").toString().equals(descriptor.getArgs())) {
            throw new IllegalArgumentException("回调签名不合法: " + method);
        }
        long entry = type.findNativeFunction(emulator, method).peer;
        int tid = ((AndroidSyscallHandler) emulator.getSyscallHandler()).allocateCallbackThreadId(emulator);
        emulator.getThreadDispatcher().addThread(new JniCallbackTask(tid, type, receiver, method, entry, values));
        return tid;
    }

    private JniCallbackTask(int tid, DvmClass type, DvmObject<?> receiver, String method, long entry, Object[] args) {
        super(tid, type.vm.getEmulator().getReturnAddress());
        this.vm = type.vm;
        this.receiver = receiver;
        this.signature = type.getClassName() + "->" + method;
        this.entry = entry;
        this.args = args;
    }

    @Override public boolean requiresStrictExecution() { return true; }

    @Override public void setResult(Emulator<?> emulator, Number result) {
        if (frame.throwable != null) {
            throw new IllegalStateException(toThreadString() + " 有未处理的本地方法异常: " + frame.throwable.getObjectType());
        }
    }

    @Override protected Number runThread(AbstractEmulator<?> emulator) {
        Backend backend = emulator.getBackend();
        boolean wide = emulator.is64Bit();
        int width = emulator.getPointerSize();
        int threadRegister = wide ? Arm64Const.UC_ARM64_REG_TPIDR_EL0 : ArmConst.UC_ARM_REG_C13_C0_3;
        // 栈顶预留线程描述和本地存储，与普通线程共用栈槽分配、释放和回退逻辑。
        long top = allocateStack(emulator).peer;
        UnidbgPointer thread = UnidbgPointer.pointer(emulator, top - 0x600);
        thread.setMemory(0, 0x600, (byte) 0);
        PThreadInternal descriptor = PThreadInternal.create(emulator, thread);
        descriptor.tid = getId();
        descriptor.pack();
        tls = thread.share(wide ? 0xb0 : 0x48, 0x200);
        tls.setPointer(0, tls);
        tls.setPointer(width, thread);
        backend.reg_write(threadRegister, tls.peer);

        List<Long> words = new ArrayList<>();
        words.add(UnidbgPointer.nativeValue(vm.getJNIEnv()));
        words.add(Integer.toUnsignedLong(vm.addLocalObject(receiver)));
        for (Object arg : args) {
            if (arg == null || arg instanceof DvmObject) {
                words.add(Integer.toUnsignedLong(vm.addLocalObject((DvmObject<?>) arg)));
            } else if (!wide && arg instanceof Long) {
                if ((words.size() & 1) != 0) { words.add(0L); }
                words.add((Long) arg & 0xffffffffL);
                words.add((Long) arg >>> 32);
            } else {
                words.add(((Number) arg).longValue());
            }
        }
        // 不调用主线程的参数分配器，溢出的参数只能写入回调自己的栈。
        int registers = wide ? 8 : 4;
        long sp = (thread.peer - (long) Math.max(0, words.size() - registers) * width) & (wide ? -16L : -8L);
        UnidbgPointer stack = UnidbgPointer.pointer(emulator, sp);
        for (int i = 0; i < words.size(); i++) {
            long word = words.get(i);
            if (i < registers) { backend.reg_write((wide ? Arm64Const.UC_ARM64_REG_X0 : ArmConst.UC_ARM_REG_R0) + i, word); }
            else if (wide) { stack.setLong((long) (i - registers) * width, word); }
            else { stack.setInt((long) (i - registers) * width, (int) word); }
        }
        backend.reg_write(wide ? Arm64Const.UC_ARM64_REG_SP : ArmConst.UC_ARM_REG_SP, sp);
        backend.reg_write(wide ? Arm64Const.UC_ARM64_REG_LR : ArmConst.UC_ARM_REG_LR, until);
        return emulator.emulate(entry, until);
    }

    @Override public boolean setErrno(Emulator<?> emulator, int errno) {
        if (tls == null) { return false; }
        tls.setInt(2L * emulator.getPointerSize(), errno);
        return true;
    }

    @Override public void destroy(Emulator<?> emulator) {
        try { vm.deleteLocalRefs(frame); }
        finally { super.destroy(emulator); }
    }

    @Override public String toThreadString() { return "异步回调 " + signature + "，线程=" + getId(); }
}
