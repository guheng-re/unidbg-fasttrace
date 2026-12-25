package com.github.unidbg.linux.android.dvm;

import com.github.unidbg.Emulator;
import com.github.unidbg.Module;
import com.github.unidbg.Symbol;
import com.github.unidbg.pointer.UnidbgPointer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

public class DvmClass extends DvmObject<Class<?>> {

    private static final Logger log = LoggerFactory.getLogger(DvmClass.class);

    private static final String ROOT_CLASS = "java/lang/Class";

    public final BaseVM vm;
    private final DvmClass superClass;
    private final DvmClass[] interfaceClasses;
    private final String className;

    protected DvmClass(BaseVM vm, String className, DvmClass superClass, DvmClass[] interfaceClasses) {
        this(vm, className, superClass, interfaceClasses, null);
    }

    protected DvmClass(BaseVM vm, String className, DvmClass superClass, DvmClass[] interfaceClasses, Class<?> value) {
        super(ROOT_CLASS.equals(className) ? null : vm.resolveClass(ROOT_CLASS), value);
        this.vm = vm;
        this.superClass = superClass;
        this.interfaceClasses = interfaceClasses;
        this.className = className;
    }

    @SuppressWarnings("unused")
    public DvmClass getSuperclass() {
        return superClass;
    }

    @SuppressWarnings("unused")
    public DvmClass[] getInterfaces() {
        return interfaceClasses;
    }

    @Override
    public DvmClass getObjectType() {
        if (ROOT_CLASS.equals(className)) {
            return this;
        }

        return super.getObjectType();
    }

    public String getClassName() {
        return className;
    }

    public String getName() {
        return className.replace('/', '.');
    }

    public DvmObject<?> newObject(Object value) {
        return new DvmObject<>(this, value);
    }

    DvmObject<?> allocObject() {
        String signature = this.getClassName() + "->allocObject";
        if (log.isDebugEnabled()) {
            log.debug("allocObject signature={}", signature);
        }
        BaseVM vm = this.vm;
        return checkJni(vm, this).allocObject(vm, this, signature);
    }

    private final Map<Integer, DvmMethod> staticMethodMap = new HashMap<>();

    final DvmMethod getStaticMethod(int hash) {
        DvmMethod method = staticMethodMap.get(hash);
        if (method == null && superClass != null) {
            method = superClass.getStaticMethod(hash);
        }
        if (method == null) {
            for (DvmClass interfaceClass : interfaceClasses) {
                method = interfaceClass.getStaticMethod(hash);
                if (method != null) {
                    break;
                }
            }
        }
        if (method == null) {
            method = vm.findStaticMethod(hash);
        }
        return method;
    }

    int getStaticMethodID(String methodName, String args) {
        String signature = getClassName() + "->" + methodName + args;
        int hash = signature.hashCode();
        if (log.isDebugEnabled()) {
            log.debug("getStaticMethodID signature={}, hash=0x{}", signature, Long.toHexString(hash));
        }
        if (checkJni(vm, this).acceptMethod(this, signature, true)) {
            if (!staticMethodMap.containsKey(hash)) {
                DvmMethod method = new DvmMethod(this, methodName, args, true);
                staticMethodMap.put(hash, method);
                vm.registerStaticMethod(hash, method);
            }
            return hash;
        } else {
            return 0;
        }
    }

    private final Map<Integer, DvmMethod> methodMap = new HashMap<>();

    final DvmMethod getMethod(int hash) {
        DvmMethod method = methodMap.get(hash);
        if (method == null && superClass != null) {
            method = superClass.getMethod(hash);
        }
        if (method == null && interfaceClasses != null) {
            for (DvmClass interfaceClass : interfaceClasses) {
                method = interfaceClass.getMethod(hash);
                if (method != null) {
                    break;
                }
            }
        }
        if (method == null) {
            method = vm.findInstanceMethod(hash);
        }
        return method;
    }

    int getMethodID(String methodName, String args) {
        String signature = getClassName() + "->" + methodName + args;
        int hash = signature.hashCode();
        if (log.isDebugEnabled()) {
            log.debug("getMethodID signature={}, hash=0x{}", signature, Long.toHexString(hash));
        }
        if (vm.jni == null || vm.jni.acceptMethod(this, signature, false)) {
            if (!methodMap.containsKey(hash)) {
                DvmMethod method = new DvmMethod(this, methodName, args, false);
                methodMap.put(hash, method);
                vm.registerInstanceMethod(hash, method);
            }
            return hash;
        } else {
            return 0;
        }
    }

    private final Map<Integer, DvmField> fieldMap = new HashMap<>();

    final DvmField getField(int hash) {
        DvmField field = fieldMap.get(hash);
        if (field == null && superClass != null) {
            field = superClass.getField(hash);
        }
        if (field == null) {
            for (DvmClass interfaceClass : interfaceClasses) {
                field = interfaceClass.getField(hash);
                if (field != null) {
                    break;
                }
            }
        }
        if (field == null) {
            field = vm.findInstanceField(hash);
        }
        return field;
    }

    int getFieldID(String fieldName, String fieldType) {
        String signature = getClassName() + "->" + fieldName + ":" + fieldType;
        int hash = signature.hashCode();
        if (log.isDebugEnabled()) {
            log.debug("getFieldID signature={}, hash=0x{}", signature, Long.toHexString(hash));
        }
        if (vm.jni == null || vm.jni.acceptField(this, signature, false)) {
            if (!fieldMap.containsKey(hash)) {
                DvmField field = new DvmField(this, fieldName, fieldType, false);
                fieldMap.put(hash, field);
                vm.registerInstanceField(hash, field);
            }
            return hash;
        } else {
            return 0;
        }
    }

    private final Map<Integer, DvmField> staticFieldMap = new HashMap<>();

    final DvmField getStaticField(int hash) {
        DvmField field = staticFieldMap.get(hash);
        if (field == null && superClass != null) {
            field = superClass.getStaticField(hash);
        }
        if (field == null) {
            for (DvmClass interfaceClass : interfaceClasses) {
                field = interfaceClass.getStaticField(hash);
                if (field != null) {
                    break;
                }
            }
        }
        if (field == null) {
            field = vm.findStaticField(hash);
        }
        return field;
    }

    int getStaticFieldID(String fieldName, String fieldType) {
        String signature = getClassName() + "->" + fieldName + ":" + fieldType;
        int hash = signature.hashCode();
        if (log.isDebugEnabled()) {
            log.debug("getStaticFieldID signature={}, hash=0x{}", signature, Long.toHexString(hash));
        }
        if (vm.jni == null || vm.jni.acceptField(this, signature, true)) {
            if (!staticFieldMap.containsKey(hash)) {
                DvmField field = new DvmField(this, fieldName, fieldType, true);
                staticFieldMap.put(hash, field);
                vm.registerStaticField(hash, field);
            }
            return hash;
        } else {
            return 0;
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        DvmClass dvmClass = (DvmClass) o;
        return Objects.equals(getClassName(), dvmClass.getClassName());
    }

    @Override
    public int hashCode() {
        return vm.hash(getClassName());
    }

    @Override
    public String toString() {
        return "class " + getClassName();
    }

    final Map<String, UnidbgPointer> nativesMap = new HashMap<>();

    public final UnidbgPointer findNativeFunction(Emulator<?> emulator, String method) {
        UnidbgPointer fnPtr = nativesMap.get(method);
        int index = method.indexOf('(');
        if (fnPtr == null && index == -1) {
            index = method.length();
        }
        StringBuilder builder = new StringBuilder();
        builder.append("Java_");
        mangleForJni(builder, getClassName());
        builder.append("_");
        mangleForJni(builder, method.substring(0, index));
        String symbolName = builder.toString();
        if (fnPtr == null) {
            for (Module module : emulator.getMemory().getLoadedModules()) {
                Symbol symbol = module.findSymbolByName(symbolName, false);
                if (symbol != null) {
                    fnPtr = (UnidbgPointer) symbol.createPointer(emulator);
                    break;
                }
            }
        }
        if (fnPtr == null) {
            throw new IllegalArgumentException("find method failed: " + method);
        }
        if (vm.verbose) {
            System.out.printf("Find native function %s => %s%n", symbolName, fnPtr);
        }
        return fnPtr;
    }

    private static void mangleForJni(StringBuilder builder, String name) {
        char[] chars = name.toCharArray();
        for (char c : chars) {
            if ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')) {
                builder.append(c);
            } else if (c == '.' || c == '/') {
                builder.append("_");
            } else if (c == '_') {
                builder.append("_1");
            } else if (c == ';') {
                builder.append("_2");
            } else if (c == '[') {
                builder.append("_3");
            } else {
                builder.append(String.format("_0%04x", c & 0xffff));
            }
        }
    }
    
    /** 登记一次静态本地回调，返回任务编号；在下一轮线程调度执行，不重入当前模拟。 */
    public final int postStaticJniMethod(Emulator<?> emulator, String method, Object... args) {
        return JniCallbackTask.post(emulator, this, this, method, args);
    }

    public void callStaticJniMethod(Emulator<?> emulator, String method, Object...args) {
        callSynchronously(emulator, vm, this, this, method, args);
        vm.deleteLocalRefs();
    }

    @SuppressWarnings("unused")
    public boolean callStaticJniMethodBoolean(Emulator<?> emulator, String method, Object...args) {
        return BaseVM.valueOf(callStaticJniMethodInt(emulator, method, args));
    }

    @SuppressWarnings("unused")
    public int callStaticJniMethodInt(Emulator<?> emulator, String method, Object...args) {
        Number number = callSynchronously(emulator, vm, this, this, method, args);
        try {
            return number.intValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    public float callStaticJniMethodFloat(Emulator<?> emulator, String method, Object...args) {
        Number number = callSynchronously(emulator, vm, this, this, method, args);
        try {
            return number.floatValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    @SuppressWarnings("unused")
    public long callStaticJniMethodLong(Emulator<?> emulator, String method, Object...args) {
        Number number = callSynchronously(emulator, vm, this, this, method, args);
        try {
            return number.longValue();
        } finally {
            vm.deleteLocalRefs();
        }
    }

    @SuppressWarnings("unused")
    public <T extends DvmObject<?>> T callStaticJniMethodObject(Emulator<?> emulator, String method, Object...args) {
        // 对象返回入口：挂起时不登记自动清理，读取交给 resumeStaticJniCallObject。
        Number number = callSynchronously(emulator, vm, this, this, false, method, args);
        try {
            return vm.getObject(number.intValue());
        } finally {
            vm.deleteLocalRefs();
        }
    }

    /** 恢复挂起的静态同步 JNI 调用并返回原始 Number 结果；仍在挂起时返回 null，可再次恢复。 */
    public Number resumeStaticJniCall(Emulator<?> emulator) {
        if (emulator.isRunning()) {
            throw new IllegalStateException("模拟执行中不能重入 resume；请在宿主线程的调度边界调用");
        }
        return emulator.getThreadDispatcher().resume();
    }

    /** 恢复挂起的对象返回静态同步调用：正常完成时先把对象取出，再在 finally 中清理局部引用；
     * 仍在挂起时返回 null，唤醒等待者可再次调用。对象读取始终先于清理。
     * 恢复前校验模拟器归属与挂起状态，防止推进错误的实例或清理错误的帧。 */
    public <T extends DvmObject<?>> T resumeStaticJniCallObject(Emulator<?> emulator) {
        return resumeObjectCall(emulator, "resumeStaticJniCallObject");
    }

    final boolean isInstance(DvmClass dvmClass) {
        if (dvmClass == this) {
            return true;
        }

        for (DvmClass dc : interfaceClasses) {
            if (dc == dvmClass) {
                return true;
            }
        }
        if (superClass != null) {
            return superClass.isInstance(dvmClass);
        } else {
            return false;
        }
    }

    private JniFunction jni;

    protected final void setJni(JniFunction jni) {
        this.jni = jni;
    }

    final Jni getJni() {
        return jni;
    }

    public void setMethodId(int methodID, DvmMethod dvmMethod) {
        if (!staticMethodMap.containsKey(methodID)) {
            staticMethodMap.put(methodID, dvmMethod);
        }
        if (!methodMap.containsKey(methodID)) {
            methodMap.put(methodID, dvmMethod);
        }
    }
}
