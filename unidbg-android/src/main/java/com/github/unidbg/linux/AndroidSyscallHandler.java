package com.github.unidbg.linux;

import com.github.unidbg.AbstractEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.arm.backend.BackendException;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.file.FileIO;
import com.github.unidbg.file.FileResult;
import com.github.unidbg.file.linux.AndroidFileIO;
import com.github.unidbg.file.linux.ConfiguredFileStatFs;
import com.github.unidbg.file.linux.IOConstants;
import com.github.unidbg.linux.file.DirectoryFileIO;
import com.github.unidbg.linux.file.EventFD;
import com.github.unidbg.linux.file.PipedReadFileIO;
import com.github.unidbg.linux.file.PipedWriteFileIO;
import com.github.unidbg.linux.file.SocketIO;
import com.github.unidbg.linux.signal.SigAction;
import com.github.unidbg.linux.signal.SignalFunction;
import com.github.unidbg.linux.signal.SignalTask;
import com.github.unidbg.linux.struct.StatFS;
import com.github.unidbg.linux.struct.StatFS32;
import com.github.unidbg.linux.struct.StatFS64;
import com.github.unidbg.linux.struct.SysInfo32;
import com.github.unidbg.linux.struct.SysInfo64;
import com.github.unidbg.linux.thread.FutexIndefinitelyWaiter;
import com.github.unidbg.linux.thread.FutexNanoSleepWaiter;
import com.github.unidbg.linux.thread.FutexWaiter;
import com.github.unidbg.linux.thread.MarshmallowThread;
import com.github.unidbg.linux.thread.NanoSleepWaiter;
import com.github.unidbg.linux.thread.SignalWaiter;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.pointer.UnidbgStructure;
import com.github.unidbg.signal.SigSet;
import com.github.unidbg.signal.SignalOps;
import com.github.unidbg.signal.UnixSigSet;
import com.github.unidbg.spi.SyscallHandler;
import com.github.unidbg.thread.MainTask;
import com.github.unidbg.thread.RunnableTask;
import com.github.unidbg.thread.Task;
import com.github.unidbg.thread.ThreadContextSwitchException;
import com.github.unidbg.thread.ThreadDispatcher;
import com.github.unidbg.thread.ThreadTask;
import com.github.unidbg.thread.Waiter;
import com.github.unidbg.trace.TraceEnvironmentEventSink;
import com.github.unidbg.unix.IO;
import com.github.unidbg.unix.UnixEmulator;
import com.github.unidbg.unix.UnixSyscallHandler;
import com.github.unidbg.unix.struct.TimeSpec;
import com.github.unidbg.utils.Inspector;
import com.sun.jna.Pointer;
import net.dongliu.apk.parser.utils.Pair;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public abstract class AndroidSyscallHandler extends UnixSyscallHandler<AndroidFileIO> implements SyscallHandler<AndroidFileIO> {

    private static final Logger log = LoggerFactory.getLogger(AndroidSyscallHandler.class);

    static final int MREMAP_MAYMOVE = 1;
    static final int MREMAP_FIXED = 2;

    private byte[] sched_cpu_mask;

    protected final int getConfiguredPpid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getPpid(fallback);
    }

    protected final int getConfiguredPgid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getPgid(fallback);
    }

    protected final int getConfiguredSid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getSid(fallback);
    }

    /**
     * Read-only {@code getpgrp} for the current process (ARM32 NR 65). AArch64 has no
     * independent {@code getpgrp} syscall.
     */
    protected final int readGetpgrp(Emulator<?> emulator) {
        int selfPid = emulator.getPid();
        return emitProcessIdentity(emulator, "getpgrp", getConfiguredPgid(emulator, selfPid));
    }

    /**
     * Read-only {@code getpgid(pid)}: hits config only for {@code pid==0} or the current
     * {@code emulator.getPid()}. Other pids return {@code null} so the architecture keeps
     * its unknown-syscall / old path (no errno rewrite).
     */
    protected final Integer tryGetpgid(Emulator<?> emulator) {
        if (emulator == null) {
            return null;
        }
        int pid = emulator.getContext().getIntArg(0);
        int selfPid = emulator.getPid();
        if (pid != 0 && pid != selfPid) {
            return null;
        }
        return Integer.valueOf(emitProcessIdentity(emulator, "getpgid",
                getConfiguredPgid(emulator, selfPid)));
    }

    /**
     * Read-only {@code getsid(pid)}: same 0/current-pid rule as {@link #tryGetpgid}.
     * Missing {@code process.sid} defaults to current pid, never ppid.
     */
    protected final Integer tryGetsid(Emulator<?> emulator) {
        if (emulator == null) {
            return null;
        }
        int pid = emulator.getContext().getIntArg(0);
        int selfPid = emulator.getPid();
        if (pid != 0 && pid != selfPid) {
            return null;
        }
        return Integer.valueOf(emitProcessIdentity(emulator, "getsid",
                getConfiguredSid(emulator, selfPid)));
    }

    /**
     * Read-only {@code getgroups} / {@code getgroups32} backed by explicit
     * {@code process.supplementaryGids}. ARM32 NR 205 and ARM64 NR 158 only (not ARM32 NR 80).
     * Missing key returns {@code null} so ARM32 keeps returning 0 and ARM64 keeps the unknown
     * syscall path. Does not implement {@code setgroups} or host fallback.
     *
     * @return group count or {@code -1} when handled; {@code null} when the key is absent
     */
    protected final Integer tryGetgroups(Emulator<?> emulator) {
        if (emulator == null) {
            return null;
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config == null || !config.isSupplementaryGidsConfigured()) {
            return null;
        }
        List<Integer> gids = config.getSupplementaryGids();
        int count = gids.size();
        RegisterContext ctx = emulator.getContext();
        int size = ctx.getIntArg(0);
        if (size == 0) {
            emitGetgroupsSuccess(emulator, count, size);
            return Integer.valueOf(count);
        }
        if (size < count) {
            emulator.getMemory().setErrno(UnixEmulator.EINVAL);
            return Integer.valueOf(-1);
        }
        Pointer list = ctx.getPointerArg(1);
        if (count > 0 && list == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return Integer.valueOf(-1);
        }
        if (count > 0) {
            for (int i = 0; i < count; i++) {
                list.setInt((long) i * 4, gids.get(i).intValue());
            }
        }
        emitGetgroupsSuccess(emulator, count, size);
        return Integer.valueOf(count);
    }

    private static void emitGetgroupsSuccess(Emulator<?> emulator, int count, int requestedSize) {
        TraceEnvironmentEventSink.emit(emulator, "process_identity", "getgroups",
                "count=" + count + ",requestedSize=" + requestedSize,
                "json-config",
                "读取配置的补充组 getgroups");
    }

    /** 配置描述主线程；工作线程与异步回调必须和所属调度任务的编号一致。 */
    public static int currentTid(Emulator<?> emulator, int fallback) {
        Task task = emulator.get(Task.TASK_KEY);
        if (task != null && !task.isMainThread()) {
            return task.getId();
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getTid(fallback);
    }

    protected final int getConfiguredTid(Emulator<?> emulator, int fallback) {
        return currentTid(emulator, fallback);
    }

    protected final int getConfiguredUid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getUid(fallback);
    }

    protected final int getConfiguredGid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getGid(fallback);
    }

    protected final int getConfiguredEuid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getEuid(fallback);
    }

    protected final int getConfiguredEgid(Emulator<?> emulator, int fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getEgid(fallback);
    }

    protected final String getConfiguredThreadName(Emulator<?> emulator, String fallback) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config == null ? fallback : config.getThreadName(fallback);
    }

    /**
     * Truncate a thread name for {@code prctl(PR_GET_NAME)} to at most {@code 15} UTF-8 bytes
     * without splitting a multibyte UTF-8 code point (TASK_COMM_LEN-1). ASCII of length ≤15 is
     * unchanged; pure-ASCII longer names match historical 15-character truncation.
     */
    protected static String truncatePrctlThreadNameUtf8(String name) {
        if (name == null || name.isEmpty()) {
            return name == null ? "" : name;
        }
        byte[] utf8 = name.getBytes(StandardCharsets.UTF_8);
        if (utf8.length <= 15) {
            return name;
        }
        int end = 0;
        int byteCount = 0;
        int i = 0;
        while (i < name.length()) {
            int cp = name.codePointAt(i);
            int charCount = Character.charCount(cp);
            // UTF-8 length of one Unicode scalar value
            int pieceBytes;
            if (cp <= 0x7F) {
                pieceBytes = 1;
            } else if (cp <= 0x7FF) {
                pieceBytes = 2;
            } else if (cp <= 0xFFFF) {
                pieceBytes = 3;
            } else {
                pieceBytes = 4;
            }
            if (byteCount + pieceBytes > 15) {
                break;
            }
            byteCount += pieceBytes;
            i += charCount;
            end = i;
        }
        return name.substring(0, end);
    }

    protected final int emitProcessIdentity(Emulator<?> emulator, String api, int value) {
        TraceEnvironmentEventSink.emit(emulator, "process_identity", api, String.valueOf(value),
                processIdentitySource(emulator, api), "读取进程身份 " + api);
        return value;
    }

    /**
     * Linux {@code _LINUX_CAPABILITY_VERSION_3} ({@code linux/capability.h}).
     * V3 uses two {@code __user_cap_data_struct} slots (64-bit masks).
     */
    public static final int LINUX_CAPABILITY_VERSION_3 = 0x20080522;
    /** Number of {@code __u32} capability words for V3. */
    public static final int LINUX_CAPABILITY_U32S_3 = 2;
    /** Size of one {@code __user_cap_data_struct} (effective/permitted/inheritable u32s). */
    private static final int CAP_USER_DATA_SIZE = 12;

    /**
     * Read-only {@code capget} for capability V3 only, backed by explicit
     * {@code linux.proc.capInheritableHex}/{@code capPermittedHex}/{@code capEffectiveHex}.
     * Handles only pid {@code 0} or the emulator/configured process pid and non-null
     * V3 header/data pointers. Writes two 32-bit data slots from the 64-bit masks
     * (unconfigured fields → 0). Does not implement {@code capset}, CapBnd/CapAmb, or
     * host fallback.
     *
     * @return {@code 0} when handled; {@code null} when not intercepted (absence /
     *         wrong version / bad pid / null pointers → keep prior path)
     */
    protected final Integer tryCapget(Emulator<?> emulator) {
        if (emulator == null) {
            return null;
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config == null || !config.isLinuxProcConfigured()) {
            return null;
        }
        TraceEnvironmentConfig.LinuxProcConfig proc = config.getLinuxProcConfig();
        if (proc == null) {
            return null;
        }
        boolean inhCfg = proc.isCapInheritableHexConfigured();
        boolean prmCfg = proc.isCapPermittedHexConfigured();
        boolean effCfg = proc.isCapEffectiveHexConfigured();
        if (!inhCfg && !prmCfg && !effCfg) {
            return null;
        }

        RegisterContext ctx = emulator.getContext();
        Pointer header = ctx.getPointerArg(0);
        Pointer data = ctx.getPointerArg(1);
        if (header == null || data == null) {
            return null;
        }

        int version = header.getInt(0);
        int pid = header.getInt(4);
        if (version != LINUX_CAPABILITY_VERSION_3) {
            return null;
        }
        int selfPid = emulator.getPid();
        if (pid != 0 && pid != selfPid) {
            return null;
        }

        long inh = parseCapMask64(inhCfg ? proc.getCapInheritableHex() : null);
        long prm = parseCapMask64(prmCfg ? proc.getCapPermittedHex() : null);
        long eff = parseCapMask64(effCfg ? proc.getCapEffectiveHex() : null);

        // data[0]: lower 32 bits; data[1]: upper 32 bits (V3 layout)
        writeCapDataSlot(data, 0, eff, prm, inh, false);
        writeCapDataSlot(data, CAP_USER_DATA_SIZE, eff, prm, inh, true);

        StringBuilder fields = new StringBuilder();
        if (inhCfg) {
            fields.append("inh");
        }
        if (prmCfg) {
            if (fields.length() > 0) {
                fields.append('|');
            }
            fields.append("prm");
        }
        if (effCfg) {
            if (fields.length() > 0) {
                fields.append('|');
            }
            fields.append("eff");
        }
        TraceEnvironmentEventSink.emit(emulator, "linux_proc",
                "capget",
                "result=0,version=3,pid=" + pid + ",slots=2,fields=" + fields,
                "json-config",
                "读取配置的进程能力位（capget V3）");
        if (log.isDebugEnabled()) {
            log.debug("capget V3 pid={} fields={}", pid, fields);
        }
        return Integer.valueOf(0);
    }

    /** Parse 16-hex lowercase mask to unsigned 64-bit; null/empty → 0. */
    private static long parseCapMask64(String hex) {
        if (hex == null || hex.length() != 16) {
            return 0L;
        }
        // high 8 hex = bits 32..63, low 8 = bits 0..31
        long high = Long.parseLong(hex.substring(0, 8), 16);
        long low = Long.parseLong(hex.substring(8, 16), 16);
        return ((high & 0xffffffffL) << 32) | (low & 0xffffffffL);
    }

    private static void writeCapDataSlot(Pointer data, int base, long eff, long prm, long inh,
                                         boolean highWord) {
        int shift = highWord ? 32 : 0;
        data.setInt(base, (int) ((eff >>> shift) & 0xffffffffL));
        data.setInt(base + 4, (int) ((prm >>> shift) & 0xffffffffL));
        data.setInt(base + 8, (int) ((inh >>> shift) & 0xffffffffL));
    }

    private static String processIdentitySource(Emulator<?> emulator, String api) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config == null) {
            return "unidbg-default";
        }
        final int sentinel = Integer.MIN_VALUE;
        boolean configured;
        if ("getpid".equals(api)) {
            configured = config.getPid(sentinel) != sentinel;
        } else if ("getppid".equals(api)) {
            configured = config.getPpid(sentinel) != sentinel;
        } else if ("gettid".equals(api)) {
            configured = config.getTid(sentinel) != sentinel;
        } else if ("getuid".equals(api)) {
            configured = config.getUid(sentinel) != sentinel;
        } else if ("getgid".equals(api)) {
            configured = config.getGid(sentinel) != sentinel;
        } else if ("geteuid".equals(api)) {
            configured = config.getEuid(sentinel) != sentinel;
        } else if ("getegid".equals(api)) {
            configured = config.getEgid(sentinel) != sentinel;
        } else if ("getpgrp".equals(api) || "getpgid".equals(api)) {
            configured = config.getPgid(sentinel) != sentinel;
        } else if ("getsid".equals(api)) {
            configured = config.getSid(sentinel) != sentinel;
        } else {
            configured = false;
        }
        return configured ? "json-config" : "unidbg-default";
    }

    /**
     * Keep errno already set by {@code file.ioctl} only for configured
     * {@code SocketIO} {@code SIOCGIFHWADDR}. All other {@code ret == -1}
     * results still become {@link UnixEmulator#ENOTTY}.
     */
    protected static boolean preserveConfiguredSocketHwaddrErrno(Emulator<?> emulator,
                                                                 FileIO file, long request) {
        if (request != AndroidFileIO.SIOCGIFHWADDR) {
            return false;
        }
        if (!(file instanceof SocketIO)) {
            return false;
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        return config != null && config.isNetworkInterfacesConfigured();
    }

    protected final void emitNetworkDeviceIoctl(Emulator<?> emulator, int fd, long request, long argp, int ret) {
        String requestName = networkDeviceRequestName(request);
        if (requestName == null) {
            return;
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        boolean fromConfig = config != null && config.isNetworkInterfacesConfigured();
        // SocketIO emits name/format=ifreq-hwaddr/bytes on takeover; do not leak MAC or hardwareType.
        if (request == AndroidFileIO.SIOCGIFHWADDR && fromConfig) {
            return;
        }
        StringBuilder value = new StringBuilder();
        value.append("fd=").append(fd).append(",request=0x").append(Long.toHexString(request)).append(",ret=").append(ret);
        Pointer ifreq = UnidbgPointer.pointer(emulator, argp);
        if (ifreq != null) {
            try {
                String ifname = ifreq.getString(0);
                if (ifname != null && !ifname.isEmpty()) {
                    value.append(",ifname=").append(ifname);
                }
                if (request == AndroidFileIO.SIOCGIFFLAGS && ret == 0) {
                    value.append(",flags=0x").append(Integer.toHexString(ifreq.getShort(16) & 0xffff));
                } else if (request == AndroidFileIO.SIOCGIFADDR && ret == 0) {
                    value.append(",addr=").append(toHex(ifreq.getByteArray(16, 16)));
                } else if (request == AndroidFileIO.SIOCGIFHWADDR && ret == 0) {
                    int family = ifreq.getShort(16) & 0xffff;
                    value.append(",family=").append(family);
                    value.append(",mac=").append(toHex(ifreq.getByteArray(18, 6)));
                } else if (request == AndroidFileIO.SIOCGIFMTU && ret == 0) {
                    value.append(",mtu=").append(ifreq.getInt(16));
                }
            } catch (Throwable ignored) {
            }
        }
        String source;
        if (fromConfig) {
            source = "json-config";
        } else if (ret == 0) {
            source = "unidbg-default";
        } else {
            source = "fallback";
        }
        TraceEnvironmentEventSink.emit(emulator, "network_device", "ioctl(" + requestName + ")",
                value.toString(), source, "读取网卡信息 " + requestName);
    }

    private static String networkDeviceRequestName(long request) {
        if (request == AndroidFileIO.SIOCGIFFLAGS) {
            return "SIOCGIFFLAGS";
        }
        if (request == AndroidFileIO.SIOCGIFADDR) {
            return "SIOCGIFADDR";
        }
        if (request == AndroidFileIO.SIOCGIFCONF) {
            return "SIOCGIFCONF";
        }
        if (request == AndroidFileIO.SIOCGIFNAME) {
            return "SIOCGIFNAME";
        }
        if (request == AndroidFileIO.SIOCGIFHWADDR) {
            return "SIOCGIFHWADDR";
        }
        if (request == AndroidFileIO.SIOCGIFMTU) {
            return "SIOCGIFMTU";
        }
        return null;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes == null ? 0 : bytes.length * 2);
        if (bytes != null) {
            for (byte b : bytes) {
                int v = b & 0xff;
                if (v < 0x10) {
                    sb.append('0');
                }
                sb.append(Integer.toHexString(v));
            }
        }
        return sb.toString();
    }

    final int mlock(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer addr = context.getPointerArg(0);
        int len = context.getIntArg(1);
        if (log.isDebugEnabled()) {
            log.debug("mlock addr={}, len={}", addr, len);
        }
        return 0;
    }

    final int munlock(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer addr = context.getPointerArg(0);
        int len = context.getIntArg(1);
        if (log.isDebugEnabled()) {
            log.debug("munlock addr={}, len={}", addr, len);
        }
        return 0;
    }

    final long sched_setaffinity(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        int cpusetsize = context.getIntArg(1);
        Pointer mask = context.getPointerArg(2);
        if (mask != null) {
            sched_cpu_mask = mask.getByteArray(0, cpusetsize);
        }
        if (log.isDebugEnabled()) {
            log.debug(Inspector.inspectString(sched_cpu_mask, "sched_setaffinity pid=" + pid + ", cpusetsize=" + cpusetsize + ", mask=" + mask));
        }
        return 0;
    }

    /**
     * Android Bionic {@code bits/sysconf.h} name for {@code _SC_NPROCESSORS_CONF}
     * (same numeric value on ARM32 and ARM64).
     */
    public static final int SC_NPROCESSORS_CONF = 0x60;

    /**
     * Android Bionic {@code bits/sysconf.h} name for {@code _SC_NPROCESSORS_ONLN}
     * (same numeric value on ARM32 and ARM64).
     */
    public static final int SC_NPROCESSORS_ONLN = 0x61;

    /**
     * Config-backed {@code sysconf(name)} for processor counts only.
     * Reads {@code name} from arg0. Returns configured count when the matching
     * {@code linux.cpu} field is present; {@code null} when not handled (caller keeps
     * prior libc/syscall path; no host fallback and no sidecar).
     */
    public final Long sysconf(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int name = context.getIntArg(0);
        return trySysconf(emulator, name);
    }

    /**
     * Config-backed {@code sysconf(name)} for {@link #SC_NPROCESSORS_CONF} /
     * {@link #SC_NPROCESSORS_ONLN} only. Other names and missing fields return {@code null}.
     */
    public final Long trySysconf(Emulator<?> emulator, int name) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config == null || !config.isLinuxCpuConfigured()) {
            return null;
        }
        TraceEnvironmentConfig.LinuxCpuConfig cpu = config.getLinuxCpuConfig();
        if (cpu == null) {
            return null;
        }
        if (name == SC_NPROCESSORS_CONF && cpu.isConfiguredProcessorCountConfigured()) {
            int result = cpu.getConfiguredProcessorCount();
            TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sysconf",
                    "field=configuredProcessorCount,result=" + result,
                    "json-config", "读取配置的 sysconf(_SC_NPROCESSORS_CONF) 处理器数");
            return (long) result;
        }
        if (name == SC_NPROCESSORS_ONLN && cpu.isOnlineProcessorCountConfigured()) {
            int result = cpu.getOnlineProcessorCount();
            TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sysconf",
                    "field=onlineProcessorCount,result=" + result,
                    "json-config", "读取配置的 sysconf(_SC_NPROCESSORS_ONLN) 在线处理器数");
            return (long) result;
        }
        return null;
    }

    final long sched_getaffinity(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        int cpusetsize = context.getIntArg(1);
        Pointer mask = context.getPointerArg(2);

        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config != null && config.isLinuxCpuConfigured()) {
            // Configured affinity ignores stateful sched_cpu_mask.
            TraceEnvironmentConfig.LinuxCpuConfig cpuConfig = config.getLinuxCpuConfig();
            byte[] affinityMask = cpuConfig.getAffinityMaskBytes();
            if (cpusetsize <= 0 || cpusetsize > 1024) {
                TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sched_getaffinity",
                        "pid=" + pid + ",cpusetsize=" + cpusetsize
                                + ",errno=EINVAL,reason=invalid_cpusetsize",
                        "json-config", "配置的 CPU 亲和性 cpusetsize 非法");
                return -UnixEmulator.EINVAL;
            }
            if (cpusetsize < affinityMask.length) {
                TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sched_getaffinity",
                        "pid=" + pid + ",cpusetsize=" + cpusetsize
                                + ",maskBytes=" + affinityMask.length
                                + ",errno=EINVAL,reason=cpusetsize_too_small",
                        "json-config", "配置的 CPU 亲和性缓冲区过短");
                return -UnixEmulator.EINVAL;
            }
            if (mask == null) {
                TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sched_getaffinity",
                        "pid=" + pid + ",cpusetsize=" + cpusetsize
                                + ",errno=EFAULT,reason=null_mask",
                        "json-config", "配置的 CPU 亲和性 mask 指针为空");
                return -UnixEmulator.EFAULT;
            }
            byte[] out = new byte[cpusetsize];
            System.arraycopy(affinityMask, 0, out, 0, affinityMask.length);
            mask.write(0, out, 0, cpusetsize);
            TraceEnvironmentEventSink.emit(emulator, "linux_cpu", "sched_getaffinity",
                    "pid=" + pid + ",cpusetsize=" + cpusetsize
                            + ",maskHex=" + formatAffinityMaskHex(affinityMask),
                    "json-config", "读取配置的 CPU 亲和性掩码");
            return cpusetsize;
        }

        int ret = 0;
        if (mask != null && sched_cpu_mask != null) {
            mask.write(0, sched_cpu_mask, 0, cpusetsize);
            ret = cpusetsize;
        }
        if (log.isDebugEnabled()) {
            log.debug(Inspector.inspectString(sched_cpu_mask, "sched_getaffinity pid=" + pid + ", cpusetsize=" + cpusetsize + ", mask=" + mask));
        }
        return ret;
    }

    /**
     * Hex for sidecar: at most the first 64 bytes, with total length / truncation markers when longer.
     */
    private static String formatAffinityMaskHex(byte[] mask) {
        if (mask == null) {
            return "null";
        }
        int show = Math.min(mask.length, 64);
        StringBuilder sb = new StringBuilder(show * 2 + 32);
        for (int i = 0; i < show; i++) {
            int b = mask[i] & 0xff;
            if (b < 0x10) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(b));
        }
        if (mask.length > 64) {
            sb.append(",maskBytes=").append(mask.length).append(",truncated=true");
        }
        return sb.toString();
    }

    private static final int EFD_SEMAPHORE = 1;
    private static final int EFD_NONBLOCK = IOConstants.O_NONBLOCK;
    private static final int EFD_CLOEXEC = IOConstants.O_CLOEXEC;

    final int eventfd2(Emulator<?> emulator) {
        RegisterContext ctx = emulator.getContext();
        int initval = ctx.getIntArg(0);
        int flags = ctx.getIntArg(1);
        if (log.isDebugEnabled()) {
            log.debug("eventfd2 initval={}, flags=0x{}", initval, Integer.toHexString(flags));
        }
        if ((flags & EFD_CLOEXEC) != 0) {
            throw new UnsupportedOperationException("eventfd2 flags=0x" + Integer.toHexString(flags));
        }
        boolean nonblock = (flags & EFD_NONBLOCK) != 0;
        boolean semaphore = (flags & EFD_SEMAPHORE) != 0;
        AndroidFileIO fileIO = new EventFD(initval, semaphore, nonblock);
        int minFd = this.getMinFd();
        this.fdMap.put(minFd, fileIO);
        if (verbose) {
            System.out.printf("eventfd(%d) with flags=0x%x fd=%d from %s%n", initval, flags, minFd, emulator.getContext().getLRPointer());
        }
        return minFd;
    }

    protected int sched_setscheduler(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        int policy = context.getIntArg(1);
        Pointer param = context.getPointerArg(2);
        if (log.isDebugEnabled()) {
            log.debug("sched_setscheduler pid={}, policy={}, param={}", pid, policy, param);
        }
        return 0;
    }

    protected int getcwd(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        UnidbgPointer buf = context.getPointerArg(0);
        int size = context.getIntArg(1);
        File workDir = emulator.getFileSystem().createWorkDir();
        String path = workDir.getPath();
        if (log.isDebugEnabled()) {
            log.debug("getcwd buf={}, size={}, path={}", buf, size, path);
        }
        buf.setString(0, ".");
        return (int) buf.peer;
    }

    private static final int SCHED_OTHER = 0;

    protected int sched_getscheduler(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        if (log.isDebugEnabled()) {
            log.debug("sched_getscheduler pid={}", pid);
        }
        return SCHED_OTHER;
    }

    protected int sched_getparam(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        Pointer param = context.getPointerArg(1);
        if (log.isDebugEnabled()) {
            log.debug("sched_getparam pid={}, param={}", pid, param);
        }
        param.setInt(0, ANDROID_PRIORITY_NORMAL);
        return 0;
    }

    protected int sched_yield(Emulator<AndroidFileIO> emulator) {
        if (log.isDebugEnabled()) {
            log.debug("sched_yield");
        }
        if (emulator.getThreadDispatcher().getTaskCount() <= 1) {
            return 0;
        } else {
            throw new ThreadContextSwitchException().setReturnValue(0);
        }
    }

    private static final int ANDROID_PRIORITY_NORMAL = 0; /* most threads run at normal priority */
    /** Linux {@code PRIO_PROCESS} ({@code sys/resource.h}). */
    private static final int PRIO_PROCESS = 0;

    protected int getpriority(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int which = context.getIntArg(0);
        int who = context.getIntArg(1);
        if (log.isDebugEnabled()) {
            log.debug("getpriority which={}, who={}", which, who);
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config != null && config.isLinuxProcConfigured()
                && which == PRIO_PROCESS
                && (who == 0 || who == emulator.getPid())) {
            TraceEnvironmentConfig.LinuxProcConfig proc = config.getLinuxProcConfig();
            if (proc != null && proc.isNiceConfigured()) {
                int nice = proc.getNice();
                // Linux raw getpriority success is 20-nice (40..1 for nice -20..19).
                // Bionic exported getpriority() converts back with 20-rawResult.
                int rawResult = 20 - nice;
                TraceEnvironmentEventSink.emit(emulator, "linux_proc", "getpriority",
                        "field=nice,nice=" + nice + ",rawResult=" + rawResult
                                + ",which=" + which + ",who=" + who,
                        "json-config",
                        "读取配置的进程 nice 值（原始系统调用编码 20-nice；Bionic exported getpriority 再转回用户态 nice）");
                return rawResult;
            }
        }
        return ANDROID_PRIORITY_NORMAL;
    }

    /**
     * ARM32 NR 116 / ARM64 NR 179 {@code sysinfo}. Missing {@code linux.sysinfo} keeps
     * the historical all-zero struct and emits no sidecar. Configured values never come
     * from the host or {@code /proc/meminfo}.
     */
    protected int sysinfo(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer info = context.getPointerArg(0);
        if (log.isDebugEnabled()) {
            log.debug("sysinfo info={}", info);
        }
        if (info == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return -1;
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        TraceEnvironmentConfig.LinuxSysinfoConfig sys = (config != null
                && config.isLinuxSysinfoConfigured()) ? config.getLinuxSysinfoConfig() : null;
        if (sys != null && emulator.is32Bit() && !sys.fitsArm32NativeFields()) {
            emulator.getMemory().setErrno(UnixEmulator.EINVAL);
            return -1;
        }
        // Zero the native struct first so alignment holes (ARM64 pad→totalhigh) stay 0.
        int structSize = emulator.is64Bit()
                ? UnidbgStructure.calculateSize(SysInfo64.class)
                : UnidbgStructure.calculateSize(SysInfo32.class);
        info.write(0, new byte[structSize], 0, structSize);
        if (emulator.is64Bit()) {
            SysInfo64 packed = new SysInfo64(info);
            if (sys != null) {
                applySysinfo64(packed, sys);
            }
            packed.pack();
        } else {
            SysInfo32 packed = new SysInfo32(info);
            if (sys != null) {
                applySysinfo32(packed, sys);
            }
            packed.pack();
        }
        if (sys != null) {
            long[] loads = sys.getLoads();
            TraceEnvironmentEventSink.emit(emulator, "linux_sys", "sysinfo",
                    "uptime=" + sys.getUptime()
                            + ",loads=" + loads[0] + "/" + loads[1] + "/" + loads[2]
                            + ",totalRam=" + sys.getTotalRam()
                            + ",freeRam=" + sys.getFreeRam()
                            + ",sharedRam=" + sys.getSharedRam()
                            + ",bufferRam=" + sys.getBufferRam()
                            + ",totalSwap=" + sys.getTotalSwap()
                            + ",freeSwap=" + sys.getFreeSwap()
                            + ",procs=" + sys.getProcs()
                            + ",memUnit=" + sys.getMemUnit(),
                    "json-config",
                    "读取配置的 sysinfo");
        }
        return 0;
    }

    private static void applySysinfo32(SysInfo32 packed, TraceEnvironmentConfig.LinuxSysinfoConfig sys) {
        if (!sys.fitsArm32NativeFields()) {
            throw new IllegalStateException("linux.sysinfo exceeds ARM32 native field range");
        }
        long[] loads = sys.getLoads();
        packed.uptime = toArm32Signed32(sys.getUptime());
        packed.loads[0] = toArm32Unsigned32(loads[0]);
        packed.loads[1] = toArm32Unsigned32(loads[1]);
        packed.loads[2] = toArm32Unsigned32(loads[2]);
        packed.totalRam = toArm32Unsigned32(sys.getTotalRam());
        packed.freeRam = toArm32Unsigned32(sys.getFreeRam());
        packed.sharedRam = toArm32Unsigned32(sys.getSharedRam());
        packed.bufferRam = toArm32Unsigned32(sys.getBufferRam());
        packed.totalSwap = toArm32Unsigned32(sys.getTotalSwap());
        packed.freeSwap = toArm32Unsigned32(sys.getFreeSwap());
        packed.procs = (short) sys.getProcs();
        packed.pad = 0;
        packed.totalHigh = 0;
        packed.freeHigh = 0;
        packed.mem_unit = toArm32Unsigned32(sys.getMemUnit());
    }

    private static void applySysinfo64(SysInfo64 packed, TraceEnvironmentConfig.LinuxSysinfoConfig sys) {
        packed.uptime = sys.getUptime();
        packed.loads = sys.getLoads();
        packed.totalRam = sys.getTotalRam();
        packed.freeRam = sys.getFreeRam();
        packed.sharedRam = sys.getSharedRam();
        packed.bufferRam = sys.getBufferRam();
        packed.totalSwap = sys.getTotalSwap();
        packed.freeSwap = sys.getFreeSwap();
        packed.procs = (short) sys.getProcs();
        packed.pad = 0;
        packed.totalHigh = 0;
        packed.freeHigh = 0;
        packed.mem_unit = toArm32Unsigned32(sys.getMemUnit());
    }

    /** Exact signed 32-bit; rejects overflow instead of narrowing. */
    private static int toArm32Signed32(long value) {
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalStateException("linux.sysinfo value exceeds ARM32 signed 32-bit: " + value);
        }
        return (int) value;
    }

    /** Exact unsigned 32-bit bit pattern; rejects values outside {@code 0..4294967295}. */
    private static int toArm32Unsigned32(long value) {
        if (!TraceEnvironmentConfig.fitsArm32Unsigned32(value)) {
            throw new IllegalStateException("linux.sysinfo value exceeds ARM32 unsigned 32-bit: " + value);
        }
        return (int) value;
    }

    protected int setpriority(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int which = context.getIntArg(0);
        int who = context.getIntArg(1);
        int prio = context.getIntArg(2);
        if (log.isDebugEnabled()) {
            log.debug("setpriority which={}, who={}, prio={}", which, who, prio);
        }
        return 0;
    }

    private static final int SIG_BLOCK = 0;
    private static final int SIG_UNBLOCK = 1;
    private static final int SIG_SETMASK = 2;

    @Override
    protected int sigprocmask(Emulator<?> emulator, int how, Pointer set, Pointer oldset) {
        Task task = emulator.get(Task.TASK_KEY);
        SignalOps signalOps = task == null || task.isMainThread() ? emulator.getThreadDispatcher() : task;
        SigSet old = signalOps.getSigMaskSet();
        long previous = old == null ? 0 : old.getMask();
        if (set != null && how != SIG_BLOCK && how != SIG_UNBLOCK && how != SIG_SETMASK) {
            return -UnixEmulator.EINVAL;
        }
        long supplied = set == null ? 0 : emulator.is64Bit() ? set.getLong(0) : set.getInt(0) & 0xffffffffL;
        if (oldset != null) {
            if (emulator.is64Bit()) {
                oldset.setLong(0, previous);
            } else {
                oldset.setInt(0, (int) previous);
            }
        }
        if (set == null) {
            return 0;
        }
        // 9、19 不可被屏蔽；更换屏蔽集合不清空既有待决信号。
        long unmaskable = (1L << (SIGKILL - 1)) | (1L << (SIGSTOP - 1));
        long changed = (how == SIG_BLOCK ? previous | supplied : how == SIG_UNBLOCK ? previous & ~supplied : supplied) & ~unmaskable;
        if (old == null) {
            signalOps.setSigMaskSet(new UnixSigSet(changed));
        } else {
            old.setMask(changed);
        }
        // 解除屏蔽后先进入处理函数再继续原任务：主动让出一次触发调度。
        if (task != null) {
            for (com.github.unidbg.signal.SignalTask signal : task.getSignalTaskList()) {
                int number = signal.getSignalNumber();
                if (!signal.isHandling() && number > 0 && (changed & (1L << (number - 1))) == 0) {
                    throw new ThreadContextSwitchException().setReturnValue(0);
                }
            }
        }
        return 0;
    }

    /** 信号第一次实际投递时的处理层副作用：SA_RESETHAND 立即生效；队列中不再有同号未处理帧时清待决位。 */
    @Override
    public void onSignalDelivery(Emulator<?> emulator, int signal) {
        SigAction action = sigActionMap.get(signal);
        if (action != null && action.hasHandler() && (action.getFlags() & SigAction.SA_RESETHAND) != 0) {
            sigActionMap.remove(signal);
        }
        Task task = emulator.get(Task.TASK_KEY);
        SignalOps ops = task == null || task.isMainThread() ? emulator.getThreadDispatcher() : task;
        SigSet pending = ops.getSigPendingSet();
        if (pending != null) {
            boolean more = false;
            RunnableTask running = emulator.getThreadDispatcher().getRunningTask();
            if (task != null) {
                for (com.github.unidbg.signal.SignalTask queued : task.getSignalTaskList()) {
                    if (queued != running && queued.getSignalNumber() == signal && !queued.isHandling()) {
                        more = true;
                        break;
                    }
                }
            }
            if (!more) {
                pending.removeSigNumber(signal);
            }
        }
    }

    protected int rt_sigpending(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer set = context.getPointerArg(0);
        if (log.isDebugEnabled()) {
            log.debug("rt_sigpending set={}", set);
        }
        Task task = emulator.get(Task.TASK_KEY);
        SignalOps signalOps = task.isMainThread() ? emulator.getThreadDispatcher() : task;
        SigSet sigSet = signalOps.getSigPendingSet();
        if (set != null && sigSet != null) {
            if (emulator.is32Bit()) {
                set.setInt(0, (int) sigSet.getMask());
            } else {
                set.setLong(0, sigSet.getMask());
            }
        }
        return 0;
    }

    private static final int FUTEX_CMD_MASK = 0x7f;
    private static final int FUTEX_PRIVATE_FLAG = 0x80;
    private static final int MUTEX_SHARED_MASK = 0x2000;
    private static final int MUTEX_TYPE_MASK = 0xc000;
    private static final int FUTEX_WAIT = 0;
    private static final int FUTEX_WAKE = 1;
    private static final int FUTEX_FD = 2;
    private static final int FUTEX_REQUEUE = 3;
    private static final int FUTEX_CMP_REQUEUE = 4;

    public static final int ETIMEDOUT = 110;

    protected int futex(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer uaddr = context.getPointerArg(0);
        int futex_op = context.getIntArg(1);
        int val = context.getIntArg(2);
        // 无效/未对齐/不可读的客户地址按内核语义回退，不让宿主异常。
        if (uaddr == null) {
            return -UnixEmulator.EFAULT;
        }
        if ((UnidbgPointer.nativeValue(uaddr) & 3) != 0) {
            return -UnixEmulator.EINVAL;
        }
        if (!hasReadableAccess(emulator, UnidbgPointer.nativeValue(uaddr), 4)) {
            return -UnixEmulator.EFAULT;
        }
        int old = uaddr.getInt(0);
        boolean isPrivate = (futex_op & FUTEX_PRIVATE_FLAG) != 0;
        int cmd = futex_op & FUTEX_CMD_MASK;
        if (log.isDebugEnabled()) {
            log.debug("futex uaddr={}, isPrivate={}, cmd={}, val=0x{}, old=0x{}, LR={}", uaddr, isPrivate, cmd, Integer.toHexString(val), Integer.toHexString(old), context.getLRPointer());
        }

        Task task = emulator.get(Task.TASK_KEY);
        switch (cmd) {
            case FUTEX_WAIT:
                Pointer timeout = context.getPointerArg(3);
                if (timeout != null && !hasReadableAccess(emulator, UnidbgPointer.nativeValue(timeout), emulator.is64Bit() ? 16 : 8)) {
                    return -UnixEmulator.EFAULT;
                }
                TimeSpec timeSpec = timeout == null ? null : TimeSpec.createTimeSpec(emulator, timeout);
                if (timeSpec != null && (timeSpec.getTvSec() < 0 || timeSpec.getTvNsec() < 0 || timeSpec.getTvNsec() >= 1000000000L)) {
                    return -UnixEmulator.EINVAL;
                }
                if (old != val) {
                    return -UnixEmulator.EAGAIN;
                }
                if (timeSpec != null && timeSpec.getTvSec() == 0 && timeSpec.getTvNsec() == 0) {
                    return -ETIMEDOUT;
                }
                int mtype = val & MUTEX_TYPE_MASK;
                int shared = val & MUTEX_SHARED_MASK;
                if (log.isDebugEnabled()) {
                    log.debug("futex FUTEX_WAIT mtype=0x{}, shared={}, timeSpec={}, test={}, task={}", Integer.toHexString(mtype), shared, timeSpec, mtype | shared, task);
                }
                RunnableTask runningTask = emulator.getThreadDispatcher().getRunningTask();
                if (threadDispatcherEnabled && runningTask != null) {
                    if (timeSpec == null) {
                        // 受控调度入口的无限等待：捕获原始调用信息，供 SA_RESTART 原指令重试。
                        runningTask.setWaiter(emulator, new FutexIndefinitelyWaiter(emulator, uaddr, val));
                    } else {
                        runningTask.setWaiter(emulator, new FutexNanoSleepWaiter(emulator, uaddr, val, timeSpec));
                    }
                    throw new ThreadContextSwitchException();
                }
                if (threadDispatcherEnabled && emulator.getThreadDispatcher().getTaskCount() > 1) {
                    throw new ThreadContextSwitchException().setReturnValue(-ETIMEDOUT);
                } else {
                    return 0;
                }
            case FUTEX_WAKE:
                if (log.isDebugEnabled()) {
                    log.debug("futex FUTEX_WAKE val=0x{}, old={}, task={}", Integer.toHexString(val), old, task);
                }
                int count = wakeFutexWaiters(emulator, uaddr, val);
                if (count > 0 && emulator.getThreadDispatcher().getRunningTask() != null) {
                    throw new ThreadContextSwitchException().setReturnValue(count);
                }
                return count;
            case FUTEX_CMP_REQUEUE:
                if (log.isDebugEnabled()) {
                    log.debug("futex FUTEX_CMP_REQUEUE val=0x{}, old={}, task={}", Integer.toHexString(val), old, task);
                }
                return 0;
            default:
                if (log.isDebugEnabled()) {
                    emulator.attach().debug("Unsupported futex_op=0x" + Integer.toHexString(futex_op));
                }
                throw new AbstractMethodError("futex_op=0x" + Integer.toHexString(futex_op));
        }
    }

    /** FUTEX_WAKE 计数语义：同址至多唤醒 limit 位等待者，返回实际唤醒数；limit<=0 时不唤醒任何人，与内核一致。
     * 扫描范围包含排队中尚未入列的任务与正在处理中的信号帧等待者，回调线程的唤醒也能命中。 */
    private int wakeFutexWaiters(Emulator<?> emulator, Pointer uaddr, int limit) {
        int count = 0;
        if (limit <= 0) {
            return count;
        }
        wakeTasks:
        for (Task t : emulator.getThreadDispatcher().getAllTasks()) {
            List<RunnableTask> waiting = new ArrayList<>();
            waiting.add(t);
            for (com.github.unidbg.signal.SignalTask signal : t.getSignalTaskList()) {
                if (signal.isHandling()) {
                    waiting.add(signal);
                }
            }
            for (RunnableTask task : waiting) {
                Waiter waiter = task.getWaiter();
                if (waiter instanceof FutexWaiter && ((FutexWaiter) waiter).wakeUp(uaddr)) {
                    if (++count >= limit) {
                        break wakeTasks;
                    }
                }
            }
        }
        return count;
    }

    /** 客户地址可读性探测；未映射或不可读时返回 false，供 futex 参数校验回退 EFAULT。 */
    private boolean hasReadableAccess(Emulator<?> emulator, long address, int size) {
        try {
            emulator.getBackend().mem_read(address, size);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 客户地址可写性探测；未映射或不可写时返回 false，供 siginfo 输出校验回退 EFAULT。 */
    private boolean hasWritableAccess(Emulator<?> emulator, long address, int size) {
        try {
            emulator.getBackend().mem_write(address, new byte[size]);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 同步信号等待：校验参数并先消费既有待决信号；无匹配时挂起等待相匹配的异步信号，
     * 命中返回真实信号号，超时或无匹配按 -EAGAIN/-EINTR 写回。 */
    protected int rt_sigtimedwait(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer set = context.getPointerArg(0);
        Pointer info = context.getPointerArg(1);
        Pointer timeout = context.getPointerArg(2);
        long sigsetsize = emulator.is64Bit() ? context.getLongArg(3) : context.getIntArg(3) & 0xffffffffL;
        if (sigsetsize != 8) {
            return -UnixEmulator.EINVAL;
        }
        if (set == null || !hasReadableAccess(emulator, UnidbgPointer.nativeValue(set), 8)) {
            return -UnixEmulator.EFAULT;
        }
        // 9 (SIGKILL) 与 19 (SIGSTOP) 不参与同步消费。
        long mask = set.getLong(0) & ~((1L << 8) | (1L << 18));
        long seconds = -1, nanos = -1;
        if (timeout != null) {
            if (!hasReadableAccess(emulator, UnidbgPointer.nativeValue(timeout), emulator.is64Bit() ? 16 : 8)) {
                return -UnixEmulator.EFAULT;
            }
            seconds = emulator.is64Bit() ? timeout.getLong(0) : timeout.getInt(0);
            nanos = emulator.is64Bit() ? timeout.getLong(8) : timeout.getInt(4);
            if (seconds < 0 || nanos < 0 || nanos >= 1000000000L) {
                return -UnixEmulator.EINVAL;
            }
        }
        Task task = emulator.get(Task.TASK_KEY);
        // 消费队列一致性：待决位与对应未处理信号帧同步移除；命中即刻返回信号号。
        int consumed = consumePendingSignal(emulator, task, mask, info);
        if (consumed != 0) {
            return consumed;
        }
        if (seconds == 0 && nanos == 0) {
            return -UnixEmulator.EAGAIN;
        }
        if (log.isDebugEnabled()) {
            emulator.attach().debug("rt_sigtimedwait sigSet=" + new UnixSigSet(mask) + ", timeout=" + seconds + "s+" + nanos + "ns");
        }
        RunnableTask running = emulator.getThreadDispatcher().getRunningTask();
        if (task == null || running == null) {
            throw new UnsupportedOperationException("阻塞信号等待需要受控调度入口，请使用模块函数调用");
        }
        Long duration = timeout == null ? null
                : seconds > (Long.MAX_VALUE - nanos) / 1000000000L ? Long.MAX_VALUE : seconds * 1000000000L + nanos;
        running.setWaiter(emulator, new SignalWaiter(emulator, this, task, mask, info, duration));
        throw new ThreadContextSwitchException();
    }

    /** 待决集合中是否存在掩码内信号；9、19 不计入同步消费。 */
    public final boolean hasPendingSignal(Emulator<?> emulator, Task task, long mask) {
        SignalOps signalOps = task == null || task.isMainThread() ? emulator.getThreadDispatcher() : task;
        SigSet pending = signalOps.getSigPendingSet();
        return pending != null && (pending.getMask() & mask) != 0;
    }

    /** 同步消费：移除待决位并同摘对应未处理信号帧；仍有同号排队帧时保留待决位。 */
    public final int consumePendingSignal(Emulator<?> emulator, Task task, long mask) {
        return consumePendingSignal(emulator, task, mask, null);
    }

    /** 先出队再拷贝信息；输出故障不把已消费的信号放回；等待续跑与即时消费共用此路径。 */
    public final int consumePendingSignal(Emulator<?> emulator, Task task, long mask, Pointer info) {
        SignalOps signalOps = task == null || task.isMainThread() ? emulator.getThreadDispatcher() : task;
        SigSet sigPendingSet = signalOps.getSigPendingSet();
        if (sigPendingSet == null) {
            return 0;
        }
        for (Integer signum : new UnixSigSet(mask & ~((1L << 8) | (1L << 18)))) {
            if (sigPendingSet.containsSigNumber(signum)) {
                com.github.unidbg.signal.SignalTask consumed = null;
                if (task != null) {
                    for (com.github.unidbg.signal.SignalTask pending : task.getSignalTaskList()) {
                        if (pending.getSignalNumber() == signum && !pending.isHandling()) {
                            consumed = pending;
                            break;
                        }
                    }
                }
                if (consumed != null) {
                    task.removeSignalTask(consumed);
                    consumed.destroy(emulator);
                }
                boolean remaining = false;
                if (task != null) {
                    for (com.github.unidbg.signal.SignalTask pending : task.getSignalTaskList()) {
                        remaining |= pending.getSignalNumber() == signum && !pending.isHandling();
                    }
                }
                if (!remaining) {
                    sigPendingSet.removeSigNumber(signum);
                }
                if (info != null) {
                    // 输出信息在消费之后写入；不可写时按 EFAULT 上报，已消费的信号不回放。
                    byte[] bytes = new byte[128];
                    if (consumed instanceof SignalTask) {
                        Pointer recorded = ((SignalTask) consumed).getSigInfo();
                        if (recorded != null) {
                            bytes = emulator.getBackend().mem_read(UnidbgPointer.nativeValue(recorded), 128);
                        }
                    }
                    if (!hasWritableAccess(emulator, UnidbgPointer.nativeValue(info), 128)) {
                        return -UnixEmulator.EFAULT;
                    }
                    info.write(0, bytes, 0, bytes.length);
                    info.setInt(0, signum);
                }
                return signum;
            }
        }
        return 0;
    }

    protected int rt_sigqueue(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int tgid = context.getIntArg(0);
        int sig = context.getIntArg(1);
        UnidbgPointer info = context.getPointerArg(2);
        if (log.isDebugEnabled()) {
            log.debug("rt_sigqueue tgid={}, sig={}", tgid, sig);
        }
        Task task = emulator.get(Task.TASK_KEY);
        // 检查pid是有匹配进程存在
        if (!(tgid == 0 || tgid == -1 || Math.abs(tgid) == emulator.getPid())) {
            return -UnixEmulator.ESRCH;
        }
        // 检查进程是否存在, 无需发送信号
        if (sig == 0) {
            return 0;
        }
        if (sig < 0 || sig > 64) {
            return -UnixEmulator.EINVAL;
        }
        if (task != null) {
            SigAction sigAction = sigActionMap.get(sig);
            return processSignal(emulator, sig, task, sigAction, info);
        }
        throw new UnsupportedOperationException();
    }

    @Override
    protected FileResult<AndroidFileIO> createFdDir(int oflags, String pathname) {
        List<DirectoryFileIO.DirectoryEntry> list = new ArrayList<>();
        for (Map.Entry<Integer, AndroidFileIO> entry : fdMap.entrySet()) {
            list.add(new DirectoryFileIO.DirectoryEntry(DirectoryFileIO.DirentType.DT_LNK, entry.getKey().toString()));
        }
        return FileResult.<AndroidFileIO>success(new DirectoryFileIO(oflags, pathname, list.toArray(new DirectoryFileIO.DirectoryEntry[0])));
    }

    @Override
    protected FileResult<AndroidFileIO> createTaskDir(Emulator<AndroidFileIO> emulator, int oflags, String pathname) {
        return FileResult.<AndroidFileIO>success(new DirectoryFileIO(oflags, pathname, new DirectoryFileIO.DirectoryEntry(false, Integer.toString(emulator.getPid()))));
    }

    protected long statfs64(Emulator<AndroidFileIO> emulator, String path, Pointer buf) {
        FileResult<AndroidFileIO> result = resolve(emulator, path, IOConstants.O_RDONLY);
        if (result == null) {
            log.info("statfs64 buf={}, path={}", buf, path);
            emulator.getMemory().setErrno(UnixEmulator.ENOENT);
            return -1;
        }
        if (result.isSuccess()) {
            StatFS statFS = emulator.is64Bit() ? new StatFS64(buf) : new StatFS32(buf);
            int ret = result.io.statfs(statFS);
            if (ret != 0) {
                log.info("statfs64 buf={}, path={}, ret={}", buf, path, ret);
            } else {
                // Overlay filesystem.statfs only after underlying FileIO.statfs succeeds.
                // Config does not create missing paths; apply packs once and emits one sidecar.
                ConfiguredFileStatFs.apply(emulator, path, statFS);
                if (verbose) {
                    System.out.printf("File statfs '%s' from %s%n", result.io, emulator.getContext().getLRPointer());
                }
                if (log.isDebugEnabled()) {
                    log.debug("statfs64 buf={}, path={}", buf, path);
                }
            }
            return ret;
        } else {
            log.info("statfs64 buf={}, path={}", buf, path);
            emulator.getMemory().setErrno(result.errno);
            return -1;
        }
    }

    /**
     * FD {@code fstatfs}/{@code fstatfs64}: look up {@code fdMap}, then overlay
     * {@code filesystem.statfs} using {@link AndroidFileIO#getPath()} after a successful
     * {@link AndroidFileIO#statfs}. Config does not create missing fds and does not read the host.
     * Null/empty virtual paths skip overlay and sidecar but still return the underlying result.
     */
    protected long fstatfs64(Emulator<AndroidFileIO> emulator, int fd, Pointer buf) {
        AndroidFileIO io = fdMap.get(fd);
        if (io == null) {
            if (log.isDebugEnabled()) {
                log.debug("fstatfs64 fd={}, buf={}, errno=" + UnixEmulator.EBADF, fd, buf);
            }
            emulator.getMemory().setErrno(UnixEmulator.EBADF);
            return -1;
        }
        StatFS statFS = emulator.is64Bit() ? new StatFS64(buf) : new StatFS32(buf);
        int ret = io.statfs(statFS);
        if (ret != 0) {
            log.info("fstatfs64 fd={}, buf={}, ret={}", fd, buf, ret);
        } else {
            String path = io.getPath();
            if (path != null && !path.isEmpty()) {
                ConfiguredFileStatFs.apply(emulator, path, statFS, "fstatfs");
            }
            if (verbose) {
                System.out.printf("File fstatfs '%s' from %s%n", io, emulator.getContext().getLRPointer());
            }
            if (log.isDebugEnabled()) {
                log.debug("fstatfs64 fd={}, buf={}", fd, buf);
            }
        }
        return ret;
    }

    protected int pipe2(Emulator<?> emulator) {
        try {
            RegisterContext context = emulator.getContext();
            Pointer pipefd = context.getPointerArg(0);
            int flags = context.getIntArg(1);
            int writefd = getMinFd();
            Pair<AndroidFileIO, AndroidFileIO> pair = getPipePair(emulator, writefd);
            this.fdMap.put(writefd, pair.getLeft());
            int readfd = getMinFd();
            this.fdMap.put(readfd, pair.getRight());
            pipefd.setInt(0, readfd);
            pipefd.setInt(4, writefd);
            if (log.isDebugEnabled()) {
                log.debug("pipe2 pipefd={}, flags=0x{}, readfd={}, writefd={}", pipefd, flags, readfd, writefd);
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return 0;
    }

    protected Pair<AndroidFileIO, AndroidFileIO> getPipePair(Emulator<?> emulator, int writefd) throws IOException {
        PipedInputStream inputStream = new PipedInputStream();
        PipedOutputStream outputStream = new PipedOutputStream(inputStream);
        AndroidFileIO writeIO = new PipedWriteFileIO(outputStream, writefd);
        AndroidFileIO readIO = new PipedReadFileIO(inputStream, writefd);
        log.info("Return default pipe pair.");
        return new Pair<>(writeIO, readIO);
    }

    protected int fchmodat(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int dirfd = context.getIntArg(0);
        Pointer pathname_p = context.getPointerArg(1);
        int mode = context.getIntArg(2);
        int flags = context.getIntArg(3);
        if (pathname_p == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return -1;
        }
        String pathname = pathname_p.getString(0);
        if (log.isDebugEnabled()) {
            log.debug("fchmodat dirfd={}, pathname={}, mode=0x{}, flags=0x{}", dirfd, pathname, Integer.toHexString(mode), Integer.toHexString(flags));
        }
        return 0;
    }

    protected int fchownat(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int dirfd = context.getIntArg(0);
        Pointer pathname_p = context.getPointerArg(1);
        int owner = context.getIntArg(2);
        int group = context.getIntArg(3);
        int flags = context.getIntArg(4);
        if (pathname_p == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return -1;
        }
        String pathname = pathname_p.getString(0);
        if (log.isDebugEnabled()) {
            log.debug("fchownat dirfd={}, pathname={}, owner={}, group={}, flags=0x{}", dirfd, pathname, owner, group, Integer.toHexString(flags));
        }
        return 0;
    }

    protected int mkdirat(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int dirfd = context.getIntArg(0);
        Pointer pathname_p = context.getPointerArg(1);
        int mode = context.getIntArg(2);
        if (pathname_p == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return -1;
        }
        String pathname = pathname_p.getString(0);
        if (log.isDebugEnabled()) {
            log.debug("mkdirat dirfd={}, pathname={}, mode={}", dirfd, pathname, Integer.toHexString(mode));
        }
        if (dirfd != IO.AT_FDCWD) {
            throw new BackendException();
        }
        if (emulator.getFileSystem().mkdir(pathname, mode)) {
            if (log.isDebugEnabled()) {
                log.debug("mkdir pathname={}, mode={}", pathname, mode);
            }
            return 0;
        } else {
            log.info("mkdir pathname={}, mode={}", pathname, mode);
            emulator.getMemory().setErrno(UnixEmulator.EACCES);
            return -1;
        }
    }

    final int select(int nfds, Pointer checkfds, Pointer clearfds, boolean checkRead) {
        int count = 0;
        for (int i = 0; i < nfds; i++) {
            int mask = checkfds.getInt(i / 32);
            if (((mask >> i) & 1) == 1) {
                AndroidFileIO io = fdMap.get(i);
                if (!checkRead || io.canRead()) {
                    count++;
                } else {
                    mask &= ~(1 << i);
                    checkfds.setInt(i / 32, mask);
                }
            }
        }
        if (count > 0) {
            if (clearfds != null) {
                for (int i = 0; i < nfds; i++) {
                    clearfds.setInt(i / 32, 0);
                }
            }
        }
        return count;
    }

    protected int sigaltstack(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer ss = context.getPointerArg(0);
        Pointer old_ss = context.getPointerArg(1);
        if (log.isDebugEnabled()) {
            log.debug("sigaltstack ss={}, old_ss={}", ss, old_ss);
        }
        return 0;
    }

    protected int renameat(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int olddirfd = context.getIntArg(0);
        String oldpath = context.getPointerArg(1).getString(0);
        int newdirfd = context.getIntArg(2);
        String newpath = context.getPointerArg(3).getString(0);
        int ret = emulator.getFileSystem().rename(oldpath, newpath);
        if (ret != 0) {
            log.info("renameat olddirfd={}, oldpath={}, newdirfd={}, newpath={}", olddirfd, oldpath, newdirfd, newpath);
        } else {
            log.debug("renameat olddirfd={}, oldpath={}, newdirfd={}, newpath={}", olddirfd, oldpath, newdirfd, newpath);
        }
        return 0;
    }

    protected int unlinkat(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int dirfd = context.getIntArg(0);
        Pointer pathname = context.getPointerArg(1);
        int flags = context.getIntArg(2);
        if (pathname == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return -1;
        }
        emulator.getFileSystem().unlink(pathname.getString(0));
        if (log.isDebugEnabled()) {
            log.info("unlinkat dirfd={}, pathname={}, flags={}", dirfd, pathname.getString(0), flags);
        }
        return 0;
    }

    protected void exit(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int status = context.getIntArg(0);
        Task task = emulator.get(Task.TASK_KEY);
        // 线程任务记录退出状态；主线程退出且无其它存活任务时进程随之退出，在调度边界统一清理。
        emulator.getThreadDispatcher().exitThread(task, status);
        wakeClearedIdWaiters(emulator, task);
        throw new ThreadContextSwitchException().setReturnValue(0);
    }

    /** CLONE_CHILD_CLEARTID 内核语义：线程退出清零线程号字后，至多唤醒一位在该字上等待的 futex 等待者，
     * 使真实 libc 的 pthread_join 能够返回。退出线程自身的上下文切换由随后的抛异常完成。 */
    private void wakeClearedIdWaiters(Emulator<?> emulator, Task task) {
        if (!(task instanceof MarshmallowThread)) {
            return;
        }
        Pointer tidptr = ((MarshmallowThread) task).getTidptr();
        if (tidptr == null) {
            return;
        }
        // 与正常 FUTEX_WAKE 复用同一计数逻辑：至多唤醒 limit 位，没有可唤醒者时不唤醒任何人。
        wakeFutexWaiters(emulator, tidptr, 1);
    }

    /** 整个进程退出：状态码入进程状态，调度边界完成清理并报告；绝不结束宿主。 */
    protected final void exitGroup(Emulator<?> emulator) {
        emulator.getThreadDispatcher().exitProcess(emulator.getContext().getIntArg(0));
        throw new ThreadContextSwitchException();
    }

    private static final int SIGKILL = 9;
    private static final int SIGSTOP = 19;
    private static final int SIG_ERR = -1;

    private final Map<Integer, SigAction> sigActionMap = new HashMap<>();

    @Override
    public MainTask createSignalHandlerTask(Emulator<?> emulator, int sig) {
        SigAction action = sigActionMap.get(sig);
        if (action != null) {
            return new SignalFunction(emulator, sig, action);
        }
        return super.createSignalHandlerTask(emulator, sig);
    }

    @Override
    protected int sigaction(Emulator<?> emulator, int signum, Pointer act, Pointer oldact) {
        SigAction action = SigAction.create(emulator, act);
        SigAction oldAction = SigAction.create(emulator, oldact);
        if (log.isDebugEnabled()) {
            log.debug("sigaction signum={}, action={}, oldAction={}", signum, action, oldAction);
        }
        if (SIGKILL == signum || SIGSTOP == signum) {
            if (oldAction != null) {
                oldAction.setSaHandler(SIG_ERR);
                oldAction.pack();
            }
            return -UnixEmulator.EINVAL;
        }
        SigAction lastAction = sigActionMap.put(signum, action);
        if (oldAction != null) {
            if (lastAction == null) {
                oldact.write(0, new byte[oldAction.size()], 0, oldAction.size());
            } else {
                oldAction.setSaHandler(lastAction.getSaHandler());
                oldAction.setSaRestorer(lastAction.getSaRestorer());
                oldAction.setFlags(lastAction.getFlags());
                oldAction.setMask(lastAction.getMask());
                oldAction.pack();
            }
        }
        return 0;
    }

    @Override
    public final boolean supportsNativeFaults() {
        return true;
    }

    /** 引擎原生故障转来宾信号：无处理函数则带故障证据终止模拟进程；有处理函数则排入信号帧投递。
     * 显式信号（kill/tgkill）不走此路径，因此其故障证据保持为空。 */
    @Override
    public final boolean handleNativeFault(Emulator<?> emulator, com.github.unidbg.arm.backend.NativeFault fault) {
        Task task = emulator.get(Task.TASK_KEY);
        if (task == null || emulator.getThreadDispatcher().getRunningTask() == null) {
            return false;
        }
        int signal = fault.isIllegalInstruction() ? 4 : 11;
        int code = fault.access != null && fault.access.isProtectionViolation() ? 2 : 1;
        SignalOps ops = task.isMainThread() ? emulator.getThreadDispatcher() : task;
        forceFaultDisposition(ops, signal);
        SigAction action = sigActionMap.get(signal);
        if (action == null || !action.hasHandler()) {
            // 无处理函数：与旧版一致——不投递信号、不终止进程，让 emulate 吞掉故障并把任务标记完成，
            // 避免在故障指令处无限重跑。返回 false 使 NativeFaultException 向 emulate 传播。
            if (log.isDebugEnabled()) {
                log.debug("native fault no handler: {}", fault.description());
            }
            return false;
        }
        // 有处理函数：构造 siginfo（信号编号、原因码、故障地址）排入信号帧，调度边界投递。
        java.nio.ByteBuffer bytes = java.nio.ByteBuffer.allocate(128).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bytes.putInt(0, signal);
        bytes.putInt(8, code);
        if (emulator.is64Bit()) {
            bytes.putLong(16, fault.address);
        } else {
            bytes.putInt(12, (int) fault.address);
        }
        com.github.unidbg.memory.MemoryBlock block = emulator.getMemory().malloc(128, true);
        block.getPointer().write(0, bytes.array(), 0, 128);
        SigSet pending = ops.getSigPendingSet();
        if (pending == null) {
            pending = new UnixSigSet(0);
            ops.setSigPendingSet(pending);
        }
        pending.addSigNumber(signal);
        task.addSignalTask(new SignalTask(signal, action, block.getPointer()).withOwnedSigInfo(block), false);
        return true;
    }

    /** 故障信号绕过屏蔽与默认处置：解除屏蔽并把 SIG_IGN 复位，确保已安装的处理函数能接管。 */
    private void forceFaultDisposition(SignalOps ops, int signal) {
        SigSet blocked = ops.getSigMaskSet();
        SigAction action = sigActionMap.get(signal);
        if (blocked != null && blocked.containsSigNumber(signal) || action != null && action.getSaHandler() == 1) {
            if (action != null) {
                action.setSaHandler(0);
            }
            if (blocked != null) {
                blocked.removeSigNumber(signal);
            }
        }
    }

    protected int kill(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int pid = context.getIntArg(0);
        int sig = context.getIntArg(1);
        if (log.isDebugEnabled()) {
            log.debug("kill pid={}, sig={}", pid, sig);
        }
        if (sig < 0 || sig > 64) {
            return -UnixEmulator.EINVAL;
        }
        Task task = emulator.get(Task.TASK_KEY);
        if (emulator.getThreadDispatcher().getProcessState().isExited()) {
            return -UnixEmulator.ESRCH;
        }
        if (pid == 0 || pid == emulator.getPid() || pid < -1 && -(long) pid == getConfiguredPgid(emulator, emulator.getPid())) {
            if (sig == 0) {
                return 0; // 0 号信号只检查存在性，不投递。
            }
            if (task == null) {
                task = emulator.getThreadDispatcher().findTask(0);
            }
            if (task == null) {
                return -UnixEmulator.ESRCH;
            }
            SigAction action = sigActionMap.get(sig);
            return processSignal(emulator, sig, task, action, null, true);
        }
        return -UnixEmulator.ESRCH;
    }

    // 来宾通过 gettid 拿到的是配置线程号，调度器内部主任务仍以进程号索引。
    private static Task findSignalTarget(Emulator<?> emulator, int tid) {
        ThreadDispatcher dispatcher = emulator.getThreadDispatcher();
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config != null && tid == config.getTid(emulator.getPid())) {
            return dispatcher.findTask(0);
        }
        return dispatcher.findTask(tid);
    }

    private int processSignal(Emulator<?> emulator, int sig, Task task, SigAction action, Pointer sig_info) {
        return processSignal(emulator, sig, task, action, sig_info, true);
    }

    // processWide: kill() 面向整个进程；tkill/tgkill 面向单个线程。
    // 线程定向的 SIGKILL/SIGSTOP 无处理函数时只入队（与旧版一致），不终止整个模拟进程。
    private int processSignal(Emulator<?> emulator, int sig, Task task, SigAction action, Pointer sig_info,
                              boolean processWide) {
        ThreadDispatcher threadDispatcher = emulator.getThreadDispatcher();
        if (sig == 18) {
            // SIGCONT：清掉被忽略的停止类待决信号并恢复进程。
            for (int stop : new int[] { 19, 20, 21, 22 }) {
                discardIgnoredPending(emulator, stop);
            }
            threadDispatcher.continueProcess();
        } else if (SigAction.isStop(sig)) {
            discardIgnoredPending(emulator, 18);
        }
        SignalOps signalOps = task.isMainThread() ? threadDispatcher : task;
        SigSet sigMaskSet = signalOps.getSigMaskSet();
        boolean blocked = sig != 9 && sig != 19 && sigMaskSet != null && sigMaskSet.containsSigNumber(sig);
        // 无处理函数的默认致命信号只在全进程定向（kill）时终止模拟进程；
        // 线程定向（tkill/tgkill，包括来宾自伤/abort）无处理函数时只入队，与旧版行为一致。
        boolean fatalNoHandler = processWide && sig != 9 && sig != 19
                && !blocked && !SigAction.isIgnored(sig, action)
                && (action == null || !action.hasHandler());
        if ((sig == 9 || sig == 19) && processWide || fatalNoHandler) {
            // 默认致命信号终止模拟进程（保留故障证据），SIGSTOP 族暂停；只影响来宾，不触碰宿主。
            if (SigAction.isStop(sig)) {
                threadDispatcher.stopProcess(sig);
            } else {
                threadDispatcher.terminateProcess(sig, SigAction.requestsCoreDump(sig));
            }
            if (emulator.isRunning()) {
                emulator.getBackend().emu_stop();
                throw new ThreadContextSwitchException().setReturnValue(0);
            }
            return 0;
        }
        if (blocked || action != null && action.hasHandler()) {
            SigSet sigPendingSet = signalOps.getSigPendingSet();
            if (sigPendingSet == null) {
                sigPendingSet = new UnixSigSet(0);
                signalOps.setSigPendingSet(sigPendingSet);
            }
            sigPendingSet.addSigNumber(sig);
            // 只入队一次：由统一选取按掩码核对后派发；默认动作信号在投递时处置。
            // 入队不打断既有等待者，屏蔽期间也不忙循环。
            task.addSignalTask(new SignalTask(sig, action, sig_info), false);
            if (!blocked && emulator.isRunning()) {
                emulator.getBackend().emu_stop();
                throw new ThreadContextSwitchException().setReturnValue(0);
            }
        }
        return 0;
    }

    private void discardIgnoredPending(Emulator<?> emulator, int signal) {
        ThreadDispatcher dispatcher = emulator.getThreadDispatcher();
        SigSet mainPending = dispatcher.getSigPendingSet();
        if (mainPending != null) {
            mainPending.removeSigNumber(signal);
        }
        for (Task task : dispatcher.getAllTasks()) {
            SigSet pending = task.isMainThread() ? mainPending : task.getSigPendingSet();
            if (pending != null) {
                pending.removeSigNumber(signal);
            }
            for (com.github.unidbg.signal.SignalTask queued : task.getSignalTaskList()) {
                if (queued.getSignalNumber() == signal && !queued.isHandling()) {
                    task.removeSignalTask(queued);
                    queued.destroy(emulator);
                }
            }
        }
    }

    protected int tgkill(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        int tgid = context.getIntArg(0);
        int tid = context.getIntArg(1);
        int sig = context.getIntArg(2);
        if (log.isDebugEnabled()) {
            log.debug("tgkill tgid={}, tid={}, sig={}", tgid, tid, sig);
        }
        if (tgid <= 0 || tid <= 0) {
            return -UnixEmulator.EINVAL;
        }
        Task target = findSignalTarget(emulator, tid);
        if (tgid != emulator.getPid() || target == null || emulator.getThreadDispatcher().getProcessState().isExited()) {
            return -UnixEmulator.ESRCH;
        }
        if (sig == 0) {
            return 0; // 0 号信号只检查存在性，不投递。
        }
        if (sig < 0 || sig > 64) {
            return -UnixEmulator.EINVAL;
        }
        SigAction action = sigActionMap.get(sig);
        return processSignal(emulator, sig, target, action, null, false);
    }

    protected int tkill(Emulator<?> emulator) {
        int tid = emulator.getContext().getIntArg(0), sig = emulator.getContext().getIntArg(1);
        if (tid <= 0) {
            return -UnixEmulator.EINVAL;
        }
        Task task = findSignalTarget(emulator, tid);
        if (task == null || emulator.getThreadDispatcher().getProcessState().isExited()) {
            return -UnixEmulator.ESRCH;
        }
        if (sig == 0) {
            return 0; // 0 号信号只检查存在性，不投递。
        }
        if (sig < 0 || sig > 64) {
            return -UnixEmulator.EINVAL;
        }
        return processSignal(emulator, sig, task, sigActionMap.get(sig), null, false);
    }

    protected int set_tid_address(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer tidptr = context.getPointerArg(0);
        if (log.isDebugEnabled()) {
            log.debug("set_tid_address tidptr={}", tidptr);
        }
        Task task = emulator.get(Task.TASK_KEY);
        if (task instanceof MarshmallowThread) {
            MarshmallowThread thread = (MarshmallowThread) task;
            thread.set_tid_address(tidptr);
        }
        return 0;
    }

    private int threadId;

    protected final int incrementThreadId(Emulator<?> emulator) {
        if (threadId == 0) {
            threadId = emulator.getPid();
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        int mainTid = config == null ? emulator.getPid() : config.getTid(emulator.getPid());
        int id;
        do {
            id = (++threadId) & 0xffff;
        } while (id == 0 || id == mainTid || id == emulator.getPid());
        return id; // http://androidxref.com/6.0.1_r10/xref/bionic/libc/bionic/pthread_mutex.cpp#215
    }

    /** 与来宾创建的线程共用编号空间；回调只能由当前模拟器的调度线程登记，避免与主线程号、进程号及已有任务冲突。 */
    public final int allocateCallbackThreadId(Emulator<?> emulator) {
        if (emulator.getSyscallHandler() != this || !threadDispatcherEnabled) {
            throw new IllegalStateException("请先在当前模拟器启用线程调度");
        }
        ThreadDispatcher dispatcher = emulator.getThreadDispatcher();
        dispatcher.checkProcessExecutionAllowed();
        for (int i = 0; i < 65536; i++) {
            int id = incrementThreadId(emulator);
            if (id != 0 && id != emulator.getPid() && dispatcher.findTask(id) == null) {
                return id;
            }
        }
        throw new IllegalStateException("没有可用的回调线程编号");
    }

    protected int nanosleep(Emulator<?> emulator) {
        RegisterContext context = emulator.getContext();
        Pointer req = context.getPointerArg(0);
        Pointer rem = context.getPointerArg(1);
        TimeSpec timeSpec = TimeSpec.createTimeSpec(emulator, req);
        if (log.isDebugEnabled()) {
            log.debug("nanosleep req={}, rem={}, timeSpec={}", req, rem, timeSpec);
        }
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config != null && config.getMonotonicNanos() != null
                && config.isNanosleepAdvancesVirtualTime()) {
            long ms = timeSpec.toMillis();
            if (ms > 0L) {
                config.addVirtualTime(ms);
            }
            return 0;
        }
        RunnableTask runningTask = emulator.getThreadDispatcher().getRunningTask();
        if (threadDispatcherEnabled && runningTask != null) {
            runningTask.setWaiter(emulator, new NanoSleepWaiter(emulator, rem, timeSpec));
            throw new ThreadContextSwitchException().setReturnValue(0);
        } else {
            try {
                java.lang.Thread.sleep(timeSpec.toMillis());
            } catch (InterruptedException ignored) {
            }
            return 0;
        }
    }

    protected int fallocate(Emulator<AndroidFileIO> emulator) {
        RegisterContext context = emulator.getContext();
        int fd = context.getIntArg(0);
        int mode = context.getIntArg(1);
        int offset = context.getIntArg(2);
        int len = context.getIntArg(3);
        if (log.isDebugEnabled()) {
            log.debug("fallocate fd={}, mode=0x{}, offset={}, len={}", fd, Integer.toHexString(mode), offset, len);
        }
        return 0;
    }

    /**
     * {@code mincore}: when {@code linux.mincore} is configured, write one byte per page
     * ({@code 1} if {@code resident} is true, else {@code 0}). Missing node does not take over.
     */
    public Integer tryMincore(Emulator<?> emulator) {
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        if (config == null || !config.isLinuxMincoreConfigured()) {
            return null;
        }
        RegisterContext context = emulator.getContext();
        long start = context.getLongArg(0);
        long length = context.getLongArg(1);
        Pointer vec = context.getPointerArg(2);
        if (vec == null) {
            emulator.getMemory().setErrno(UnixEmulator.EFAULT);
            return Integer.valueOf(-1);
        }
        int pageSize = emulator.getPageAlign();
        if (pageSize <= 0) {
            pageSize = 4096;
        }
        long pages = (length + pageSize - 1) / pageSize;
        byte fill = (byte) (config.isLinuxMincoreResident() ? 1 : 0);
        for (long i = 0; i < pages; i++) {
            vec.setByte(i, fill);
        }
        TraceEnvironmentEventSink.emit(emulator, "linux_sys", "mincore",
                "pages=" + pages + ",resident=" + config.isLinuxMincoreResident(),
                "json-config", "写入配置的 mincore 驻留标记");
        return Integer.valueOf(0);
    }

}
