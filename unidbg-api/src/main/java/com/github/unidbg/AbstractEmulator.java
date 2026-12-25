package com.github.unidbg;

import com.github.unidbg.arm.ARMSvcMemory;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.arm.backend.BackendFactory;
import com.github.unidbg.arm.backend.ReadHook;
import com.github.unidbg.arm.backend.WriteHook;
import com.github.unidbg.arm.backend.CodeHook;
import com.github.unidbg.arm.backend.UnHook;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.debugger.DebugServer;
import com.github.unidbg.debugger.Debugger;
import com.github.unidbg.debugger.DebuggerType;
import com.github.unidbg.debugger.gdb.GdbStub;
import com.github.unidbg.debugger.ida.AndroidServer;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.file.FileSystem;
import com.github.unidbg.file.NewFileIO;
import com.github.unidbg.listener.TraceCodeListener;
import com.github.unidbg.listener.TraceReadListener;
import com.github.unidbg.listener.TraceSystemMemoryWriteListener;
import com.github.unidbg.listener.TraceWriteListener;
import com.github.unidbg.memory.Memory;
import com.github.unidbg.memory.SvcMemory;
import com.github.unidbg.pointer.MemoryWriteListener;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.spi.Dlfcn;
import com.github.unidbg.thread.*;
import com.github.unidbg.unix.UnixSyscallHandler;
import com.github.unidbg.utils.Inspector;
import com.github.unidbg.trace.text.AssemblyCodeTextDumper;
import com.sun.jna.Pointer;
import org.apache.commons.io.FileUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import unicorn.Arm64Const;
import unicorn.ArmConst;

import java.io.*;
import java.lang.management.ManagementFactory;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import java.util.Stack;

/**
 * abstract emulator
 * Created by zhkl0228 on 2017/5/2.
 */

public abstract class AbstractEmulator<T extends NewFileIO> implements Emulator<T>, MemoryWriteListener {

    private static final Logger log = LoggerFactory.getLogger(AbstractEmulator.class);

    public static final long DEFAULT_TIMEOUT = 0;

    protected final Backend backend;

    private final int pid;

    protected long timeout = DEFAULT_TIMEOUT;

    /** 引擎事件记录的本轮原生故障；只在一次执行内消费，不跨调用残留。 */
    private com.github.unidbg.arm.backend.NativeFault nativeFault;

    private final RegisterContext registerContext;

    private final FileSystem<T> fileSystem;
    protected final SvcMemory svcMemory;

    private final Family family;

    protected final DateFormat dateFormat = new SimpleDateFormat("[HH:mm:ss SSS]");

    public AbstractEmulator(boolean is64Bit, String processName, long svcBase, int svcSize, File rootDir, Family family, Collection<BackendFactory> backendFactories) {
        this(is64Bit, processName, svcBase, svcSize, rootDir, family, backendFactories, null);
    }

    public AbstractEmulator(boolean is64Bit, String processName, long svcBase, int svcSize, File rootDir, Family family, Collection<BackendFactory> backendFactories, TraceEnvironmentConfig environmentConfig) {
        super();
        this.family = family;
        this.environmentConfig = environmentConfig;
        if (environmentConfig != null) {
            context.put(TraceEnvironmentConfig.KEY, environmentConfig);
        }

        File targetDir = new File("target");
        if (!targetDir.exists()) {
            targetDir = FileUtils.getTempDirectory();
        }
        if (rootDir == null) {
            rootDir = new File(targetDir, FileSystem.DEFAULT_ROOT_FS);
        }
        if (rootDir.isFile()) {
            throw new IllegalArgumentException("rootDir must be directory: " + rootDir);
        }
        if (!rootDir.exists() && !rootDir.mkdirs()) {
            throw new IllegalStateException("mkdirs failed: " + rootDir);
        }
        String configuredProcessName = environmentConfig == null ? null : environmentConfig.getProcessName(null);
        this.processName = configuredProcessName == null ? (processName == null ? "unidbg" : processName) : configuredProcessName;
        this.fileSystem = createFileSystem(rootDir);
        this.backend = BackendFactory.createBackend(this, is64Bit, backendFactories);
        this.registerContext = createRegisterContext(backend);

        String name = ManagementFactory.getRuntimeMXBean().getName();
        String pid = name.split("@")[0];
        int runtimePid = Integer.parseInt(pid) & 0x7fff;
        this.pid = environmentConfig == null ? runtimePid : environmentConfig.getPid(runtimePid);
        log.info("[随机点] 这里的pid随机，为{}", this.pid);

        this.svcMemory = new ARMSvcMemory(svcBase, svcSize, this);
        this.threadDispatcher = createThreadDispatcher();

        this.backend.onInitialize();
    }

    protected ThreadDispatcher createThreadDispatcher() {
        return new UniThreadDispatcher(this);
    }

    @Override
    public final int getPageAlign() {
        int pageSize = backend.getPageSize();
        if (pageSize == 0) {
            pageSize = getPageAlignInternal();
        }
        return pageSize;
    }

    protected abstract int getPageAlignInternal();

    @Override
    public Family getFamily() {
        return family;
    }

    public final SvcMemory getSvcMemory() {
        return svcMemory;
    }

    @Override
    public final FileSystem<T> getFileSystem() {
        return fileSystem;
    }

    protected abstract FileSystem<T> createFileSystem(File rootDir);

    @Override
    public boolean is64Bit() {
        return getPointerSize() == 8;
    }

    @Override
    public boolean is32Bit() {
        return getPointerSize() == 4;
    }

    protected abstract RegisterContext createRegisterContext(Backend backend);

    @SuppressWarnings("unchecked")
    @Override
    public <V extends RegisterContext> V getContext() {
        return (V) registerContext;
    }

    protected  abstract Memory createMemory(UnixSyscallHandler<T> syscallHandler, String[] envs);

    protected abstract Dlfcn createDyld(SvcMemory svcMemory);

    protected abstract UnixSyscallHandler<T> createSyscallHandler(SvcMemory svcMemory);

    protected abstract byte[] assemble(Iterable<String> assembly);

    private Debugger debugger;

    @Override
    public Debugger attach() {
        return attach(DebuggerType.CONSOLE);
    }

    @Override
    public Debugger attach(DebuggerType type) {
        if (debugger != null) {
            return debugger;
        }

        switch (type) {
            case GDB_SERVER:
                debugger = new GdbStub(this);
                break;
            case ANDROID_SERVER_V7:
                debugger = new AndroidServer(this, DebugServer.IDA_PROTOCOL_VERSION_V7);
                break;
            case CONSOLE:
            default:
                debugger = createConsoleDebugger();
                break;
        }
        if (debugger == null) {
            throw new UnsupportedOperationException();
        }

        this.backend.debugger_add(debugger, 1, 0, this);
        this.timeout = 0;
        return debugger;
    }

    protected abstract Debugger createConsoleDebugger();

    @Override
    public int getPid() {
        return pid;
    }

    @Override
    public final TraceHook traceRead(long begin, long end) {
        return traceRead(begin, end, null);
    }

    @Override
    public TraceHook traceRead(long begin, long end, TraceReadListener listener) {
        TraceMemoryHook hook = new TraceMemoryHook(true);
        if (listener != null) {
            hook.traceReadListener = listener;
        }
        backend.hook_add_new((ReadHook) hook, begin, end, this);
        return hook;
    }

    @Override
    public final TraceHook traceWrite(long begin, long end) {
        return traceWrite(begin, end, null);
    }

    private long traceSystemMemoryWriteBegin;
    private long traceSystemMemoryWriteEnd;
    private boolean traceSystemMemoryWrite;
    private TraceSystemMemoryWriteListener traceSystemMemoryWriteListener;

    @Override
    public void setTraceSystemMemoryWrite(long begin, long end, TraceSystemMemoryWriteListener listener) {
        traceSystemMemoryWrite = true;
        traceSystemMemoryWriteBegin = begin;
        traceSystemMemoryWriteEnd = end;
        traceSystemMemoryWriteListener = listener;
    }

    @Override
    public void onSystemWrite(long addr, byte[] data) {
        if (!traceSystemMemoryWrite) {
            return;
        }
        long max = Math.max(addr, traceSystemMemoryWriteBegin);
        long min = Math.min(addr + data.length, traceSystemMemoryWriteEnd);
        if (max < min) {
            byte[] buf = new byte[(int) (min - max)];
            System.arraycopy(data, (int) (max - addr), buf, 0, buf.length);
            if (traceSystemMemoryWriteListener != null) {
                traceSystemMemoryWriteListener.onWrite(this, addr, buf);
            } else {
                StringWriter writer = new StringWriter();
                writer.write("### System Memory WRITE at 0x" + Long.toHexString(max) + "\n");
                new Exception().printStackTrace(new PrintWriter(writer));
                Inspector.inspect(buf, writer.toString());
            }
        }
    }

    @Override
    public TraceHook traceWrite(long begin, long end, TraceWriteListener listener) {
        TraceMemoryHook hook = new TraceMemoryHook(false);
        if (listener != null) {
            hook.traceWriteListener = listener;
        }
        backend.hook_add_new((WriteHook) hook, begin, end, this);
        return hook;
    }

    @Override
    public final TraceHook traceRead() {
        return traceRead(1, 0);
    }

    @Override
    public final TraceHook traceWrite() {
        return traceWrite(1, 0);
    }

    @Override
    public final TraceHook traceCode() {
        return traceCode(1, 0);
    }

    @Override
    public final TraceHook traceCode(long begin, long end) {
        return traceCode(begin, end, null);
    }

    @Override
    public TraceHook traceCode(long begin, long end, TraceCodeListener listener) {
        AssemblyCodeDumper hook = new AssemblyCodeDumper(this, begin, end, listener);
        backend.hook_add_new(hook, begin, end, this);
        return hook;
    }

    @Override
    public void setTimeout(long timeout) {
        this.timeout = timeout;
    }

    private boolean running;
    private boolean strictExecution;

    @Override
    public final void setStrictExecution(boolean enabled) {
        strictExecution = enabled;
    }

    public final boolean isStrictExecution() {
        return strictExecution;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    private final ThreadDispatcher threadDispatcher;

    @Override
    public ThreadDispatcher getThreadDispatcher() {
        return threadDispatcher;
    }

    @Override
    public boolean emulateSignal(int sig) {
        MainTask main = getSyscallHandler().createSignalHandlerTask(this, sig);
        if (main == null) {
            return false;
        } else {
            Memory memory = getMemory();
            long spBackup = memory.getStackPoint();
            try {
                threadDispatcher.runMainForResult(main);
            } finally {
                memory.setStackPoint(spBackup);
            }
            return true;
        }
    }

    protected final Number runMainForResult(MainTask task) {
        notifyMcpExecutionStarted(task.getAddress());
        Memory memory = getMemory();
        long spBackup = memory.getStackPoint();
        try {
            return getThreadDispatcher().runMainForResult(task);
        } finally {
            memory.setStackPoint(spBackup);
        }
    }

    private void notifyMcpExecutionStarted(long address) {
        if (debugger instanceof com.github.unidbg.arm.AbstractARMDebugger) {
            ((com.github.unidbg.arm.AbstractARMDebugger) debugger).notifyExecutionStarted(address);
        }
    }

    /**
     * @return <code>null</code>表示执行未完成，需要线程调度
     */
    public final Number emulate(long begin, long until) throws PopContextException {
        if (running) {
            backend.emu_stop();
            throw new IllegalStateException("running");
        }
        if (is32Bit()) {
            begin &= 0xffffffffL;
        }

        final Pointer pointer = UnidbgPointer.pointer(this, begin);
        long start = 0;
        Thread exitHook = null;
        // 每次执行独立消费故障记录，不携带上一轮的残留。
        nativeFault = null;
        try {
            if (log.isDebugEnabled()) {
                log.debug("emulate {} started sp={}", pointer, getStackPointer());
            }
            start = System.currentTimeMillis();
            running = true;
            if (log.isDebugEnabled()) {
                exitHook = new Thread(() -> {
                    backend.emu_stop();
                    Debugger debugger = attach();
                    if (!debugger.isDebugging()) {
                        debugger.debug("Shutdown hook triggered");
                    }
                });
                Runtime.getRuntime().addShutdownHook(exitHook);
            }
            backend.emu_start(begin, until, 0, 0);
            // 引擎正常返回但记录了故障（如非法指令已停引擎）：同样转为来宾故障。
            com.github.unidbg.arm.backend.NativeFault recorded = takeNativeFault();
            if (recorded != null) {
                throw new com.github.unidbg.arm.backend.NativeFaultException(recorded);
            }
            if (is64Bit()) {
                return backend.reg_read(Arm64Const.UC_ARM64_REG_X0);
            } else {
                Number r0 = backend.reg_read(ArmConst.UC_ARM_REG_R0);
                Number r1 = backend.reg_read(ArmConst.UC_ARM_REG_R1);
                return (r0.intValue() & 0xffffffffL) | ((r1.intValue() & 0xffffffffL) << 32);
            }
        } catch (com.github.unidbg.arm.backend.NativeFaultException e) {
            // 原生执行退出后再投递来宾信号；处理器接收则挂起等待调度。
            if (getSyscallHandler().handleNativeFault(this, e.fault)) {
                return null;
            }
            // 无处理函数：与旧版一致吞掉故障，返回 -1 使任务标记完成而非在故障处无限重跑。
            if (log.isDebugEnabled()) {
                log.warn("emulate {} native fault swallowed sp={}, msg={}", pointer, getStackPointer(),
                        e.fault.description());
            }
            return -1;
        } catch (ThreadContextSwitchException e) {
            e.syncReturnValue(this);
            if (log.isTraceEnabled()) {
                e.printStackTrace(System.out);
            }
            return null;
        } catch (PopContextException e) {
            throw e;
        } catch (RuntimeException e) {
            // 引擎异常携带已记录故障：原生拒绝码一致且指令地址吻合时才转为来宾异常。
            if (getSyscallHandler().supportsNativeFaults()) {
                com.github.unidbg.arm.backend.NativeFault fault = takeNativeFault();
                if (fault != null && fault.matchesEngineFailure(e)) {
                    long pc = backend.reg_read(is64Bit() ? Arm64Const.UC_ARM64_REG_PC : ArmConst.UC_ARM_REG_PC).longValue();
                    if ((is64Bit() ? pc : pc & 0xfffffffeL) == fault.programCounter) {
                        com.github.unidbg.arm.backend.NativeFaultException translated =
                                new com.github.unidbg.arm.backend.NativeFaultException(fault, e);
                        if (getSyscallHandler().handleNativeFault(this, translated.fault)) {
                            return null;
                        }
                        throw translated;
                    }
                }
            }
            RunnableTask task = threadDispatcher.getRunningTask();
            // 严格执行或任务声明严格失败传播时，不把执行故障吞成兼容返回值。
            if (strictExecution || task != null && task.requiresStrictExecution()) {
                throw e;
            }
            return handleEmuException(e, pointer, start);
        } finally {
            if (exitHook != null) {
                Runtime.getRuntime().removeShutdownHook(exitHook);
            }
            running = false;

            log.debug("emulate {} finished sp={}, offset={}ms", pointer, getStackPointer(), System.currentTimeMillis() - start);
        }
    }

    /** 记录引擎事件中的原生故障（内存事件钩子与非法指令路径写入）；只保存证据，不抛宿主异常。 */
    public final void noteNativeFault(com.github.unidbg.arm.backend.NativeFault fault) {
        this.nativeFault = fault;
    }

    /** 取出并清除本轮记录的故障；保证每次执行至多消费一次故障。 */
    private final com.github.unidbg.arm.backend.NativeFault takeNativeFault() {
        com.github.unidbg.arm.backend.NativeFault fault = nativeFault;
        nativeFault = null;
        return fault;
    }

    private int handleEmuException(RuntimeException e, Pointer pointer, long start) {
        boolean enterDebug = log.isDebugEnabled();
        if (enterDebug || !log.isWarnEnabled()) {
            e.printStackTrace(System.out);
            attach().debug("Emulation exception: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getName()));
        } else {
            String msg = e.getMessage();
            if (msg == null) {
                msg = e.getClass().getName();
            }
            RunnableTask runningTask = threadDispatcher.getRunningTask();
            log.warn("emulate {} exception sp={}, msg={}, offset={}ms{}", pointer, getStackPointer(), msg, System.currentTimeMillis() - start,
                    runningTask == null ? "" : (" @ " + runningTask));
        }
        return -1;
    }

    public abstract Pointer getStackPointer();

    private boolean closed;

    @Override
    public synchronized final void close() throws IOException {
        if (closed) {
            throw new IOException("Already closed.");
        }

        try {
            if (debugger != null) {
                debugger.close();
                debugger = null;
            }

            closeInternal();

            try {
                // 挂起任务仍在时关闭：先释放其持有的原生上下文，避免随后端一起泄漏。
                if (threadDispatcher instanceof com.github.unidbg.thread.UniThreadDispatcher) {
                    ((com.github.unidbg.thread.UniThreadDispatcher) threadDispatcher).releaseContexts();
                }
            } finally {
                backend.destroy();
            }
        } finally {
            closed = true;
        }
    }

    protected abstract void closeInternal();

    @Override
    public Backend getBackend() {
        return backend;
    }

    private final String processName;

    private final TraceEnvironmentConfig environmentConfig;

    @Override
    public String getProcessName() {
        return processName == null ? "unidbg" : processName;
    }

    private final Map<String, Object> context = new HashMap<>();

    @Override
    public void set(String key, Object value) {
        context.put(key, value);
    }

    @SuppressWarnings("unchecked")
    @Override
    public <V> V get(String key) {
        return (V) context.get(key);
    }

    protected abstract boolean isPaddingArgument();

    protected void dumpClass(String className) {
        throw new UnsupportedOperationException("dumpClass className=" + className);
    }

    protected void searchClass(String keywords) {
        throw new UnsupportedOperationException("searchClass keywords=" + keywords);
    }

    protected void dumpGPBProtobufMsg(String className) {
        throw new UnsupportedOperationException("dumpGPBProtobufMsg className=" + className);
    }

    @Override
    public final void serialize(DataOutput out) throws IOException {
        out.writeUTF(getClass().getName());
        getMemory().serialize(out);
        getSvcMemory().serialize(out);
        getSyscallHandler().serialize(out);
        getDlfcn().serialize(out);
    }

    private static class Context {
        private final long ctx;
        private final int off;
        Context(long ctx, int off) {
            this.ctx = ctx;
            this.off = off;
        }
        void restoreAndFree(Backend backend) {
            backend.context_restore(ctx);
            backend.context_free(ctx);
        }
    }

    private final Stack<Context> contextStack = new Stack<>();

    @Override
    public void pushContext(int off) {
        long context = backend.context_alloc();
        backend.context_save(context);
        contextStack.push(new Context(context, off));
    }

    @Override
    public int popContext() {
        Context ctx = contextStack.pop();
        ctx.restoreAndFree(backend);
        return ctx.off;
    }

    @Override
    public final TraceHook traceCodeText() {
        return traceCodeText(1, 0);
    }

    @Override
    public final TraceHook traceCodeText(long begin, long end) {
        return traceCodeText(begin, end, (java.io.PrintStream) null, null);
    }

    @Override
    public final TraceHook traceCodeText(long begin, long end, String redirectFile) {
        try {
            java.io.File f = new java.io.File(redirectFile);
            if (f.exists()) {
                f.delete();
            }
            return traceCodeText(begin, end, new java.io.PrintStream(f), null, new java.io.File(redirectFile + ".env.jsonl"));
        } catch (java.io.FileNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public final TraceHook traceCodeText(long begin, long end, java.io.PrintStream redirect) {
        return traceCodeText(begin, end, redirect, null);
    }

    @Override
    public TraceHook traceCodeText(long begin, long end, java.io.PrintStream redirect, TraceCodeListener listener) {
        return traceCodeText(begin, end, redirect, listener, null);
    }

    private TraceHook traceCodeText(long begin, long end, java.io.PrintStream redirect, TraceCodeListener listener, java.io.File sidecarFile) {
        final AssemblyCodeTextDumper hook = new AssemblyCodeTextDumper(this, begin, end, redirect, listener, sidecarFile);
        
        ReadHook readHook = new ReadHook() {
            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                hook.onMemoryRead(backend, address, size);
            }
            @Override
            public void onAttach(UnHook unHook) { hook.addUnHook(unHook); }
            @Override
            public void detach() {}
        };
        
        WriteHook writeHook = new WriteHook() {
            @Override
            public void hook(Backend backend, long address, int size, long value, Object user) {
                hook.onMemoryWrite(backend, address, size, value);
            }
            @Override
            public void onAttach(UnHook unHook) { hook.addUnHook(unHook); }
            @Override
            public void detach() {}
        };
        
        backend.hook_add_new(readHook, 1, 0, this);
        backend.hook_add_new(writeHook, 1, 0, this);
        backend.hook_add_new((CodeHook) hook, begin, end, this);
        
        return hook;
    }



    @Override
    public final TraceHook traceCodeText(String[] moduleNames) {
        return traceCodeText(moduleNames, (java.io.PrintStream) null);
    }

    @Override
    public final TraceHook traceCodeText(String[] moduleNames, String redirectFile) {
        try {
            java.io.File f = new java.io.File(redirectFile);
            if (f.exists()) {
                f.delete();
            }
            return traceCodeText(moduleNames, new java.io.PrintStream(f), null, new java.io.File(redirectFile + ".env.jsonl"));
        } catch (java.io.FileNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public final TraceHook traceCodeText(String[] moduleNames, java.io.PrintStream redirect) {
        return traceCodeText(moduleNames, redirect, null);
    }

    @Override
    public TraceHook traceCodeText(String[] moduleNames, java.io.PrintStream redirect, TraceCodeListener listener) {
        return traceCodeText(moduleNames, redirect, listener, null);
    }

    private TraceHook traceCodeText(String[] moduleNames, java.io.PrintStream redirect, TraceCodeListener listener, java.io.File sidecarFile) {
        final AssemblyCodeTextDumper hook = new AssemblyCodeTextDumper(this, 1, 0, moduleNames, redirect, listener, sidecarFile);
        
        ReadHook readHook = new ReadHook() {
            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                hook.onMemoryRead(backend, address, size);
            }
            @Override
            public void onAttach(UnHook unHook) { hook.addUnHook(unHook); }
            @Override
            public void detach() {}
        };
        
        WriteHook writeHook = new WriteHook() {
            @Override
            public void hook(Backend backend, long address, int size, long value, Object user) {
                hook.onMemoryWrite(backend, address, size, value);
            }
            @Override
            public void onAttach(UnHook unHook) { hook.addUnHook(unHook); }
            @Override
            public void detach() {}
        };
        
        backend.hook_add_new(readHook, 1, 0, this);
        backend.hook_add_new(writeHook, 1, 0, this);
        backend.hook_add_new((CodeHook) hook, 1, 0, this);
        
        return hook;
    }

}
