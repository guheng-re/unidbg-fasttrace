package com.meituan;

import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.Module;
import com.github.unidbg.arm.backend.Backend;
import com.github.unidbg.arm.backend.CodeHook;
import com.github.unidbg.arm.backend.UnHook;
import com.github.unidbg.arm.backend.WriteHook;
import com.github.unidbg.env.TraceEnvironmentConfig;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.android.AndroidResolver;
import com.github.unidbg.linux.android.dvm.AbstractJni;
import com.github.unidbg.linux.android.dvm.ArrayListObject;
import com.github.unidbg.linux.android.dvm.BaseVM;
import com.github.unidbg.linux.android.dvm.DalvikModule;
import com.github.unidbg.linux.android.dvm.DvmClass;
import com.github.unidbg.linux.android.dvm.DvmObject;
import com.github.unidbg.linux.android.dvm.StringObject;
import com.github.unidbg.linux.android.dvm.VM;
import com.github.unidbg.linux.android.dvm.VaList;
import com.github.unidbg.linux.android.dvm.VarArg;
import com.github.unidbg.linux.android.dvm.array.ArrayObject;
import com.github.unidbg.linux.android.dvm.array.ByteArray;
import com.github.unidbg.linux.android.dvm.wrapper.DvmBoolean;
import com.github.unidbg.linux.android.dvm.wrapper.DvmInteger;
import com.github.unidbg.linux.android.dvm.wrapper.DvmLong;
import com.github.unidbg.memory.Memory;
import com.github.unidbg.pointer.UnidbgPointer;
import com.github.unidbg.spi.LibraryFile;
import unicorn.Arm64Const;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 美团 12.66.404 libmtguard.so
 *
 * 12.66 没有 MainBridge。同签名的 native 方法是
 * com.meituan.android.common.mtguard.ShellBridge.main(int, Object[])Object[]
 * （private static native）。Java 侧 main3 原样转给它。
 *
 * 命令（从 classes5.dex / 侧载 dex 调用点还原）：
 *   1   ShellBridge：加载后初始化，参数 [soPath, preloadDir]，返回 [Integer errno]
 *   100 ShellBridge：业务初始化，参数 [Context, Integer]
 *   120 ShellBridge：请求签名，参数 [CandyOriginalMaterial]
 * 侧载 dex 在 main2(75) 里再调 MainBridge.main(2, [payload, host])。
 * 这两个 main 不是同一个 native：ShellBridge 在 0x41d44，MainBridge 在初始化时登记到 0x476c0。
 */
public class MtGuardMain extends AbstractJni {

    private static final String PKG = "com.sankuai.meituan";
    private static final String APP_KEY = "9b69f861-e054-4bc4-9daf-d36ae205ed3e";
    private static final String PIC = "ms_com.sankuai.meituan";
    private static final String SEC = "ppd_com.sankuai.meituan.xbt";
    private static final String SDK = "6.7.15";
    private static final String DATA_DIR = "/data/data/" + PKG;
    private static final String SOURCE_DIR = "/data/app/" + PKG + "-1/base.apk";
    private static final String NATIVE_DIR = "/data/app/" + PKG + "-1/lib/arm64";
    private static final String PROFILE =
            "D:\\project\\unidbg-fasttrace\\profiles\\pixel6-oriole-13\\device-fingerprint.json";
    /** HAS_CODE | ALLOW_CLEAR_USER_DATA | ALLOW_BACKUP | LARGE_HEAP | SUPPORTS_RTL | EXTRACT_NATIVE_LIBS */
    private static final int APP_FLAGS = 0x4 | 0x40 | 0x8000 | 0x100000 | 0x400000 | 0x10000000;
    private static final String MAIN = "main(I[Ljava/lang/Object;)[Ljava/lang/Object;";

    private final AndroidEmulator emulator;
    private final VM vm;
    private final DvmClass shellBridge;
    private final DvmClass mainBridge;
    private final DvmObject<?> context;
    private final DvmObject<?> applicationInfo;
    private final DvmObject<?> metaBundle;
    private final DvmClass materialClass;
    private DvmObject<?> dexClassLoader;
    private final Map<String, DvmObject<?>> staticObjects = new HashMap<String, DvmObject<?>>();
    private final Map<String, Integer> staticInts = new HashMap<String, Integer>();
    private final Map<String, Long> staticLongs = new HashMap<String, Long>();
    private final Map<String, Boolean> staticBools = new HashMap<String, Boolean>();
    /** 大整数长度异常时停掉模拟，避免零填充跑飞后 cmd 100 空转。 */
    private volatile boolean abort;
    /** 当前 ShellBridge.main 命令。used 监视只在 cmd 100 上打开。 */
    private int currentCmd;
    private boolean usedWatchArmed;
    /** 同一个池子地址只清一次，避免第二次回到分配点时把已经刻好的对象抹掉。 */
    private final java.util.Set<Long> zeroedPools = new java.util.HashSet<Long>();
    /** cmd 72 会再进一次 native main(3)，只做一次。 */
    private boolean didInternalInit;
    /** MTGuard.sFirstLaunchTime。同一次进程里保持不变，不能每次读取都换一个 now。 */
    private final long firstLaunchMillis = System.currentTimeMillis();
    /** main2(39) 的 SyncStoreManager。这次 rootfs 没有落过 dfp，按空仓库回答。 */
    private DvmObject<?> idStore;
    /** case 75 先调 main(2)，回来后把返回值写进这张表。 */
    private DvmObject<?> signMap;
    private boolean captureNested;
    /** svc 返回后跳进这里，在同一次模拟里调用 ShellBridge.main。 */
    private long nestCode;

    private MtGuardMain(File apk) {
        emulator = AndroidEmulatorBuilder.for64Bit()
                .setProcessName(PKG)
                .setEnvironmentProfile(PROFILE)
                .build();
        emulator.getSyscallHandler().setEnableThreadDispatcher(true);
        vm = emulator.createDalvikVM(apk);

        Memory memory = emulator.getMemory();
        memory.setLibraryResolver(new AndroidResolver(23) {
            @Override
            public LibraryFile resolveLibrary(Emulator<?> emulator, String libraryName) {
                try {
                    LibraryFile fromApk = vm.findLibrary(libraryName);
                    if (fromApk != null) {
                        return fromApk;
                    }
                } catch (RuntimeException ignored) {
                    // apk has no such library; fall through to the system resolver
                }
                return super.resolveLibrary(emulator, libraryName);
            }
        });

        vm.setJni(this);
        vm.setVerbose(false);
        vm.addNotFoundClass("de/robv/android/xposed/XposedBridge");
        vm.addNotFoundClass("de.robv.android.xposed.XposedBridge");

        context = vm.resolveClass("android/content/Context").newObject(PKG);
        applicationInfo = vm.resolveClass("android/content/pm/ApplicationInfo").newObject(PKG);
        Map<String, String> meta = new LinkedHashMap<String, String>();
        meta.put("mtguard_appkey", APP_KEY);
        meta.put("mtguard_pic", PIC);
        meta.put("mtguard_sec", SEC);
        metaBundle = vm.resolveClass("android/os/Bundle").newObject(new AppMeta(meta));
        // GetMethodID(ClassLoader.loadClass) 必须能在 PathClassLoader / DexClassLoader 实例上找到。
        DvmClass classLoader = vm.resolveClass("java/lang/ClassLoader");
        vm.resolveClass("dalvik/system/PathClassLoader", classLoader);
        DvmClass baseDex = vm.resolveClass("dalvik/system/BaseDexClassLoader", classLoader);
        vm.resolveClass("dalvik/system/DexClassLoader", baseDex);
        shellBridge = vm.resolveClass("com/meituan/android/common/mtguard/ShellBridge");
        mainBridge = vm.resolveClass("com/meituan/android/common/mtguard/MainBridge");
        DvmClass candyBase = vm.resolveClass(
                "com/meituan/android/common/mtguard/wtscore/plugin/sign/core/CandyBaseMaterial");
        DvmClass candyIface = vm.resolveClass(
                "com/meituan/android/common/mtguard/wtscore/plugin/sign/core/CandyOriginalMaterial");
        materialClass = vm.resolveClass(
                "com/meituan/android/common/mtguard/wtscore/plugin/sign/core/IIVTQYOSF$1",
                candyBase, candyIface);

        plantGuestFiles(apk);
    }

    /** 把 apk 和 libmtguard*.so 放到 native 会去 open 的 guest 路径上。 */
    private void plantGuestFiles(File apk) {
        File root = emulator.getFileSystem().getRootDir();
        File libDir = new File(root, NATIVE_DIR);
        new File(root, DATA_DIR + "/files").mkdirs();
        new File(root, "data/local/tmp").mkdirs();
        libDir.mkdirs();
        File hostLibs = new File(apk.getParentFile(), "libs");
        File[] sos = hostLibs.listFiles();
        try {
            if (sos != null) {
                for (File so : sos) {
                    if (so.isFile() && so.getName().endsWith(".so")) {
                        Files.copy(so.toPath(), new File(libDir, so.getName()).toPath(),
                                StandardCopyOption.REPLACE_EXISTING);
                    }
                }
            }
            Files.copy(apk.toPath(), new File(root, SOURCE_DIR).toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new IllegalStateException("plant guest files", e);
        }
        System.out.println("guest sourceDir=" + SOURCE_DIR + " nativeDir=" + NATIVE_DIR);
    }

    private StringObject str(String value) {
        return new StringObject(vm, value == null ? "" : value);
    }

    private DvmObject<?> callMain(int cmd, ArrayObject args) {
        System.out.println("CALL ShellBridge.main cmd=" + cmd);
        currentCmd = cmd;
        return shellBridge.callStaticJniMethodObject(emulator, MAIN, cmd, args);
    }

    private void init() {
        DalvikModule dm = vm.loadLibrary("mtguard", true);
        System.out.println("loaded " + dm.getModule().name
                + " base=0x" + Long.toHexString(dm.getModule().base)
                + " size=0x" + Long.toHexString(dm.getModule().size));
        watchBignumCopy(dm.getModule());
        dm.callJNI_OnLoad(emulator);
        System.out.println("JNI_OnLoad returned");

        DvmObject<?> init = callMain(1, new ArrayObject(str(""), str("")));
        System.out.println("RESULT init(1) " + describe(init));
        if (abort) {
            System.out.println("ABORT before cmd 100");
            return;
        }

        DvmObject<?> ready = callMain(100, new ArrayObject(context, DvmInteger.valueOf(vm, 0)));
        System.out.println("RESULT init(100) " + describe(ready));
    }

    /**
     * libmtguard.so+0x14b938 是大整数拷贝。目标 used 曾达到 0x844aba，
     * 随后按每个 limb 4 字节把目标尾部清零，写出已映射堆之外。
     * 那个值是 calloc 没清掉的池子里残留指针的低 32 位。
     */
    private void watchBignumCopy(final Module module) {
        final long base = module.base;
        final long entry = base + 0x14b938L;
        final long poolReturn = base + 0x14b234L;
        emulator.getBackend().hook_add_new(new CodeHook() {
            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                long pool = reg(backend, Arm64Const.UC_ARM64_REG_X0);
                if (pool == 0) {
                    System.out.println("scratch pool alloc returned null");
                    return;
                }
                long ctx = memLong(backend, base + 0x265dd8L);
                int g = ctx == 0 ? 0 : memInt(backend, ctx + 0x20);
                long nbytes = scratchPoolBytes(g);
                byte[] head = backend.mem_read(pool, 8);
                boolean dirty = false;
                for (byte b : head) {
                    if (b != 0) {
                        dirty = true;
                        break;
                    }
                }
                System.out.println(String.format(
                        "scratch-pool %x bytes=%x G=%x dirty=%s head=%02x%02x%02x%02x%02x%02x%02x%02x",
                        pool, nbytes, g, dirty,
                        head[0] & 0xff, head[1] & 0xff, head[2] & 0xff, head[3] & 0xff,
                        head[4] & 0xff, head[5] & 0xff, head[6] & 0xff, head[7] & 0xff));
                // 大块 calloc 只保证开头几个字节是 0，后面的对象槽还留着上次的指针。
                // 每个新地址整池清一次。同一地址再次回到这里时对象已经刻好，不能再清。
                if (zeroedPools.add(pool) && nbytes > 0 && nbytes <= 0x800000L) {
                    backend.mem_write(pool, new byte[(int) nbytes]);
                    System.out.println(String.format("scratch-pool zeroed %x", pool));
                }
                // 分配返回后 G 会被折半，carve 用的是折半后的步长。used 写在每个对象起点。
                watchScratchUsed(pool, g, base);
            }

            @Override
            public void onAttach(UnHook unHook) {
            }

            @Override
            public void detach() {
            }
        }, poolReturn, poolReturn + 4, null);
        emulator.getBackend().hook_add_new(new CodeHook() {
            private int hits;

            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                if (address != entry) {
                    return;
                }
                long x0 = reg(backend, Arm64Const.UC_ARM64_REG_X0);
                long x1 = reg(backend, Arm64Const.UC_ARM64_REG_X1);
                int n0 = memInt(backend, x0);
                int n1 = memInt(backend, x1);
                int u0 = n0 & 0x7fffffff;
                int u1 = n1 & 0x7fffffff;
                hits++;
                boolean bad = u0 > 0x10000 || u1 > 0x10000;
                if (!bad && hits > 12) {
                    return;
                }
                long lr = reg(backend, Arm64Const.UC_ARM64_REG_LR);
                System.out.println(String.format(
                        "bn-copy hit=%d x0=%x used=%x digits=%x x1=%x used=%x digits=%x lr=so+%x",
                        hits, x0, n0, memLong(backend, x0 + 8), x1, n1, memLong(backend, x1 + 8), lr - base));
                if (!bad) {
                    return;
                }
                dumpMem(backend, "src", x0, 0x40);
                dumpMem(backend, "dst", x1, 0x40);
                long ctx = memLong(backend, base + 0x23bb00L);
                long inner = ctx == 0 ? 0 : memLong(backend, ctx);
                System.out.println(String.format(
                        "ctx=%x inner=%x inner20=%x inner228=%x dstAsPtr=%x",
                        ctx, inner,
                        inner == 0 ? 0 : memInt(backend, inner + 0x20),
                        inner == 0 ? 0 : memLong(backend, inner + 0x228),
                        memLong(backend, x1)));
                if (inner != 0) {
                    dumpMem(backend, "inner+200", inner + 0x200, 0x40);
                }
                long sp = reg(backend, Arm64Const.UC_ARM64_REG_SP);
                System.out.print("stack-rets");
                byte[] stack = backend.mem_read(sp, 0x180);
                for (int i = 0; i + 8 <= stack.length; i += 8) {
                    long v = 0;
                    for (int b = 7; b >= 0; b--) {
                        v = (v << 8) | (stack[i + b] & 0xffL);
                    }
                    long off = v - base;
                    if (off > 0 && off < module.size) {
                        System.out.print(String.format(" sp+%x=so+%x", i, off));
                    }
                }
                System.out.println();
                try {
                    emulator.getUnwinder().unwind();
                } catch (RuntimeException e) {
                    System.out.println("unwind failed " + e);
                }
                abort = true;
                backend.emu_stop();
            }

            @Override
            public void onAttach(UnHook unHook) {
            }

            @Override
            public void detach() {
            }
        }, entry, entry + 4, null);
        // mp_zero。used 已经大过池子时，在入口停下，别让 str q0 写出映射。
        final long zeroEntry = base + 0x14ab44L;
        emulator.getBackend().hook_add_new(new CodeHook() {
            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                long mp = reg(backend, Arm64Const.UC_ARM64_REG_X0);
                if (mp == 0) {
                    return;
                }
                int used = memInt(backend, mp) & 0x7fffffff;
                if (used <= 0x10000) {
                    return;
                }
                long lr = reg(backend, Arm64Const.UC_ARM64_REG_LR);
                long text = reg(backend, Arm64Const.UC_ARM64_REG_X27);
                System.out.println(String.format(
                        "mp-zero mp=%x used=%x digits=%x lr=so+%x x27=%x",
                        mp, used, memLong(backend, mp + 8), lr - base, text));
                dumpMem(backend, "mp", mp, 0x20);
                dumpMem(backend, "as-ptr", memLong(backend, mp), 0x20);
                dumpGuestString(backend, "x27", text, 96);
                dumpRets(backend, base, module.size);
                abort = true;
                backend.emu_stop();
            }

            @Override
            public void onAttach(UnHook unHook) {
            }

            @Override
            public void detach() {
            }
        }, zeroEntry, zeroEntry + 4, null);
    }

    /**
     * 折半后的对象步长是 8 * ((((G+1)*4+15)>>3)+1)。
     * 只盯每个对象开头 4 字节，避免 limb 写入把模拟拖死。
     */
    private void watchScratchUsed(final long pool, int oldG, final long base) {
        if (oldG <= 0 || currentCmd != 100 || usedWatchArmed) {
            return;
        }
        usedWatchArmed = true;
        int newG = (oldG - 1) >> 1;
        long stride8 = ((((newG + 1L) & 0xffffffffL) << 2) + 0xf) >>> 3;
        final long step = (stride8 + 1) << 3;
        System.out.println(String.format(
                "used-watch pool=%x step=%x oldG=%x newG=%x", pool, step, oldG, newG));
        for (int i = 0; i < 0x1b; i++) {
            // 8 字节窗口：str w 和 str x 都能整段落下，又碰不到 +8 的 digits 指针。
            final long header = pool + step * i;
            emulator.getBackend().hook_add_new(new WriteHook() {
                @Override
                public void hook(Backend backend, long address, int size, long value, Object user) {
                    if (address != header) {
                        return;
                    }
                    // 8 字节写入经常是指针，不是 bignum 的 used。
                    // 真正的长度爆炸仍由 mp_zero 入口拦住。
                    if (size != 4) {
                        return;
                    }
                    long low = value & 0x7fffffffL;
                    if (low <= 0x10000L) {
                        return;
                    }
                    long pc = reg(backend, Arm64Const.UC_ARM64_REG_PC);
                    long lr = reg(backend, Arm64Const.UC_ARM64_REG_LR);
                    System.out.println(String.format(
                            "hdr-store addr=%x size=%d value=%x pc=so+%x lr=so+%x",
                            address, size, value, pc - base, lr - base));
                    dumpRets(backend, base, 0x278000L);
                    abort = true;
                    backend.emu_stop();
                }

                @Override
                public void onAttach(UnHook unHook) {
                }

                @Override
                public void detach() {
                }
            }, header, header + 7, null);
        }
    }

    private void dumpRets(Backend backend, long base, long size) {
        long sp = reg(backend, Arm64Const.UC_ARM64_REG_SP);
        System.out.print("stack-rets");
        byte[] stack = backend.mem_read(sp, 0x180);
        for (int i = 0; i + 8 <= stack.length; i += 8) {
            long v = 0;
            for (int b = 7; b >= 0; b--) {
                v = (v << 8) | (stack[i + b] & 0xffL);
            }
            long off = v - base;
            if (off > 0 && off < size) {
                System.out.print(String.format(" sp+%x=so+%x", i, off));
            }
        }
        System.out.println();
    }

    private static void dumpGuestString(Backend backend, String label, long address, int max) {
        if (address < 0x1000) {
            System.out.println(label + " unmapped " + Long.toHexString(address));
            return;
        }
        try {
            byte[] raw = backend.mem_read(address, max);
            int n = 0;
            while (n < raw.length && raw[n] != 0) {
                n++;
            }
            System.out.println(label + " \"" + new String(raw, 0, n, StandardCharsets.US_ASCII) + "\"");
        } catch (RuntimeException e) {
            System.out.println(label + " read failed " + e.getMessage());
        }
    }

    /** 复刻 0x14b04c 在 w0=0x1b 时算出的 calloc 字节数。 */
    private static long scratchPoolBytes(int g) {
        long w2 = (g + 1L) & 0xffffffffL;
        long x2 = ((long) (int) w2) << 2;
        x2 = (x2 + 0xf) >>> 3;
        long x0 = x2 * 0x1b + 0x1b + 1;
        return (x0 & 0xffffffffL) << 3;
    }

    private static long reg(Backend backend, int id) {
        return backend.reg_read(id).longValue();
    }

    private static int memInt(Backend backend, long address) {
        byte[] b = backend.mem_read(address, 4);
        return (b[0] & 0xff) | ((b[1] & 0xff) << 8) | ((b[2] & 0xff) << 16) | ((b[3] & 0xff) << 24);
    }

    private static long memLong(Backend backend, long address) {
        byte[] b = backend.mem_read(address, 8);
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[i] & 0xffL);
        }
        return v;
    }

    private static void dumpMem(Backend backend, String label, long address, int size) {
        byte[] b = backend.mem_read(address, size);
        StringBuilder sb = new StringBuilder();
        sb.append(label).append(" @").append(Long.toHexString(address)).append(':');
        for (byte value : b) {
            sb.append(String.format(" %02x", value & 0xff));
        }
        System.out.println(sb);
    }

    private DvmObject<?> sign(String method, String url, byte[] body, String contentType, String userAgent) throws Exception {
        URI uri = URI.create(url);
        Map<String, String> headers = new LinkedHashMap<String, String>();
        if (userAgent != null) {
            headers.put("User-Agent", userAgent);
        }
        if (contentType != null) {
            headers.put("Content-Type", contentType);
        }
        Material material = new Material(method, uri, body == null ? new byte[0] : body, contentType, userAgent, headers);
        DvmObject<?> obj = materialClass.newObject(material);
        DvmObject<?> out = callMain(120, new ArrayObject(obj));
        System.out.println("RESULT sign(120) " + describe(out));
        return out;
    }

    @Override
    public DvmObject<?> callStaticObjectMethodV(BaseVM vm, DvmClass dvmClass, String signature, VaList vaList) {
        if ("java/lang/Long->valueOf(J)Ljava/lang/Long;".equals(signature)) {
            long value = vaList.getLongArg(0);
            System.out.println("Long.valueOf " + value);
            return DvmLong.valueOf(vm, value);
        }
        if ("java/lang/Integer->valueOf(I)Ljava/lang/Integer;".equals(signature)) {
            return DvmInteger.valueOf(vm, vaList.getIntArg(0));
        }
        if ("java/lang/Boolean->valueOf(Z)Ljava/lang/Boolean;".equals(signature)) {
            return DvmBoolean.valueOf(vm, vaList.getIntArg(0) != 0);
        }
        if ("java/lang/String->format(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;".equals(signature)) {
            return formatString(vaList.getObjectArg(0), vaList.getObjectArg(1));
        }
        if ("java/lang/System->getProperty(Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return systemProperty(vaList.getObjectArg(0), null);
        }
        if ("java/lang/System->getProperty(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return systemProperty(vaList.getObjectArg(0), vaList.getObjectArg(1));
        }
        if ("android/util/Base64->decode(Ljava/lang/String;I)[B".equals(signature)) {
            StringObject text = vaList.getObjectArg(0);
            return decodeBase64(text == null ? "" : text.getValue(), vaList.getIntArg(1));
        }
        if ("java/security/Signature->getInstance(Ljava/lang/String;)Ljava/security/Signature;".equals(signature)) {
            return signatureInstance(vaList.getObjectArg(0));
        }
        if (signature != null && signature.startsWith("com/meituan/android/common/mtguard/ShellBridge->main2")) {
            return shellMain2(vaList.getIntArg(0), vaList.getObjectArg(1));
        }
        if (signature != null && signature.startsWith("com/meituan/android/common/mtguard/MainBridge->main2")) {
            return dexMain2(vaList.getIntArg(0), vaList.getObjectArg(1));
        }
        if ("com/meituan/android/common/mtguard/MainBridge->getClassLoader()Ljava/lang/ClassLoader;".equals(signature)) {
            return mainBridgeLoader();
        }
        if ("java/lang/Class->forName(Ljava/lang/String;)Ljava/lang/Class;".equals(signature)) {
            return forName(vm, vaList.getObjectArg(0));
        }
        if ("android/os/SystemProperties->get(Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return androidProperty(vaList.getObjectArg(0), null, false);
        }
        if ("android/os/SystemProperties->get(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return androidProperty(vaList.getObjectArg(0), vaList.getObjectArg(1), true);
        }
        return super.callStaticObjectMethodV(vm, dvmClass, signature, vaList);
    }

    @Override
    public DvmObject<?> callStaticObjectMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg) {
        if ("java/lang/Long->valueOf(J)Ljava/lang/Long;".equals(signature)) {
            long value = varArg.getLongArg(0);
            System.out.println("Long.valueOf " + value);
            return DvmLong.valueOf(vm, value);
        }
        if ("java/lang/Integer->valueOf(I)Ljava/lang/Integer;".equals(signature)) {
            return DvmInteger.valueOf(vm, varArg.getIntArg(0));
        }
        if ("java/lang/Boolean->valueOf(Z)Ljava/lang/Boolean;".equals(signature)) {
            return DvmBoolean.valueOf(vm, varArg.getIntArg(0) != 0);
        }
        if ("java/lang/String->format(Ljava/lang/String;[Ljava/lang/Object;)Ljava/lang/String;".equals(signature)) {
            return formatString(varArg.getObjectArg(0), varArg.getObjectArg(1));
        }
        if ("java/lang/System->getProperty(Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return systemProperty(varArg.getObjectArg(0), null);
        }
        if ("java/lang/System->getProperty(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;".equals(signature)) {
            return systemProperty(varArg.getObjectArg(0), varArg.getObjectArg(1));
        }
        if ("android/util/Base64->decode(Ljava/lang/String;I)[B".equals(signature)) {
            StringObject text = varArg.getObjectArg(0);
            return decodeBase64(text == null ? "" : text.getValue(), varArg.getIntArg(1));
        }
        if ("java/security/Signature->getInstance(Ljava/lang/String;)Ljava/security/Signature;".equals(signature)) {
            return signatureInstance(varArg.getObjectArg(0));
        }
        if (signature != null && signature.startsWith("com/meituan/android/common/mtguard/ShellBridge->main2")) {
            return shellMain2(varArg.getIntArg(0), varArg.getObjectArg(1));
        }
        if (signature != null && signature.startsWith("com/meituan/android/common/mtguard/MainBridge->main2")) {
            return dexMain2(varArg.getIntArg(0), varArg.getObjectArg(1));
        }
        if ("com/meituan/android/common/mtguard/MainBridge->getClassLoader()Ljava/lang/ClassLoader;".equals(signature)) {
            return mainBridgeLoader();
        }
        if ("java/lang/Class->forName(Ljava/lang/String;)Ljava/lang/Class;".equals(signature)) {
            return forName(vm, varArg.getObjectArg(0));
        }
        return super.callStaticObjectMethod(vm, dvmClass, signature, varArg);
    }

    @Override
    public long callStaticLongMethodV(BaseVM vm, DvmClass dvmClass, String signature, VaList vaList) {
        Long time = systemTime(signature);
        if (time != null) {
            return time;
        }
        return super.callStaticLongMethodV(vm, dvmClass, signature, vaList);
    }

    @Override
    public long callStaticLongMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg) {
        Long time = systemTime(signature);
        if (time != null) {
            return time;
        }
        return super.callStaticLongMethod(vm, dvmClass, signature, varArg);
    }

    private DvmObject<?> generatePublic(DvmObject<?> factory, DvmObject<?> spec) {
        try {
            KeyFactory keyFactory = (KeyFactory) factory.getValue();
            X509EncodedKeySpec encoded = (X509EncodedKeySpec) spec.getValue();
            PublicKey key = keyFactory.generatePublic(encoded);
            System.out.println("generatePublic " + key.getAlgorithm() + " " + key.getFormat());
            return vm.resolveClass("java/security/PublicKey").newObject(key);
        } catch (Exception e) {
            System.out.println("generatePublic failed " + e);
            return null;
        }
    }

    private ByteArray decodeBase64(String text, int flags) {
        String cleaned = text == null ? "" : text;
        java.util.Base64.Decoder decoder = (flags & 8) != 0
                ? java.util.Base64.getUrlDecoder()
                : java.util.Base64.getMimeDecoder();
        byte[] decoded;
        try {
            decoded = decoder.decode(cleaned);
        } catch (IllegalArgumentException e) {
            decoded = new byte[0];
            System.out.println("Base64.decode failed flags=" + flags + " " + e.getMessage());
        }
        System.out.println("Base64.decode flags=" + flags + " in=" + cleaned.length() + " out=" + decoded.length);
        return new ByteArray(vm, decoded);
    }

    private DvmObject<?> systemProperty(DvmObject<?> keyObj, DvmObject<?> defObj) {
        String key = keyObj instanceof StringObject ? ((StringObject) keyObj).getValue() : "";
        String fallback = defObj instanceof StringObject ? ((StringObject) defObj).getValue() : null;
        String value = fallback;
        if ("java.io.tmpdir".equals(key)) {
            value = "/data/local/tmp";
        } else if ("os.arch".equals(key)) {
            value = "aarch64";
        } else if ("os.name".equals(key)) {
            value = "Linux";
        } else if ("os.version".equals(key)) {
            value = "5.10.43-android12-9";
        } else if ("java.vm.name".equals(key)) {
            value = "Dalvik";
        } else if ("java.vm.version".equals(key)) {
            value = "2.1.0";
        } else if ("line.separator".equals(key)) {
            value = "\n";
        } else if ("file.separator".equals(key)) {
            value = "/";
        } else if ("path.separator".equals(key)) {
            value = ":";
        } else if ("user.home".equals(key) || "user.dir".equals(key)) {
            value = DATA_DIR;
        }
        System.out.println("System.getProperty " + key + "=" + value);
        return value == null ? null : str(value);
    }

    private DvmObject<?> formatString(DvmObject<?> format, DvmObject<?> args) {
        String pattern = format instanceof StringObject ? ((StringObject) format).getValue() : String.valueOf(format);
        Object[] values = new Object[0];
        if (args instanceof ArrayObject) {
            DvmObject<?>[] raw = ((ArrayObject) args).getValue();
            values = new Object[raw.length];
            for (int i = 0; i < raw.length; i++) {
                values[i] = raw[i] == null ? null : raw[i].getValue();
            }
        }
        String formatted;
        try {
            formatted = String.format(pattern, values);
        } catch (RuntimeException e) {
            formatted = pattern;
            System.out.println("String.format failed " + pattern + " " + e);
        }
        System.out.println("String.format \"" + pattern + "\" -> \"" + formatted + "\"");
        return str(formatted);
    }

    private static Long systemTime(String signature) {
        if ("java/lang/System->currentTimeMillis()J".equals(signature)) {
            long now = System.currentTimeMillis();
            System.out.println("System.currentTimeMillis " + now);
            return now;
        }
        if ("java/lang/System->nanoTime()J".equals(signature)) {
            return System.nanoTime();
        }
        return null;
    }

    private DvmObject<?> forName(BaseVM vm, StringObject name) {
        String value = name == null ? "" : name.getValue();
        System.out.println("Class.forName " + value);
        if (isHookFramework(value)) {
            vm.throwException(vm.resolveClass("java/lang/ClassNotFoundException").newObject(value));
            return null;
        }
        return vm.resolveClass(value.replace('.', '/'));
    }

    private DvmObject<?> androidProperty(DvmObject<?> keyObj, DvmObject<?> defaultObj, boolean hasDefault) {
        String key = keyObj instanceof StringObject ? ((StringObject) keyObj).getValue() : "";
        String fallback = defaultObj instanceof StringObject ? ((StringObject) defaultObj).getValue() : "";
        TraceEnvironmentConfig config = TraceEnvironmentConfig.get(emulator);
        String value = config == null ? null : config.getAndroidProperty(key);
        if (value == null) {
            value = hasDefault ? fallback : "";
        }
        System.out.println("SystemProperties.get " + key + " -> " + value);
        return str(value);
    }

    private static boolean isHookFramework(String name) {
        if (name == null) {
            return false;
        }
        String normalized = name.toLowerCase();
        return normalized.contains("xposed")
                || normalized.contains("lsposed")
                || normalized.contains("frida")
                || normalized.contains("substrate")
                || normalized.contains("sandhook");
    }

    @Override
    public DvmObject<?> newObjectV(BaseVM vm, DvmClass dvmClass, String signature, VaList vaList) {
        if ("dalvik/system/DexClassLoader-><init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;)V".equals(signature)) {
            return newDexClassLoader(dvmClass, vaList.getObjectArg(0), vaList.getObjectArg(1), vaList.getObjectArg(2));
        }
        if ("java/io/File-><init>(Ljava/lang/String;)V".equals(signature)) {
            return newGuestFile(dvmClass, vaList.getObjectArg(0));
        }
        if ("java/security/spec/X509EncodedKeySpec-><init>([B)V".equals(signature)) {
            ByteArray encoded = (ByteArray) vaList.getObjectArg(0);
            byte[] key = encoded == null ? new byte[0] : encoded.getValue();
            System.out.println("X509EncodedKeySpec bytes=" + key.length);
            return dvmClass.newObject(new X509EncodedKeySpec(key));
        }
        return super.newObjectV(vm, dvmClass, signature, vaList);
    }

    @Override
    public DvmObject<?> newObject(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg) {
        if ("dalvik/system/DexClassLoader-><init>(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/ClassLoader;)V".equals(signature)) {
            return newDexClassLoader(dvmClass, varArg.getObjectArg(0), varArg.getObjectArg(1), varArg.getObjectArg(2));
        }
        if ("java/io/File-><init>(Ljava/lang/String;)V".equals(signature)) {
            return newGuestFile(dvmClass, varArg.getObjectArg(0));
        }
        if ("java/security/spec/X509EncodedKeySpec-><init>([B)V".equals(signature)) {
            ByteArray encoded = (ByteArray) varArg.getObjectArg(0);
            byte[] key = encoded == null ? new byte[0] : encoded.getValue();
            System.out.println("X509EncodedKeySpec bytes=" + key.length);
            return dvmClass.newObject(new X509EncodedKeySpec(key));
        }
        return super.newObject(vm, dvmClass, signature, varArg);
    }

    private DvmObject<?> newDexClassLoader(DvmClass dvmClass, DvmObject<?> dexPath, DvmObject<?> optDir, DvmObject<?> libPath) {
        String dex = dexPath instanceof StringObject ? ((StringObject) dexPath).getValue() : String.valueOf(dexPath);
        String opt = optDir instanceof StringObject ? ((StringObject) optDir).getValue() : String.valueOf(optDir);
        String lib = libPath instanceof StringObject ? ((StringObject) libPath).getValue() : String.valueOf(libPath);
        System.out.println("DexClassLoader dex=" + dex + " opt=" + opt + " lib=" + lib);
        dexClassLoader = dvmClass.newObject(dex);
        return dexClassLoader;
    }

    private DvmObject<?> newGuestFile(DvmClass dvmClass, DvmObject<?> path) {
        String guest = path instanceof StringObject ? ((StringObject) path).getValue() : "";
        File host = guestToHost(guest);
        System.out.println("new File " + guest);
        return dvmClass.newObject(host);
    }

    private File guestToHost(String guest) {
        String relative = guest == null ? "" : guest.replace('\\', '/');
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        java.util.ArrayList<String> parts = new java.util.ArrayList<String>();
        for (String part : relative.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                if (!parts.isEmpty()) {
                    parts.remove(parts.size() - 1);
                }
                continue;
            }
            parts.add(part);
        }
        File file = emulator.getFileSystem().getRootDir();
        for (String part : parts) {
            file = new File(file, part);
        }
        return file;
    }

    private String toGuest(File file) {
        String root = emulator.getFileSystem().getRootDir().getAbsolutePath().replace('\\', '/');
        if (!root.endsWith("/")) {
            root = root + "/";
        }
        String path = file.getAbsolutePath().replace('\\', '/');
        if (path.startsWith(root)) {
            return "/" + path.substring(root.length());
        }
        return path.startsWith("/") ? path : "/" + path;
    }

    /** MainBridge.getClassLoader() 返回加载那份 dex 的 DexClassLoader。 */
    private DvmObject<?> mainBridgeLoader() {
        System.out.println("MainBridge.getClassLoader");
        if (dexClassLoader != null) {
            return dexClassLoader;
        }
        return vm.resolveClass("dalvik/system/PathClassLoader").newObject(PKG);
    }

    /**
     * 侧载 dex 里的 MainBridge.main2。和 APK 里 ShellBridge.main2 不是同一张表。
     * 52 是打日志；75 把 Candy 对象包成 sign/core/czjazaupf，native 再按方法名反射取值。
     */
    private DvmObject<?> dexMain2(int cmd, DvmObject<?> args) {
        System.out.println("MainBridge.main2 cmd=" + cmd + " args=" + describe(args));
        if (cmd == 3) {
            return context;
        }
        if (cmd == 6) {
            return str(SDK);
        }
        if (cmd == 39) {
            // getAdapter → MTGInterfaces → DFPManager.getIdStore()。没有本地 id 时各 getter 回空串。
            return idStore();
        }
        if (cmd == 51) {
            // ukeirose.zqffimcx。onActivityResumed 写成 2；没跑生命周期时静态值是 0。搜索请求发生在前台。
            staticInts.put("com/meituan/android/common/mtguard/ukeirose->zqffimcx:I", 2);
            System.out.println("main2 foreground=2");
            return str("2");
        }
        if (cmd == 86) {
            // qfysisoj 写入 ukeirose.czjazaupf：(now - sFirstLaunchTime) / 1000。
            long seconds = secondsSinceFirstLaunch();
            System.out.println("main2 uptimeSec=" + seconds);
            return str(Long.toString(seconds));
        }
        if (cmd == 52) {
            return null;
        }
        if (cmd == 54) {
            // utils/czjazaupf.gmtkby()：64 位进程返回 "64"，否则 "32"
            return str("64");
        }
        if (cmd == 72) {
            // state 0：internalInit 末尾是 MainBridge.main3(3, [true])。
            // 此刻模拟器还在跑，不能再 emu_start。把 LR 改到蹦床，svc 的 ret 会进去。
            if (!didInternalInit) {
                didInternalInit = true;
                staticBools.put("com/meituan/android/common/mtguard/MTGuard->appInitSuccess:Z", Boolean.TRUE);
                DvmBoolean flag = DvmBoolean.valueOf(vm, true);
                vm.addLocalObject(flag);
                armNestedMain(3, new ArrayObject(flag));
            }
            return null;
        }
        if (cmd == 75) {
            // dex 在这里调 main(2)，把返回的字符串放进 {"mtgsig": ...}。native 失败时是 "-1001"。
            DvmObject<?> material = null;
            if (args instanceof ArrayObject) {
                DvmObject<?>[] values = ((ArrayObject) args).getValue();
                if (values.length > 0) {
                    material = values[0];
                }
            }
            Map<String, String> table = new LinkedHashMap<String, String>();
            table.put("mtgsig", "-1001");
            signMap = vm.resolveClass("java/util/HashMap", vm.resolveClass("java/util/Map")).newObject(table);
            captureNested = signFromMaterial(material);
            return signMap;
        }
        System.out.println("MainBridge.main2 unhandled cmd=" + cmd);
        return null;
    }

    private DvmObject<?> idStore() {
        if (idStore == null) {
            idStore = vm.resolveClass("com/meituan/android/common/dfingerprint/store/SyncStoreManager")
                    .newObject("empty");
        }
        return idStore;
    }

    /** 空 SyncStoreManager：没有 handler 时 DFP id / local id 是 ""，interval 回退 24，xid 间隔回退 30。 */
    private boolean isIdStore(DvmObject<?> obj) {
        return idStore != null && obj == idStore;
    }

    private long secondsSinceFirstLaunch() {
        long seconds = Math.max(0L, (System.currentTimeMillis() - firstLaunchMillis) / 1000L);
        staticLongs.put("com/meituan/android/common/mtguard/ukeirose->czjazaupf:J", seconds);
        return seconds;
    }

    private DvmObject<?> idStoreObject(String signature, DvmObject<?> arg0) {
        System.out.println("idStore " + signature);
        if (signature == null) {
            return null;
        }
        if (signature.contains("getValue(")) {
            String key = arg0 instanceof StringObject ? ((StringObject) arg0).getValue() : String.valueOf(arg0);
            System.out.println("idStore getValue " + key + " -> \"\"");
            return str("");
        }
        if (signature.contains("getLocalDFPId(") || signature.contains("getLocalId(")) {
            return str("");
        }
        if (signature.contains("getInterval(")) {
            return DvmLong.valueOf(vm, 24L);
        }
        if (signature.contains("getLastUpdateTime(")) {
            return DvmLong.valueOf(vm, 0L);
        }
        if (signature.contains("->toString()")) {
            return str("SyncStoreManager");
        }
        System.out.println("idStore object unhandled " + signature);
        return null;
    }

    /**
     * 在当前这次 svc 返回后调用 ShellBridge.main(cmd, args)，完了再回到原来的 LR。
     * x16 会被被调函数改掉，所以返回地址先压栈。
     */
    private void armNestedMain(int cmd, DvmObject<?> args) {
        if (nestCode == 0) {
            nestCode = buildNestTrampoline();
        }
        // 侧载 dex 的 MainBridge.main 和 ShellBridge.main 不是同一个函数。
        // 命令 2（签名）、命令 3（internalInit）都在 MainBridge 上。
        UnidbgPointer fn = mainBridge.findNativeFunction(emulator, MAIN);
        if (fn == null) {
            System.out.println("nested main skipped, native not registered");
            return;
        }
        int argRef = vm.addLocalObject(args);
        Backend backend = emulator.getBackend();
        long back = reg(backend, Arm64Const.UC_ARM64_REG_LR);
        UnidbgPointer data = UnidbgPointer.pointer(emulator, nestCode + 0x60);
        data.setLong(0, back);
        data.setLong(8, fn.peer);
        data.setLong(16, ((UnidbgPointer) vm.getJNIEnv()).peer);
        data.setLong(24, mainBridge.hashCode());
        data.setLong(32, cmd);
        data.setLong(40, argRef);
        backend.reg_write(Arm64Const.UC_ARM64_REG_LR, nestCode);
        System.out.println(String.format(
                "arm nested main cmd=%d fn=%x back=%x cls=%x args=%x",
                cmd, fn.peer, back, mainBridge.hashCode() & 0xffffffffL, argRef & 0xffffffffL));
    }

    private long buildNestTrampoline() {
        UnidbgPointer block = emulator.getSvcMemory().allocate(0xa0, "nest-main");
        long data = block.peer + 0x60;
        int[] insn = new int[] {
                movWide(true, 16, (int) (data & 0xffff), 0),
                movWide(false, 16, (int) ((data >>> 16) & 0xffff), 1),
                movWide(false, 16, (int) ((data >>> 32) & 0xffff), 2),
                movWide(false, 16, (int) ((data >>> 48) & 0xffff), 3),
                0xD10043FF,                         // sub sp, sp, #0x10
                ldrXu(17, 16, 0),                   // ldr x17, [x16]
                0xF90003F1,                         // str x17, [sp]
                ldrXu(0, 16, 16),
                ldrXu(1, 16, 24),
                ldrXu(2, 16, 32),
                ldrXu(3, 16, 40),
                ldrXu(17, 16, 8),                   // ldr x17, [x16, #8]
                0xD63F0220,                         // blr x17
                0xD503201F,                         // nop，留下 main 的返回值
                0xF94003FE,                         // ldr x30, [sp]
                0x910043FF,                         // add sp, sp, #0x10
                0xD65F03C0                          // ret
        };
        byte[] code = new byte[insn.length * 4];
        for (int i = 0; i < insn.length; i++) {
            int value = insn[i];
            code[i * 4] = (byte) value;
            code[i * 4 + 1] = (byte) (value >>> 8);
            code[i * 4 + 2] = (byte) (value >>> 16);
            code[i * 4 + 3] = (byte) (value >>> 24);
        }
        block.write(0, code, 0, code.length);
        final long backFromCall = block.peer + 0x34;
        emulator.getBackend().hook_add_new(new CodeHook() {
            @Override
            public void hook(Backend backend, long address, int size, Object user) {
                if (address != backFromCall || !captureNested) {
                    return;
                }
                captureNested = false;
                long raw = reg(backend, Arm64Const.UC_ARM64_REG_X0);
                String sig = nestedSignature(raw);
                System.out.println("nested main(2) -> " + sig);
                if (signMap != null && signMap.getValue() instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, String> table = (Map<String, String>) signMap.getValue();
                    table.put("mtgsig", sig);
                    backend.reg_write(Arm64Const.UC_ARM64_REG_X0, signMap.hashCode());
                }
            }

            @Override
            public void onAttach(UnHook unHook) {
            }

            @Override
            public void detach() {
            }
        }, backFromCall, backFromCall + 4, null);
        System.out.println(String.format("nest trampoline %x", block.peer));
        return block.peer;
    }

    /**
     * main2 case 75：METHOD + 空格 + path + 空格 + query，POST body 最多拼 16200 字节，
     * 然后 MainBridge.main(2, [data, host])。
     */
    private String nestedSignature(long raw) {
        if (raw == 0) {
            return "-1001";
        }
        DvmObject<?> obj = vm.getObject((int) raw);
        System.out.println("nested object " + describe(obj));
        if (obj == null) {
            return "-1001";
        }
        if (obj instanceof ArrayObject) {
            DvmObject<?>[] values = ((ArrayObject) obj).getValue();
            if (values.length == 0 || values[0] == null || values[0].getValue() == null) {
                return "-1001";
            }
            return String.valueOf(values[0].getValue());
        }
        return obj.getValue() == null ? "-1001" : String.valueOf(obj.getValue());
    }

    /** @return 是否已经安排好 main(2)。蹦床返回后会改 signMap。 */
    private boolean signFromMaterial(DvmObject<?> material) {
        Object inner = material == null ? null : material.getValue();
        if (!(inner instanceof Material)) {
            System.out.println("sign material missing");
            return false;
        }
        Material src = (Material) inner;
        String path = src.uri.getRawPath();
        if (path == null || path.isEmpty()) {
            path = "/";
        }
        String text = (src.method == null ? "GET" : src.method) + " " + path + " " + canonicalQuery(src.uri.getRawQuery());
        byte[] head = text.getBytes(StandardCharsets.UTF_8);
        byte[] body = src.body == null ? new byte[0] : src.body;
        int n = Math.min(body.length, 16200);
        byte[] data = new byte[head.length + n];
        System.arraycopy(head, 0, data, 0, head.length);
        if (n > 0) {
            System.arraycopy(body, 0, data, head.length, n);
        }
        String host = src.uri.getHost() == null ? "" : src.uri.getHost();
        System.out.println("sign payload \"" + text + "\" host=" + host + " bytes=" + data.length);
        armNestedMain(2, new ArrayObject(
                new ByteArray(vm, data),
                new ByteArray(vm, host.getBytes(StandardCharsets.UTF_8))));
        return true;
    }

    /** 查询串按 key=value 片段排序后用 & 接回。单参数时和原序一样。 */
    private static String canonicalQuery(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        String[] parts = raw.split("&");
        java.util.Arrays.sort(parts);
        StringBuilder builder = new StringBuilder();
        for (String part : parts) {
            if (part.isEmpty()) {
                continue;
            }
            if (builder.length() > 0) {
                builder.append('&');
            }
            builder.append(part);
        }
        return builder.toString();
    }

    private static int movWide(boolean zero, int rd, int imm16, int hw) {
        return (zero ? 0xD2800000 : 0xF2800000) | (hw << 21) | ((imm16 & 0xffff) << 5) | rd;
    }

    private static int ldrXu(int rt, int rn, int byteOff) {
        return 0xF9400000 | ((byteOff / 8) << 10) | (rn << 5) | rt;
    }

    /** APK ShellBridge.main2 的 packed-switch，first key = 1。 */
    private DvmObject<?> shellMain2(int cmd, DvmObject<?> args) {
        System.out.println("ShellBridge.main2 cmd=" + cmd + " args=" + describe(args));
        switch (cmd) {
            case 1:
                return str(SDK);
            case 2:
                return str(PKG);
            case 3:
                return str(DATA_DIR);
            case 4:
                return str(PIC);
            case 5:
                return str(SEC);
            case 6:
                return str(APP_KEY);
            case 7:
                return str(String.valueOf(System.currentTimeMillis()));
            case 8:
                if (args instanceof ArrayObject) {
                    DvmObject<?>[] values = ((ArrayObject) args).getValue();
                    if (values.length > 0 && values[0] != null && values[0].getValue() instanceof String) {
                        System.out.println("main2 set DfpId=" + values[0].getValue());
                    }
                }
                return null;
            case 9:
                return context;
            case 10:
                return new ArrayObject(str("1.1.4"), str("1.1.8"), str("1.1.1"));
            default:
                System.out.println("main2 unhandled cmd=" + cmd);
                return null;
        }
    }

    @Override
    public DvmObject<?> callObjectMethodV(BaseVM vm, DvmObject<?> dvmObject, String signature, VaList vaList) {
        if (isIdStore(dvmObject)) {
            return idStoreObject(signature, vaList.getObjectArg(0));
        }
        if (isLoadClass(signature)) {
            return loadClass(vm, vaList.getObjectArg(0));
        }
        if (dvmObject != null && dvmObject.getValue() instanceof AppMeta) {
            DvmObject<?> bundle = bundleCall(dvmObject, signature, vaList.getObjectArg(0));
            if (bundle != NOT_HANDLED) {
                return bundle;
            }
        }
        if (dvmObject != null && dvmObject.getValue() instanceof File) {
            DvmObject<?> fileObj = fileObject(dvmObject, signature);
            if (fileObj != NOT_HANDLED) {
                return fileObj;
            }
        }
        if ("java/security/KeyFactory->generatePublic(Ljava/security/spec/KeySpec;)Ljava/security/PublicKey;".equals(signature)) {
            return generatePublic(dvmObject, vaList.getObjectArg(0));
        }
        if (isCandyCall(signature)) {
            return candyCall(dvmObject, vaList.getObjectArg(0));
        }
        DvmObject<?> hit = callMaterial(dvmObject, signature);
        if (hit != NOT_HANDLED) {
            return hit;
        }
        return super.callObjectMethodV(vm, dvmObject, signature, vaList);
    }

    @Override
    public DvmObject<?> callObjectMethod(BaseVM vm, DvmObject<?> dvmObject, String signature, VarArg varArg) {
        if (isIdStore(dvmObject)) {
            return idStoreObject(signature, varArg.getObjectArg(0));
        }
        if (isLoadClass(signature)) {
            return loadClass(vm, varArg.getObjectArg(0));
        }
        if (dvmObject != null && dvmObject.getValue() instanceof AppMeta) {
            DvmObject<?> bundle = bundleCall(dvmObject, signature, varArg.getObjectArg(0));
            if (bundle != NOT_HANDLED) {
                return bundle;
            }
        }
        if (dvmObject != null && dvmObject.getValue() instanceof File) {
            DvmObject<?> fileObj = fileObject(dvmObject, signature);
            if (fileObj != NOT_HANDLED) {
                return fileObj;
            }
        }
        if ("java/security/KeyFactory->generatePublic(Ljava/security/spec/KeySpec;)Ljava/security/PublicKey;".equals(signature)) {
            return generatePublic(dvmObject, varArg.getObjectArg(0));
        }
        if (isCandyCall(signature)) {
            return candyCall(dvmObject, varArg.getObjectArg(0));
        }
        DvmObject<?> hit = callMaterial(dvmObject, signature);
        if (hit != NOT_HANDLED) {
            return hit;
        }
        return super.callObjectMethod(vm, dvmObject, signature, varArg);
    }

    @Override
    public int callIntMethodV(BaseVM vm, DvmObject<?> dvmObject, String signature, VaList vaList) {
        if (isIdStore(dvmObject)) {
            // 没有记下的 xid 上报间隔时，getXidReportInterval 落到 30 分钟。
            int value = signature != null && signature.contains("getXidReportInterval(") ? 30 : 0;
            System.out.println("idStore int " + signature + " -> " + value);
            return value;
        }
        if (dvmObject != null && dvmObject.getValue() instanceof Material && signature.contains("getPort(")) {
            return ((Material) dvmObject.getValue()).uri.getPort();
        }
        if (dvmObject != null && dvmObject.getValue() instanceof URI && signature.contains("getPort(")) {
            return ((URI) dvmObject.getValue()).getPort();
        }
        return super.callIntMethodV(vm, dvmObject, signature, vaList);
    }

    @Override
    public boolean callBooleanMethodV(BaseVM vm, DvmObject<?> dvmObject, String signature, VaList vaList) {
        if (isIdStore(dvmObject)) {
            System.out.println("idStore boolean " + signature + " -> false");
            return false;
        }
        if (dvmObject != null && dvmObject.getValue() instanceof Material && signature.contains("isPost(")) {
            return "POST".equalsIgnoreCase(((Material) dvmObject.getValue()).method);
        }
        if ("java/security/Signature->verify([B)Z".equals(signature)) {
            return signatureVerify(dvmObject, vaList.getObjectArg(0));
        }
        Boolean file = fileBoolean(dvmObject, signature);
        if (file != null) {
            return file;
        }
        return super.callBooleanMethodV(vm, dvmObject, signature, vaList);
    }

    @Override
    public boolean callBooleanMethod(BaseVM vm, DvmObject<?> dvmObject, String signature, VarArg varArg) {
        Boolean file = fileBoolean(dvmObject, signature);
        if (file != null) {
            return file;
        }
        return super.callBooleanMethod(vm, dvmObject, signature, varArg);
    }

    @Override
    public void callVoidMethodV(BaseVM vm, DvmObject<?> dvmObject, String signature, VaList vaList) {
        if (isIdStore(dvmObject)) {
            System.out.println("idStore void " + signature);
            return;
        }
        if ("java/security/Signature->initVerify(Ljava/security/PublicKey;)V".equals(signature)) {
            try {
                Signature signatureObj = (Signature) dvmObject.getValue();
                PublicKey key = (PublicKey) vaList.getObjectArg(0).getValue();
                signatureObj.initVerify(key);
                System.out.println("Signature.initVerify");
            } catch (Exception e) {
                System.out.println("Signature.initVerify failed " + e);
            }
            return;
        }
        if ("java/security/Signature->update([B)V".equals(signature)) {
            try {
                Signature signatureObj = (Signature) dvmObject.getValue();
                ByteArray data = (ByteArray) vaList.getObjectArg(0);
                byte[] bytes = data == null ? new byte[0] : data.getValue();
                signatureObj.update(bytes);
                System.out.println("Signature.update " + bytes.length);
            } catch (Exception e) {
                System.out.println("Signature.update failed " + e);
            }
            return;
        }
        super.callVoidMethodV(vm, dvmObject, signature, vaList);
    }

    private DvmObject<?> signatureInstance(DvmObject<?> algorithm) {
        String name = algorithm instanceof StringObject ? ((StringObject) algorithm).getValue() : "SHA256withRSA";
        try {
            System.out.println("Signature.getInstance " + name);
            return vm.resolveClass("java/security/Signature").newObject(Signature.getInstance(name));
        } catch (Exception e) {
            System.out.println("Signature.getInstance failed " + e);
            return null;
        }
    }

    private boolean signatureVerify(DvmObject<?> signatureObj, DvmObject<?> dataObj) {
        try {
            Signature signature = (Signature) signatureObj.getValue();
            byte[] data = dataObj instanceof ByteArray ? ((ByteArray) dataObj).getValue() : new byte[0];
            boolean ok = signature.verify(data);
            System.out.println("Signature.verify " + ok + " sigBytes=" + data.length);
            return ok;
        } catch (Exception e) {
            System.out.println("Signature.verify failed " + e);
            return false;
        }
    }

    private Boolean fileBoolean(DvmObject<?> dvmObject, String signature) {
        if (dvmObject == null || !(dvmObject.getValue() instanceof File) || signature == null) {
            return null;
        }
        File file = (File) dvmObject.getValue();
        if (signature.endsWith("->exists()Z")) {
            boolean exists = file.exists();
            System.out.println("File.exists " + toGuest(file) + " -> " + exists);
            return exists;
        }
        if (signature.endsWith("->isDirectory()Z")) {
            return file.isDirectory();
        }
        if (signature.endsWith("->isFile()Z")) {
            return file.isFile();
        }
        if (signature.endsWith("->mkdirs()Z")) {
            boolean ok = file.mkdirs();
            System.out.println("File.mkdirs " + toGuest(file) + " -> " + ok);
            return ok;
        }
        if (signature.endsWith("->mkdir()Z")) {
            return file.mkdir();
        }
        if (signature.endsWith("->canRead()Z")) {
            boolean ok = file.canRead();
            System.out.println("File.canRead " + toGuest(file) + " -> " + ok);
            return ok;
        }
        if (signature.endsWith("->canWrite()Z")) {
            boolean ok = file.canWrite();
            System.out.println("File.canWrite " + toGuest(file) + " -> " + ok);
            return ok;
        }
        if (signature.endsWith("->canExecute()Z")) {
            return file.canExecute();
        }
        if (signature.endsWith("->delete()Z")) {
            return file.delete();
        }
        if (signature.endsWith("->isAbsolute()Z")) {
            return true;
        }
        return null;
    }

    @Override
    public long callLongMethodV(BaseVM vm, DvmObject<?> dvmObject, String signature, VaList vaList) {
        if (isIdStore(dvmObject)) {
            System.out.println("idStore long " + signature + " -> 0");
            return 0L;
        }
        if (dvmObject != null && dvmObject.getValue() instanceof File) {
            File file = (File) dvmObject.getValue();
            if (signature.endsWith("->length()J")) {
                return file.length();
            }
            if (signature.endsWith("->lastModified()J")) {
                return file.lastModified();
            }
        }
        return super.callLongMethodV(vm, dvmObject, signature, vaList);
    }

    private DvmObject<?> fileObject(DvmObject<?> dvmObject, String signature) {
        if (!(dvmObject.getValue() instanceof File) || signature == null) {
            return NOT_HANDLED;
        }
        File file = (File) dvmObject.getValue();
        if ("java/io/File->getAbsolutePath()Ljava/lang/String;".equals(signature)
                || "java/io/File->getPath()Ljava/lang/String;".equals(signature)
                || "java/io/File->getCanonicalPath()Ljava/lang/String;".equals(signature)) {
            return str(toGuest(file));
        }
        String guest = toGuest(file);
        int slash = guest.lastIndexOf('/');
        if ("java/io/File->getName()Ljava/lang/String;".equals(signature)) {
            return str(slash < 0 ? guest : guest.substring(slash + 1));
        }
        if ("java/io/File->getParent()Ljava/lang/String;".equals(signature)) {
            if (slash <= 0) {
                return str("/");
            }
            return str(guest.substring(0, slash));
        }
        if ("java/io/File->getParentFile()Ljava/io/File;".equals(signature)) {
            String parent = slash <= 0 ? "/" : guest.substring(0, slash);
            return dvmObject.getObjectType().newObject(guestToHost(parent));
        }
        return NOT_HANDLED;
    }

    @Override
    public DvmObject<?> getStaticObjectField(BaseVM vm, DvmClass dvmClass, String signature) {
        if (staticObjects.containsKey(signature)) {
            return staticObjects.get(signature);
        }
        if ("com/meituan/android/common/mtguard/MTGuard->sApplicationInfo:Landroid/content/pm/ApplicationInfo;".equals(signature)) {
            System.out.println("getStaticObjectField sApplicationInfo");
            return applicationInfo;
        }
        if ("com/meituan/android/common/mtguard/MTGuard->sSystemContext:Landroid/content/Context;".equals(signature)) {
            System.out.println("getStaticObjectField sSystemContext");
            return context;
        }
        if (signature.startsWith("com/meituan/android/common/mtguard/MTGuard->")
                && signature.endsWith(":Ljava/lang/String;")) {
            String name = signature.substring(signature.indexOf("->") + 2, signature.indexOf(':'));
            String value = mtString(name);
            System.out.println("getStaticObjectField MTGuard." + name + "=" + value);
            return value == null ? null : str(value);
        }
        return super.getStaticObjectField(vm, dvmClass, signature);
    }

    @Override
    public void setStaticObjectField(BaseVM vm, DvmClass dvmClass, String signature, DvmObject<?> value) {
        System.out.println("setStaticObjectField " + signature + " = " + describe(value));
        staticObjects.put(signature, value);
    }

    @Override
    public int getStaticIntField(BaseVM vm, DvmClass dvmClass, String signature) {
        if (staticInts.containsKey(signature)) {
            return staticInts.get(signature);
        }
        if (signature.startsWith("com/meituan/android/common/mtguard/")) {
            System.out.println("getStaticIntField " + signature + " -> 0");
            return 0;
        }
        return super.getStaticIntField(vm, dvmClass, signature);
    }

    @Override
    public void setStaticIntField(BaseVM vm, DvmClass dvmClass, String signature, int value) {
        System.out.println("setStaticIntField " + signature + " = " + value);
        staticInts.put(signature, value);
    }

    @Override
    public long getStaticLongField(BaseVM vm, DvmClass dvmClass, String signature) {
        if (staticLongs.containsKey(signature)) {
            return staticLongs.get(signature);
        }
        if (signature.endsWith("->sFirstLaunchTime:J")) {
            System.out.println("getStaticLongField sFirstLaunchTime=" + firstLaunchMillis);
            return firstLaunchMillis;
        }
        if (signature.startsWith("com/meituan/android/common/mtguard/")) {
            System.out.println("getStaticLongField " + signature + " -> 0");
            return 0L;
        }
        return super.getStaticLongField(vm, dvmClass, signature);
    }

    @Override
    public void setStaticLongField(BaseVM vm, DvmClass dvmClass, String signature, long value) {
        System.out.println("setStaticLongField " + signature + " = " + value);
        staticLongs.put(signature, value);
    }

    @Override
    public boolean getStaticBooleanField(BaseVM vm, DvmClass dvmClass, String signature) {
        if (staticBools.containsKey(signature)) {
            return staticBools.get(signature);
        }
        if (signature.startsWith("com/meituan/android/common/mtguard/")) {
            System.out.println("getStaticBooleanField " + signature + " -> false");
            return false;
        }
        return super.getStaticBooleanField(vm, dvmClass, signature);
    }

    @Override
    public void setStaticBooleanField(BaseVM vm, DvmClass dvmClass, String signature, boolean value) {
        System.out.println("setStaticBooleanField " + signature + " = " + value);
        staticBools.put(signature, value);
    }

    private static String mtString(String name) {
        if ("sPackageName".equals(name)) {
            return PKG;
        }
        if ("sAppKey".equals(name)) {
            return APP_KEY;
        }
        if ("sPic".equals(name)) {
            return PIC;
        }
        if ("sSec".equals(name)) {
            return SEC;
        }
        if ("dataDir".equals(name)) {
            return DATA_DIR;
        }
        if ("DfpId".equals(name)) {
            return "";
        }
        return "";
    }

    @Override
    public int getIntField(BaseVM vm, DvmObject<?> dvmObject, String signature) {
        if (isIdStore(dvmObject)) {
            System.out.println("idStore int field " + signature + " -> 0");
            return 0;
        }
        if (signature != null && signature.startsWith("android/content/pm/ApplicationInfo->")) {
            int value = 0;
            if (signature.endsWith("->flags:I")) {
                value = APP_FLAGS;
            } else if (signature.endsWith("->uid:I")) {
                value = 10245;
            } else if (signature.endsWith("->targetSdkVersion:I")) {
                value = 33;
            } else if (signature.endsWith("->minSdkVersion:I")) {
                value = 21;
            }
            System.out.println("ApplicationInfo int " + signature + " -> " + value);
            return value;
        }
        return super.getIntField(vm, dvmObject, signature);
    }

    @Override
    public long getLongField(BaseVM vm, DvmObject<?> dvmObject, String signature) {
        if (isIdStore(dvmObject)) {
            System.out.println("idStore long field " + signature + " -> 0");
            return 0L;
        }
        return super.getLongField(vm, dvmObject, signature);
    }

    @Override
    public boolean getBooleanField(BaseVM vm, DvmObject<?> dvmObject, String signature) {
        if ("android/content/pm/ApplicationInfo->enabled:Z".equals(signature)) {
            return true;
        }
        return super.getBooleanField(vm, dvmObject, signature);
    }

    @Override
    public DvmObject<?> getObjectField(BaseVM vm, DvmObject<?> dvmObject, String signature) {
        if (signature != null && signature.startsWith("android/content/pm/ApplicationInfo->")) {
            System.out.println("ApplicationInfo field " + signature);
            if (signature.endsWith("->metaData:Landroid/os/Bundle;")) {
                return metaBundle;
            }
            if (signature.endsWith("->sourceDir:Ljava/lang/String;")
                    || signature.endsWith("->publicSourceDir:Ljava/lang/String;")) {
                return str(SOURCE_DIR);
            }
            if (signature.endsWith("->dataDir:Ljava/lang/String;")) {
                return str(DATA_DIR);
            }
            if (signature.endsWith("->nativeLibraryDir:Ljava/lang/String;")) {
                return str(NATIVE_DIR);
            }
            if (signature.endsWith("->packageName:Ljava/lang/String;")
                    || signature.endsWith("->processName:Ljava/lang/String;")
                    || signature.endsWith("->name:Ljava/lang/String;")) {
                return str(PKG);
            }
            if (signature.endsWith(":Ljava/lang/String;")) {
                return str("");
            }
            if (signature.endsWith(":[Ljava/lang/String;")) {
                return new ArrayObject();
            }
            System.out.println("ApplicationInfo field unhandled " + signature);
            return null;
        }
        if (isIdStore(dvmObject)) {
            System.out.println("idStore field " + signature);
            if (signature != null && signature.endsWith("->handlers:Ljava/util/List;")) {
                return new ArrayListObject(vm, new java.util.ArrayList<DvmObject<?>>());
            }
            if (signature != null && signature.endsWith(":Ljava/lang/String;")) {
                return str("");
            }
            return null;
        }
        if (dvmObject != null && dvmObject.getValue() instanceof Material) {
            Material material = (Material) dvmObject.getValue();
            if (signature.endsWith("->httpMethod:Ljava/lang/String;")) {
                return str(material.method);
            }
            if (signature.endsWith("->headers:Ljava/util/Map;")) {
                return map(material.headers);
            }
        }
        return super.getObjectField(vm, dvmObject, signature);
    }

    private static final class NotHandled extends DvmObject<Object> {
        NotHandled() {
            super(null, null);
        }
    }

    private static final DvmObject<?> NOT_HANDLED = new NotHandled();

    private static boolean isCandyCall(String signature) {
        return signature != null
                && signature.startsWith("com/meituan/android/common/mtguard/wtscore/plugin/sign/core/czjazaupf->");
    }

    /** dex 里 gmtkby(String) 是 material.getClass().getMethod(name).invoke(material)。 */
    private DvmObject<?> candyCall(DvmObject<?> wrapper, DvmObject<?> nameObj) {
        String name = nameObj instanceof StringObject ? ((StringObject) nameObj).getValue() : String.valueOf(nameObj);
        Object value = wrapper == null ? null : wrapper.getValue();
        Material material = value instanceof Material ? (Material) value : null;
        System.out.println("candy." + name);
        if (material == null) {
            return null;
        }
        if ("getHttpMethod".equals(name)) {
            return str(material.method);
        }
        if ("getHost".equals(name)) {
            return str(nullToEmpty(material.uri.getHost()));
        }
        if ("getPath".equals(name)) {
            return str(nullToEmpty(material.uri.getRawPath()));
        }
        if ("getScheme".equals(name)) {
            return str(nullToEmpty(material.uri.getScheme()));
        }
        if ("getPort".equals(name)) {
            return DvmInteger.valueOf(vm, material.uri.getPort());
        }
        if ("getOriginalUri".equals(name) || "getFinalUri".equals(name) || "getUri".equals(name) || "toString".equals(name)) {
            return vm.resolveClass("java/net/URI").newObject(material.uri);
        }
        if ("getEncodedQuery".equals(name) || "getQuery".equals(name)) {
            String query = material.uri.getRawQuery();
            return query == null ? null : str(query);
        }
        if ("getOriginalHeaders".equals(name)) {
            return map(material.headers);
        }
        if ("getPostContent".equals(name) || "getBytes".equals(name)) {
            return new ByteArray(vm, material.body);
        }
        if ("getContentType".equals(name)) {
            return material.contentType == null ? null : str(material.contentType);
        }
        if ("getUserAgent".equals(name)) {
            return material.userAgent == null ? null : str(material.userAgent);
        }
        if ("isPost".equals(name)) {
            return DvmBoolean.valueOf(vm, "POST".equalsIgnoreCase(material.method));
        }
        System.out.println("candy unhandled " + name);
        return null;
    }

    private static boolean isLoadClass(String signature) {
        return signature != null
                && (signature.endsWith("->loadClass(Ljava/lang/String;)Ljava/lang/Class;")
                || signature.endsWith("->findClass(Ljava/lang/String;)Ljava/lang/Class;"));
    }

    private DvmObject<?> loadClass(BaseVM vm, StringObject name) {
        String value = name == null ? "" : name.getValue();
        System.out.println("ClassLoader.loadClass " + value);
        if (isHookFramework(value)) {
            vm.throwException(vm.resolveClass("java/lang/ClassNotFoundException").newObject(value));
            return null;
        }
        return vm.resolveClass(value.replace('.', '/'));
    }

    private DvmObject<?> bundleCall(DvmObject<?> dvmObject, String signature, DvmObject<?> keyObj) {
        if (dvmObject == null || !(dvmObject.getValue() instanceof AppMeta)) {
            return NOT_HANDLED;
        }
        if (signature == null || !(signature.contains("getString(") || signature.contains("->get("))) {
            System.out.println("Bundle unhandled " + signature);
            return NOT_HANDLED;
        }
        String key = keyObj instanceof StringObject ? ((StringObject) keyObj).getValue() : String.valueOf(keyObj);
        String value = ((AppMeta) dvmObject.getValue()).values.get(key);
        System.out.println("Bundle.getString " + key + " -> " + value);
        return value == null ? null : str(value);
    }

    private DvmObject<?> callMaterial(DvmObject<?> dvmObject, String signature) {
        if (dvmObject != null && dvmObject.getValue() instanceof Material) {
            Material material = (Material) dvmObject.getValue();
            if (signature.contains("getHttpMethod(")) {
                return str(material.method);
            }
            if (signature.contains("getOriginalUri(") || signature.contains("getFinalUri(")) {
                return vm.resolveClass("java/net/URI").newObject(material.uri);
            }
            if (signature.contains("getHost(")) {
                return str(material.uri.getHost());
            }
            if (signature.contains("getPath(")) {
                return str(nullToEmpty(material.uri.getRawPath()));
            }
            if (signature.contains("getScheme(")) {
                return str(material.uri.getScheme());
            }
            if (signature.contains("getOriginalHeaders(")) {
                return map(material.headers);
            }
            if (signature.contains("getPostContent(")) {
                return new ByteArray(vm, material.body);
            }
            if (signature.contains("getContentType(")) {
                return material.contentType == null ? null : str(material.contentType);
            }
            if (signature.contains("getUserAgent(")) {
                return material.userAgent == null ? null : str(material.userAgent);
            }
            if (signature.contains("isPost(")) {
                return DvmBoolean.valueOf(vm, "POST".equalsIgnoreCase(material.method));
            }
        }
        if (dvmObject != null && dvmObject.getValue() instanceof URI) {
            URI uri = (URI) dvmObject.getValue();
            if (signature.contains("toASCIIString(") || signature.contains("toString(")) {
                return str(uri.toASCIIString());
            }
            if (signature.contains("getHost(")) {
                return str(nullToEmpty(uri.getHost()));
            }
            if (signature.contains("getPath(") || signature.contains("getRawPath(")) {
                return str(nullToEmpty(uri.getRawPath()));
            }
            if (signature.contains("getScheme(")) {
                return str(nullToEmpty(uri.getScheme()));
            }
            if (signature.contains("getQuery(") || signature.contains("getRawQuery(")) {
                String query = uri.getRawQuery();
                return query == null ? null : str(query);
            }
            if (signature.contains("getAuthority(")) {
                return str(nullToEmpty(uri.getAuthority()));
            }
        }
        return NOT_HANDLED;
    }

    private DvmObject<?> map(Map<String, String> headers) {
        return vm.resolveClass("java/util/HashMap", vm.resolveClass("java/util/Map")).newObject(headers);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static String describe(DvmObject<?> obj) {
        if (obj == null) {
            return "null";
        }
        if (obj instanceof ArrayObject) {
            DvmObject<?>[] values = ((ArrayObject) obj).getValue();
            StringBuilder builder = new StringBuilder("Object[");
            builder.append(values.length).append("]{");
            for (int i = 0; i < values.length; i++) {
                if (i > 0) {
                    builder.append(", ");
                }
                builder.append(describe(values[i]));
            }
            return builder.append('}').toString();
        }
        if (obj instanceof ByteArray) {
            byte[] bytes = ((ByteArray) obj).getValue();
            String text = new String(bytes, StandardCharsets.UTF_8);
            boolean printable = true;
            for (byte b : bytes) {
                if (b < 9 || (b > 13 && b < 32)) {
                    printable = false;
                    break;
                }
            }
            return printable ? "bytes:\"" + text + "\"" : "bytes[" + bytes.length + "]";
        }
        Object value = obj.getValue();
        if (value instanceof Map) {
            return obj.getObjectType().getName() + value;
        }
        String type = obj.getObjectType() == null ? "?" : obj.getObjectType().getName();
        return type + ":" + value;
    }

    public void destroy() {
        try {
            emulator.close();
        } catch (Exception ignored) {
            // emulator close is best-effort after the call
        }
    }

    public static void main(String[] args) throws Exception {
        File root = new File("D:\\project\\美团\\12.66");
        File apk = new File(root, "com.sankuai.meituan-12.66.404.apk");
        String url = args.length > 0
                ? args[0]
                : "https://apimobile.meituan.com/group/v4/poi/search/1?q=test";
        String method = args.length > 1 ? args[1] : "GET";
        byte[] body = args.length > 2 ? args[2].getBytes(StandardCharsets.UTF_8) : new byte[0];

        MtGuardMain guard = new MtGuardMain(apk);
        try {
            guard.init();
            if (!guard.abort) {
                guard.sign(method, url, body, body.length == 0 ? null : "application/json",
                        "AiMeiTuan/" + PKG + " " + SDK);
            }
        } finally {
            guard.destroy();
        }
    }

    private static final class AppMeta {
        final Map<String, String> values;

        AppMeta(Map<String, String> values) {
            this.values = values;
        }
    }

    private static final class Material {
        final String method;
        final URI uri;
        final byte[] body;
        final String contentType;
        final String userAgent;
        final Map<String, String> headers;

        Material(String method, URI uri, byte[] body, String contentType, String userAgent, Map<String, String> headers) {
            this.method = method;
            this.uri = uri;
            this.body = body;
            this.contentType = contentType;
            this.userAgent = userAgent;
            this.headers = headers;
        }
    }
}
