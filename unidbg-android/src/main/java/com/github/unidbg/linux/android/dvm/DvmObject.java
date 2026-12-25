package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.Emulator;
import com.github.unidbg.Module;
import com.github.unidbg.linux.android.dvm.jni.ProxyDvmObject;
import com.github.unidbg.memory.MemoryBlock;
import com.github.unidbg.pointer.UnidbgPointer;
import com.sun.jna.Pointer;

import java.util.ArrayList;
import java.util.List;

public class DvmObject<T> extends Hashable {

    private final DvmClass objectType;
    protected T value;
    private final BaseVM vm;

    protected DvmObject(DvmClass objectType, T value) {
        this(objectType == null ? null : objectType.vm, objectType, value);
    }

    private DvmObject(BaseVM vm, DvmClass objectType, T value) {
        this.vm = vm;
        this.objectType = objectType;
        this.value = value;
    }

    @SuppressWarnings("unchecked")
    final void setValue(Object obj) {
        this.value = (T) obj;
    }

    public T getValue() {
        return value;
    }

    public DvmClass getObjectType() {
        return objectType;
    }

    protected boolean isInstanceOf(DvmClass dvmClass) {
        return objectType != null && objectType.isInstance(dvmClass);
    }

    /** 登记一次实例本地回调，返回任务编号；不在登记处调用来宾代码。 */
    public final int postJniMethod(Emulator<?> emulator, String method, Object... args) {
        if (objectType == null) { throw new IllegalStateException("实例回调缺少对象类型"); }
        return JniCallbackTask.post(emulator, objectType, this, method, args);
    }

    // 在进入清理局部引用的保护块之前拒绝重入，避免误删正在执行的调用帧：
    // 运行中直接拒绝；存在挂起主任务时也必须在这里拒绝，
    // 否则调度器拒绝与 finally 清理会把 resume 仍需要的帧删掉。
    static void checkSynchronousEntry(Emulator<?> emulator) {
        if (emulator.isRunning()) { throw new IllegalStateException("模拟执行中只能登记异步回调"); }
        // 与 runMainForResult 的挂起判定一致：主任务未结束即视为挂起；拒绝必须早于任何引用变化。
        for (com.github.unidbg.thread.Task task : emulator.getThreadDispatcher().getAllTasks()) {
            if (task.isMainThread() && !task.isFinish()) {
                throw new IllegalStateException("存在挂起的主任务；用 resume() 继续，或经 postJniMethod/postStaticJniMethod 登记异步回调");
            }
        }
    }

    /** 执行同步调用并返回原始结果：重入检查在任何引用变化之前完成；
     * 挂起返回 null 时不伪造成值、也不清理帧，原任务可稍后经 resume() 继续；
     * 调用抛出时照旧清理当前帧的局部引用。 */
    static Number callSynchronously(Emulator<?> emulator, BaseVM vm, DvmClass objectType, DvmObject<?> thisObj, String method, Object... args) {
        return callSynchronously(emulator, vm, objectType, thisObj, true, method, args);
    }

    /** releaseOnComplete 为 false 时（对象返回入口）不登记自动清理：
     * 返回对象必须在调用者读取之后再释放，改由公有恢复方法转换后清理。 */
    static Number callSynchronously(Emulator<?> emulator, BaseVM vm, DvmClass objectType, DvmObject<?> thisObj, boolean releaseOnComplete, String method, Object... args) {
        checkSynchronousEntry(emulator);
        Number number;
        try {
            number = callJniMethod(emulator, vm, objectType, thisObj, method, args);
        } catch (RuntimeException failure) {
            // 按真实任务状态处理：主任务仍挂起（错误来自新投递的异步回调等其它任务）时保留引用。
            // 整数/void 入口把清理挂接到主任务完成；对象返回入口不提前登记销毁清理
            // （恢复方法要在读到对象之后才清理，销毁动作会抢在取值前清空帧）。
            // 主任务自身失败（已移出调度）时才立即清理当前帧。
            if (releaseOnComplete) {
                if (!attachFrameReleaseOnComplete(emulator, vm)) {
                    vm.deleteLocalRefs();
                }
            } else if (findSuspendedMain(emulator) == null) {
                vm.deleteLocalRefs();
            }
            throw failure;
        }
        if (number == null) {
            // 本次调用挂起在等待中：帧与引用保留给恢复路径，不在此清理。
            if (releaseOnComplete) {
                attachFrameReleaseOnComplete(emulator, vm);
            }
            throw new IllegalStateException("同步调用挂起等待: " + method + "；用 resume() 恢复原任务，或登记异步回调");
        }
        return number;
    }

    /** 挂起确认后把本次调用帧的清理动作关联到对应主任务的销毁：
     * 捕获显式帧实例，不覆盖既有销毁监听器，也不触碰工作线程/回调的独占帧。
     * 返回是否找到并挂接到仍活跃的主任务。 */
    private static boolean attachFrameReleaseOnComplete(Emulator<?> emulator, BaseVM vm) {
        BaseVM.LocalFrame frame = vm.localFrame();
        for (com.github.unidbg.thread.Task task : emulator.getThreadDispatcher().getAllTasks()) {
            if (task.isMainThread() && !task.isFinish() && task instanceof com.github.unidbg.thread.BaseTask) {
                ((com.github.unidbg.thread.BaseTask) task).addDestroyAction(() -> vm.deleteLocalRefs(frame));
                return true;
            }
        }
        return false;
    }

    /** 恢复入口的实例归属校验：传入的模拟器必须属于本虚拟机，且确有挂起的主任务可恢复。 */
    final void checkResumeOwner(Emulator<?> emulator, String resumeMethod) {
        if (vm.getEmulator() != emulator) {
            throw new IllegalStateException("传入的模拟器不属于本虚拟机；请用本虚拟机对象上的 " + resumeMethod + " 恢复");
        }
        if (findSuspendedMain(emulator) == null) {
            throw new IllegalStateException("没有挂起的主任务可恢复；先让类型化同步调用挂起，再用 " + resumeMethod + " 恢复");
        }
    }

    private static com.github.unidbg.thread.Task findSuspendedMain(Emulator<?> emulator) {
        for (com.github.unidbg.thread.Task task : emulator.getThreadDispatcher().getAllTasks()) {
            if (task.isMainThread() && !task.isFinish()) {
                return task;
            }
        }
        return null;
    }

    /** 恢复挂起的同步 JNI 调用并返回原始 Number 结果；仍在挂起时返回 null，可再次恢复。
     * 普通 ThreadDispatcher.resume() 的 Number 语义保持不变，本方法不额外清理局部引用。 */
    public Number resumeJniCall(Emulator<?> emulator) {
        if (emulator.isRunning()) {
            throw new IllegalStateException("模拟执行中不能重入 resume；请在宿主线程的调度边界调用");
        }
        return emulator.getThreadDispatcher().resume();
    }

    /** 恢复挂起的对象返回同步调用：正常完成时先把对象取出，再在 finally 中清理局部引用；
     * 仍在挂起时返回 null，唤醒等待者可再次调用。对象读取始终先于清理。
     * 恢复前校验模拟器归属与挂起状态，防止推进错误的实例或清理错误的帧。 */
    public <V extends DvmObject<?>> V resumeJniCallObject(Emulator<?> emulator) {
        if (objectType == null) {
            throw new IllegalStateException("objectType is null");
        }
        return resumeObjectCall(emulator, "resumeJniCallObject");
    }

    /** 对象恢复的共有逻辑，供实例与静态入口调用：先完成模拟器归属、挂起状态与非重入校验；
     * 恢复抛出时按主任务真实状态处理——主任务自身失败（已移出调度）则清理局部引用并原样抛出，
     * 错误来自其它任务且父任务仍挂起则保留引用供下次恢复；仍挂起返回 null 不清理，取到对象后才清理。 */
    final <V extends DvmObject<?>> V resumeObjectCall(Emulator<?> emulator, String resumeMethod) {
        checkResumeOwner(emulator, resumeMethod);
        if (emulator.isRunning()) {
            throw new IllegalStateException("模拟执行中不能重入 resume；请在宿主线程的调度边界调用");
        }
        Number number;
        try {
            number = emulator.getThreadDispatcher().resume();
        } catch (RuntimeException failure) {
            // 主任务自身失败已不在调度中：无父任务保留，清理帧后原样抛出；
            // 父任务仍挂起时不误删它的局部引用。
            if (findSuspendedMain(emulator) == null) {
                vm.deleteLocalRefs();
            }
            throw failure;
        }
        if (number == null) {
            // 仍在挂起：不清理，唤醒等待者可再次恢复。
            return null;
        }
        try {
            return vm.getObject(number.intValue());
        } finally {
            // 对象已取到：清理调用帧。
            vm.deleteLocalRefs();
        }
    }

    @SuppressWarnings("unused")
    public void callJniMethod(Emulator<?> emulator, String method, Object...args) {
        if (objectType == null) {
            throw new IllegalStateException("objectType is null");
        }
        callSynchronously(emulator, vm, objectType, this, method, args);
        vm.deleteLocalRefs();
    }

    @SuppressWarnings("unused")
    public boolean callJniMethodBoolean(Emulator<?> emulator, String method, Object...args) {
        return BaseVM.valueOf(callJniMethodInt(emulator, method, args));
    }

    @SuppressWarnings("unused")
    public int callJniMethodInt(Emulator<?> emulator, String method, Object...args) {
        if (objectType == null) {
            throw new IllegalStateException("objectType is null");
        }
        Number number = callSynchronously(emulator, vm, objectType, this, method, args);
        try {
            return number.intValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    @SuppressWarnings("unused")
    public long callJniMethodLong(Emulator<?> emulator, String method, Object...args) {
        if (objectType == null) {
            throw new IllegalStateException("objectType is null");
        }
        Number number = callSynchronously(emulator, vm, objectType, this, method, args);
        try {
            return number.longValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    @SuppressWarnings("unused")
    public <V extends DvmObject<?>> V callJniMethodObject(Emulator<?> emulator, String method, Object...args) {
        if (objectType == null) {
            throw new IllegalStateException("objectType is null");
        }
        // 对象返回入口：挂起时不登记自动清理，读取交给 resumeJniCallObject。
        Number number = callSynchronously(emulator, vm, objectType, this, false, method, args);
        try {
            return objectType.vm.getObject(number.intValue());
        } finally {
            vm.deleteLocalRefs();
        }
    }

    public float callJniMethodFloat(Emulator<?> emulator, String method, Object...args) {
        Number number = callSynchronously(emulator, vm, objectType, this, method, args);
        try {
            return number.floatValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    protected static Number callJniMethod(Emulator<?> emulator, VM vm, DvmClass objectType, DvmObject<?> thisObj, String method, Object...args) {
        UnidbgPointer fnPtr = objectType.findNativeFunction(emulator, method);
        vm.addLocalObject(thisObj);
        List<Object> list = new ArrayList<>(10);
        list.add(vm.getJNIEnv());
        list.add(thisObj.hashCode());
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof Boolean) {
                    list.add((Boolean) arg ? VM.JNI_TRUE : VM.JNI_FALSE);
                    continue;
                } else if(arg instanceof Hashable) {
                    list.add(arg.hashCode()); // dvm object

                    if(arg instanceof DvmObject) {
                        vm.addLocalObject((DvmObject<?>) arg);
                    }
                    continue;
                } else if (arg instanceof DvmAwareObject ||
                        arg instanceof String ||
                        arg instanceof byte[] ||
                        arg instanceof short[] ||
                        arg instanceof int[] ||
                        arg instanceof float[] ||
                        arg instanceof double[] ||
                        arg instanceof Enum) {
                    DvmObject<?> obj = ProxyDvmObject.createObject(vm, arg);
                    list.add(obj.hashCode());
                    vm.addLocalObject(obj);
                    continue;
                }

                list.add(arg);
            }
        }
        return Module.emulateFunction(emulator, fnPtr.peer, list.toArray());
    }

    @Override
    public String toString() {
        if (value instanceof Enum) {
            return value.toString();
        }

        if (objectType == null) {
            return getClass().getSimpleName() + "{" +
                    "value=" + value +
                    '}';
        }

        return objectType.getName() + "@" + Integer.toHexString(hashCode());
    }

    protected MemoryBlock memoryBlock;

    protected final UnidbgPointer allocateMemoryBlock(Emulator<?> emulator, int length) {
        if (memoryBlock == null) {
            memoryBlock = emulator.getMemory().malloc(length, true);
        }
        return memoryBlock.getPointer();
    }

    protected final void freeMemoryBlock(Pointer pointer) {
        if (this.memoryBlock != null && (pointer == null || this.memoryBlock.isSame(pointer))) {
            this.memoryBlock.free();
            this.memoryBlock = null;
        }
    }

    final void onDeleteRef() {
        freeMemoryBlock(null);
    }

}
