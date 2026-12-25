package com.didi.gsui_9_1_21;

import capstone.api.Instruction;
import com.github.unidbg.AndroidEmulator;
import com.github.unidbg.Emulator;
import com.github.unidbg.Module;
import com.github.unidbg.Symbol;
import com.github.unidbg.arm.HookStatus;
import com.github.unidbg.arm.backend.Unicorn2Factory;
import com.github.unidbg.arm.context.RegisterContext;
import com.github.unidbg.debugger.BreakPointCallback;
import com.github.unidbg.file.FileResult;
import com.github.unidbg.file.IOResolver;
import com.github.unidbg.file.linux.AndroidFileIO;
import com.github.unidbg.hook.ReplaceCallback;
import com.github.unidbg.hook.hookzz.Dobby;
import com.github.unidbg.linux.android.AndroidEmulatorBuilder;
import com.github.unidbg.linux.android.AndroidResolver;
import com.github.unidbg.linux.android.dvm.*;
import com.github.unidbg.linux.android.dvm.array.ArrayObject;
import com.github.unidbg.linux.android.dvm.array.ByteArray;
import com.github.unidbg.linux.android.dvm.wrapper.DvmLong;
import com.github.unidbg.linux.file.DirectoryFileIO;
import com.github.unidbg.linux.file.SimpleFileIO;
import com.github.unidbg.memory.Memory;
import com.github.unidbg.pointer.UnidbgPointer;
import unicorn.Arm64Const;

import java.io.File;
import java.io.IOException;

public class MainActivity extends AbstractJni implements IOResolver<AndroidFileIO> {
    private final AndroidEmulator emulator; //android模拟器a
    private final VM vm;//vm虚拟机
    private final Module module;
    private final Memory memory;
    private final DalvikModule dm;
    private boolean readline = false;

    //将该类封装起来，以后直接套用模板
    public MainActivity(String apkFilePath, String soFilePath, String apkProcessname) throws IOException {
        // 创建模拟器实例,进程名建议依照实际进程名填写，可以规避针对进程名的校验
        emulator = AndroidEmulatorBuilder.for64Bit().addBackendFactory(new Unicorn2Factory(true)).setProcessName(apkProcessname).setEnvironmentConfig("example/trace-env.example.json").build();
        memory = emulator.getMemory();
        memory.setLibraryResolver(new AndroidResolver(23));
        vm = emulator.createDalvikVM(new File(apkFilePath));
        vm.setVerbose(true); // 打印日志，会在调用初始化JNI_onload打印一些信息，默认：false
        // 加载目标SO
        dm = vm.loadLibrary(new File(soFilePath), true); // 加载so到虚拟内存，第二个参数：是否需要初始化
        //获取本SO模块的句柄
        module = dm.getModule();
        vm.setJni(this); //设置Jni，防止报错
        //创建完后，需要调用JNI_onload函数
        dm.callJNI_OnLoad(emulator); // 调用JNI OnLoad，进行动态注册某些函数。如果都是静态注册，那就不用调用这个函数
        emulator.getSyscallHandler().addIOResolver(this);
    }

    @Override
    public boolean callStaticBooleanMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg){
        switch (signature){
            case "com/didi/security/wireless/SecurityLib->ApolloGetToggle(Landroid/content/Context;Ljava/lang/String;Z)Z":
                return false;
            case "com/didi/security/wireless/StatUtils->isNetworkAvailable(Landroid/content/Context;)Z":
                return true;
        }
        return super.callStaticBooleanMethod(vm, dvmClass, signature, varArg);
    }

    @Override
    public int callIntMethod(BaseVM vm, DvmObject<?> dvmObject, String signature, VarArg varArg){
        switch (signature){
            case "java/util/List->size()I":
                return 0;
            case "java/net/HttpURLConnection->getResponseCode()I":
                return 200;
        }
        return super.callIntMethod(vm, dvmObject, signature, varArg);
    }

    @Override
    public long callStaticLongMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg){
        switch (signature){
            case "java/lang/System->currentTimeMillis()J":
                return 1111;
            case "android/os/SystemClock->elapsedRealtimeNanos()J":
                return 2222;
        }
        return super.callStaticLongMethod(vm, dvmClass, signature, varArg);
    }

    @Override
    public int getIntField(BaseVM vm, DvmObject<?> dvmObject, String signature){
        switch (signature){
            case "android/util/DisplayMetrics->widthPixels:I":
                return 1080;
            case "android/util/DisplayMetrics->heightPixels:I":
                return 1920;
        }
        return super.getIntField(vm, dvmObject, signature);
    }

    @Override
    public void callVoidMethod(BaseVM vm, DvmObject<?> dvmObject, String signature, VarArg varArg){
        switch (signature){
            case "java/net/HttpURLConnection->setRequestMethod(Ljava/lang/String;)V":
            case "java/net/HttpURLConnection->setConnectTimeout(I)V":
            case "java/net/HttpURLConnection->setReadTimeout(I)V":
            case "java/net/HttpURLConnection->setRequestProperty(Ljava/lang/String;Ljava/lang/String;)V":
            case "java/net/HttpURLConnection->setDoOutput(Z)V":
            case "java/io/OutputStream->write([B)V":
            case "java/io/OutputStream->close()V":
            case "java/net/HttpURLConnection->connect()V":
            case "java/io/InputStream->close()V":
            case "java/io/BufferedReader->close()V":
            case "java/net/HttpURLConnection->disconnect()V":
            case "android/view/Display->getRealMetrics(Landroid/util/DisplayMetrics;)V":
                return;
        }
        throw new UnsupportedOperationException(signature);
    }

    @Override
    public DvmObject<?> callObjectMethod(BaseVM vm, DvmObject<?> dvmObject, String signature, VarArg varArg){
        switch (signature){
            case "android/content/Context->getSharedPreferences(Ljava/lang/String;I)Landroid/content/SharedPreferences;":
                if(varArg.getObjectArg(0).toString().equals("\".sys_config1\"")) return null;
                return vm.resolveClass("android/content/SharedPreferences").newObject(varArg.getObjectArg(0));
            case "android/content/SharedPreferences->getString(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;":
                if(varArg.getObjectArg(0).toString().equals("\"user_conf\""))return new StringObject(vm, "user_conf");
                if(varArg.getObjectArg(0).toString().equals("\"wsg_conf\""))return new StringObject(vm, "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");
                return new StringObject(vm, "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");
            case "android/content/Context->getPackageCodePath()Ljava/lang/String;":
                return new StringObject(vm, "/data/app/com.sdu.didi.gsui-mGlj-PzyfIpeLiDCnY-Qcw==/base.apk");
            case "android/content/Context->getClassLoader()Ljava/lang/ClassLoader;":
                return vm.resolveClass("java/lang/ClassLoader").newObject(null);
            case "java/lang/ClassLoader->loadClass(Ljava/lang/String;)Ljava/lang/Class;":
                return vm.resolveClass(String.valueOf(varArg.getObjectArg(0)).replace("\"", ""));
            case "java/io/File->getCanonicalPath()Ljava/lang/String;":
                return new StringObject(vm, "/storage/emulated/0");
            case "java/net/URL->openConnection(Ljava/net/Proxy;)Ljava/net/URLConnection;":
                return vm.resolveClass("java/net/HttpURLConnection").newObject(null);
            case "android/content/Context->getSystemService(Ljava/lang/String;)Ljava/lang/Object;":
                if(String.valueOf(varArg.getObjectArg(0)).equals("\"window\""))
                    return vm.resolveClass("android.view.WindowManager").newObject(null);
                if(String.valueOf(varArg.getObjectArg(0)).equals("\"sensor\""))
                    return vm.resolveClass("android.hardware.SensorManager").newObject(null);
                if(String.valueOf(varArg.getObjectArg(0)).equals("\"phone\""))
                    return vm.resolveClass("android.telephony.TelephonyManager").newObject(null);
                return vm.resolveClass(String.valueOf(varArg.getObjectArg(0))).newObject(null);
            case "java/util/Locale->getLanguage()Ljava/lang/String;":
                return new StringObject(vm, "zh");
            case "java/util/Locale->getCountry()Ljava/lang/String;":
                return new StringObject(vm, "CH");
            case "android/hardware/SensorManager->getSensorList(I)Ljava/util/List;":
                return vm.resolveClass("java/util/List").newObject(null);
            case "android/content/Context->getFilesDir()Ljava/io/File;":
                return vm.resolveClass("java/io/File").newObject(null);
            case "android/telephony/TelephonyManager->getNetworkOperator()Ljava/lang/String;":
                return new StringObject(vm, "getNetworkOperator");
            case "android/telephony/TelephonyManager->getCellLocation()Landroid/telephony/CellLocation;":
                return vm.resolveClass("android/telephony/CellLocation").newObject(null);
            case "android/content/Context->getContentResolver()Landroid/content/ContentResolver;":
                return vm.resolveClass("android/content/ContentResolver").newObject(null);
            case "java/net/HttpURLConnection->getOutputStream()Ljava/io/OutputStream;":
                return vm.resolveClass("java/io/OutputStream").newObject(null);
            case "java/lang/String->getBytes()[B":
                String arg = (String) dvmObject.getValue();
                byte[] result = arg.getBytes();
                return new ByteArray(vm, result);
            case "java/net/HttpURLConnection->getInputStream()Ljava/io/InputStream;":
                return vm.resolveClass("java/io/InputStream").newObject(null);
            case "java/io/BufferedReader->readLine()Ljava/lang/String;":
                if(!this.readline){
                    this.readline = true;
                    return new StringObject(vm, "{\"apiCode\":200,\"apiMsg\":\"OK\",\"data\":{\"code\":100000,\"message\":\"success\"}}");
                }
                return null;
            case "android/view/WindowManager->getDefaultDisplay()Landroid/view/Display;":
                return vm.resolveClass("android/view/Display").newObject(null);
            case "java/lang/Throwable->getStackTrace()[Ljava/lang/StackTraceElement;":
//                return vm.resolveClass("java/lang/StackTraceElement").newObject(null);
                return new ArrayObject();
            case "java/util/UUID->toString()Ljava/lang/String;":
                return new StringObject(vm, "UUID");
        }
        return super.callObjectMethod(vm, dvmObject, signature, varArg);
    }


    @Override
    public int callStaticIntMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg) {
        switch (signature){
            case "com/didi/security/wireless/SecurityLib->getUserMode()I":
                return 1;
            case "android/provider/Settings$System->getInt(Landroid/content/ContentResolver;Ljava/lang/String;)I":
                return 9;
            case "java/util/Objects->hash([Ljava/lang/Object;)I":
                return 1000;
        }
        return super.callStaticIntMethod(vm, dvmClass, signature, varArg);
    }

    @Override
    public DvmObject<?> getObjectField(BaseVM vm, DvmObject<?> dvmObject, String signature){
        switch (signature){
            case "android/content/pm/ApplicationInfo->dataDir:Ljava/lang/String;":
                return new StringObject(vm, "/data/data/com.sdu.didi.gsui");
        }
        return super.getObjectField(vm, dvmObject, signature);
    }

    @Override
    public DvmObject<?> callStaticObjectMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg){
        switch (signature){
            case "com/didi/security/wireless/SecurityLib->getFeature(I)Ljava/lang/Object;":
                int arg0 = varArg.getIntArg(0);
                switch (arg0){
                    case 0x2002:
                        return new StringObject(vm, "XIAOMI");
                    case 0x2003:
                        return new StringObject(vm, "Android");
                    case 0x2004:
                        return new StringObject(vm, "10");
                    case 0x2005:
                        return new StringObject(vm, "com.sdu.didi.gsui");
                    case 0x2006:
                        return new StringObject(vm, "9.1.21");
                    case 0x2007:
                        return new StringObject(vm, "1209012101");
                    case 0x2016:
                        return new StringObject(vm, "64F4F22F9A0E0D2C651C854F5C69C219");
                }
                return new StringObject(vm, "getFeature("+arg0+")");
            case "com/didi/security/wireless/SecurityLib->safetyApolloGet(Landroid/content/Context;Ljava/lang/String;)Ljava/lang/String;":
                if(varArg.getObjectArg(1).toString().equals("\"wsg_time_wsgenv\""))return new StringObject(vm, "{\"allow\":0}");
                return new StringObject(vm, "{\"allow\":0}");
            case "com/didi/security/wireless/DAQUtils->getUserId()Ljava/lang/String;":
                return new StringObject(vm, "getUserId");
            case "android/os/Environment->getExternalStorageDirectory()Ljava/io/File;":
                return vm.resolveClass("java/io/File").newObject(null);
            case "java/util/Locale->getDefault()Ljava/util/Locale;":
                return vm.resolveClass("java/util/Locale").newObject(null);
            case "com/didi/security/utils/AppUtils->getMDProperty(JJLjava/lang/String;)Ljava/lang/String;":
                return new StringObject(vm, "AppUtils.getMDProperty");
            case "com/didi/security/wireless/SecurityLib->getOaid()Ljava/lang/String;":
                return new StringObject(vm, "getOaid");
            case "com/didi/security/utils/AppUtils->getIPv6Address()Ljava/lang/String;":
                return new StringObject(vm, "ipv6Address");
            case "java/lang/System->getProperty(Ljava/lang/String;)Ljava/lang/String;":
                if(varArg.getObjectArg(0).toString().equals("\"http.proxyHost\""))return null;
                if(varArg.getObjectArg(0).toString().equals("\"http.proxyPort\""))return new StringObject(vm, "7897");
                return new StringObject(vm, "System.getProperty");
            case "com/didi/security/utils/AppUtils->checkGraphicsInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "checkGraphicsInfo");
            case "com/didi/security/utils/AppUtils->phoneBaseInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "phoneBaseInfo");
            case "com/didi/security/utils/AppUtils->getBaseVersionInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "getBaseVersionInfo");
            case "com/didi/security/utils/AppUtils->getBaseInfoFromGetProp(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "getBaseInfoFromGetProp");
            case "com/didi/security/wireless/SecurityManager->dd04DoSign(Ljava/lang/String;Ljava/lang/String;)Ljava/lang/String;":
                return new StringObject(vm, "dd04-dd04DoSign");
            case "com/didi/security/utils/o->a()Ljava/lang/Long;":
                return DvmLong.valueOf(vm, 33);
            case "com/didi/security/utils/AppUtils->getAndroidId(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "1a7b820d153beadb");
            case "android/os/ServiceManager->getService(Ljava/lang/String;)Landroid/os/IBinder;":
                return vm.resolveClass("android/os/IBinder").newObject(null);
            case "com/didi/security/wireless/SecurityLib->getSeed(Landroid/content/Context;)Ljava/lang/String;":
                return null;
            case "java/util/UUID->randomUUID()Ljava/util/UUID;":
                return vm.resolveClass("java/util/UUID").newObject(null);
            case "com/didi/security/utils/AppUtils->calculate(Ljava/lang/String;)Ljava/lang/String;":
                return new StringObject(vm, "12345678");
            case "com/didi/security/utils/AppUtils->checkLogcat(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "checkLogcat");
            case "android/provider/Settings$Global->getString(Landroid/content/ContentResolver;Ljava/lang/String;)Ljava/lang/String;":
                return new StringObject(vm, "Settings$Global");
            case "com/didi/security/wireless/SecurityLib->isAccessibilityEnabled(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "0");
            case "com/didi/security/utils/AppUtils->checkEnvInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "0");
            case "com/didi/security/utils/AppUtils->GetWifisInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "");
            case "com/didi/security/utils/AppUtils->getSimInfo(Landroid/content/Context;)Ljava/lang/String;":
                return new StringObject(vm, "exist sim");
        }
        return super.callStaticObjectMethod(vm, dvmClass, signature, varArg);
    }

    @Override
    public long getLongField(BaseVM vm, DvmObject<?> dvmObject, String signature) {
        switch (signature){
            case "android/content/pm/PackageInfo->firstInstallTime:J":
                return 1764143933L;
            case "android/content/pm/PackageInfo->lastUpdateTime:J":
                return 1764143934L;
        }
        return super.getLongField(vm, dvmObject, signature);
    }

    @Override
    public DvmObject<?> getStaticObjectField(BaseVM vm, DvmClass dvmClass, String signature){
        switch (signature){
            case "java/net/Proxy->NO_PROXY:Ljava/net/Proxy;":
                return vm.resolveClass("java/net/Proxy").newObject(null);
        }
        return super.getStaticObjectField(vm, dvmClass, signature);
    }

    @Override
    public DvmObject<?> newObject(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg){
        switch (signature){
            case "java/net/URL-><init>(Ljava/lang/String;)V":
                return vm.resolveClass("java/net/URL").newObject(varArg.getObjectArg(0));
            case "java/lang/Throwable-><init>()V":
                return vm.resolveClass("java/lang/Throwable").newObject(null);
            case "java/io/InputStreamReader-><init>(Ljava/io/InputStream;)V":
                return vm.resolveClass("java/io/InputStreamReader").newObject(null);
            case "java/io/BufferedReader-><init>(Ljava/io/Reader;)V":
                return vm.resolveClass("java.io.BufferedReader").newObject(null);
            case "android/util/DisplayMetrics-><init>()V":
                return vm.resolveClass("android/util/DisplayMetrics").newObject(null);
        }
        return super.newObject(vm, dvmClass, signature, varArg);
    }

    @Override
    public void callStaticVoidMethod(BaseVM vm, DvmClass dvmClass, String signature, VarArg varArg){
        switch (signature){
            case "com/didi/security/wireless/SecurityLib->setSeed(Landroid/content/Context;Ljava/lang/String;)V":
                return;
        }
        throw new UnsupportedOperationException(signature);
    }

    private void use(){
        // ================= dd06 第3段算法溯源插桩 =================
        // 1) base64 编码调用点：dump 输入（扰动后的数据）与参数
        for (final long off : new long[]{0x1CA068L, 0x1CA918L}) {
            emulator.attach().addBreakPoint(module, off, (emu, address) -> {
                try {
                    long in = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X3);
                    int len = emu.getContext().getIntByReg(Arm64Const.UC_ARM64_REG_X4);
                    long scratch = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X2);
                    long x0 = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X0);
                    long x1 = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X1);
                    int mode = emu.getContext().getIntByReg(Arm64Const.UC_ARM64_REG_X5);
                    System.out.printf("[B64CALL] pc=%#x x0=%#x x1=%#x mode=%d in=%#x len=%d scratch=%#x%n",
                            address, x0, x1, mode, in, len, scratch);
                    if (len > 0 && len < (1 << 20)) {
                        byte[] d = emu.getMemory().pointer(in).getByteArray(0, len);
                        System.out.printf("[B64IN] len=%d %s%n", len, toHex(d));
                    }
                } catch (Throwable t) {
                    System.out.println("[B64CALL] 读失败 " + t);
                }
                return true;
            });
        }
        // 2) base64 返回点：dump 输出串
        for (final long off : new long[]{0x1CA06CL, 0x1CA91CL}) {
            emulator.attach().addBreakPoint(module, off, (emu, address) -> {
                try {
                    long scratch = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X2);
                    long x0 = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X0);
                    System.out.printf("[B64OUT] pc=%#x ret=%#x%n", address, x0);
                    if (x0 != 0) {
                        System.out.printf("[B64OUT] x0=%s%n", clip(emu.getMemory().pointer(x0).getString(0)));
                    }
                    if (scratch != 0) {
                        System.out.printf("[B64OUT] scratch=%s%n", clip(emu.getMemory().pointer(scratch).getString(0)));
                    }
                } catch (Throwable t) {
                    System.out.println("[B64OUT] 读失败 " + t);
                }
                return true;
            });
        }
        // 3) 扰动函数 sub_1A3EB8 入口：dump 它的输入（明文）
        emulator.attach().addBreakPoint(module, 0x1A3EB8L, (emu, address) -> {
            try {
                long obj = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X0);
                long data = emu.getMemory().pointer(obj).getLong(0x10);
                int len = emu.getMemory().pointer(obj).getInt(0x18);
                System.out.printf("[SCR] obj=%#x data=%#x len=%d%n", obj, data, len);
                if (len > 0 && len < (1 << 20)) {
                    byte[] d = emu.getMemory().pointer(data).getByteArray(0, len);
                    System.out.printf("[SCRIN] len=%d %s%n", len, toHex(d));
                }
            } catch (Throwable t) {
                System.out.println("[SCR] 读失败 " + t);
            }
            return true;
        });
        // 4) sub_1BF14C 返回点：dump 4 字节 key
        for (final long off : new long[]{0x1A45B4L, 0x1A463CL, 0x1A4D04L}) {
            emulator.attach().addBreakPoint(module, off, (emu, address) -> {
                try {
                    long v = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X0);
                    System.out.printf("[KEY] pc=%#x x0=%#x bytes=%s%n", address, v,
                            toHex(emu.getMemory().pointer(v).getByteArray(0, 4)));
                } catch (Throwable t) {
                    System.out.println("[KEY] 读失败 " + t);
                }
                return true;
            });
        }
        // 5) 最终串：JNI NewStringUTF 调用点
        emulator.attach().addBreakPoint(module, 0x48F14L, (emu, address) -> {
            try {
                long s = emu.getContext().getLongByReg(Arm64Const.UC_ARM64_REG_X1);
                System.out.printf("[FINAL] %s%n", clip(emu.getMemory().pointer(s).getString(0)));
            } catch (Throwable t) {
                System.out.println("[FINAL] 读失败 " + t);
            }
            return true;
        });
        // 6) 扰动用的全局表
        try {
            byte[] tbl = emulator.getMemory().pointer(module.base + 0x34ECE8L).getByteArray(0, 16);
            System.out.printf("[TABLE] %s%n", toHex(tbl));
        } catch (Throwable t) {
            System.out.println("[TABLE] 读失败 " + t);
        }
    }

    private static String clip(String s) {
        if (s == null) {
            return "<null>";
        }
        return s.length() > 1200 ? s.substring(0, 1200) + "...(共" + s.length() + ")" : s;
    }

    private static String toHex(byte[] data) {
        StringBuilder sb = new StringBuilder(data.length * 3);
        for (byte b : data) {
            sb.append(String.format("%02x", b & 0xff));
        }
        return sb.toString();
    }

    public String callAll(){
        use();
        DvmObject<?> context = vm.resolveClass("android.content.Context").newObject(null);
        DvmObject<?> object = vm.resolveClass("com.didi.security.wireless.SecurityLib").newObject(null);
        object.callJniMethodObject(emulator, "nativeInitCommon(Landroid/content/Context;)I", context);
        object.callJniMethodObject(emulator, "nativeInitSign(Landroid/content/Context;)I", context);
        object.callJniMethodObject(emulator, "nativeInitWsg(Landroid/content/Context;)I", context);
        StringObject nativeUpdate_arg0 = new StringObject(vm, "0");
        object.callJniMethodObject(emulator, "nativeUpdate(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", nativeUpdate_arg0, null, null, null);
        StringObject nativeUpdate2_arg3 = new StringObject(vm, "01M0NmcXpKsVTI7qq/BW9/yz7VmU3E+39pMnsjIBJx4ub6g8sKAzKcJZNxIShH14E4sP1AWmyRb4G3P8vFkUsbM2oWgfJ2iqVqKxH7RBfVSGelIRj1NbiiTnDP5WO4nmUI2rTbPlW0YzjPcKP+pp1K8o/8WjYXkJoJiLXGkyfobK9&&UGau3YxxfzE5HdSyTrtBxH8IjSykP/a20zix3DMmmo/");
        object.callJniMethodObject(emulator, "nativeUpdate2(Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)V", null, null, null, nativeUpdate2_arg3);
        object.callJniMethodObject(emulator, "nativeCollect(Ljava/lang/String;)Ljava/lang/String;", new StringObject(vm, "msggate.xiaojukeji.com/server/idcollector/p_cidcollector"));

        // 目标调用 nativeSig 内联：生成契约要求入口方法最后一个 JNI 调用保存返回值并返回
        DvmObject<?> sigResult = object.callJniMethodObject(emulator, "nativeSig(Landroid/content/Context;JLjava/lang/String;[B)Ljava/lang/String;", context, 1764744977012L, null, new ByteArray(vm, new byte[]{54,51,54,49,54,101,54,51,54,53,54,99,51,100,54,53,51,49,51,55,51,51,51,48,54,51,51,55,54,50,51,52,51,57,54,53,51,57,51,56,51,56,54,52,51,51,54,54,51,50,51,48,51,56,54,52,51,51,51,57,51,55,51,57,54,51,54,52,54,52,51,55,54,51,54,52,51,53,50,54,54,49,55,48,55,48,53,102,55,52,55,57,55,48,54,53,51,100,51,50,50,54,54,102,55,51,51,100,51,49,51,48,50,54,54,52,54,52,54,54,55,48,51,100,51,51,51,49,51,48,54,53,54,54,54,51,51,56,54,50,54,54,54,53,51,56,51,56,54,51,51,55,51,55,54,51,51,56,51,49,51,50,54,49,51,51,54,54,54,49,51,49,51,50,51,54,51,49,54,53,54,51,54,53,54,53,54,53,50,54,55,51,55,53,55,53,54,57,54,52,51,100,50,54,54,51,54,56,54,49,54,101,54,101,54,53,54,99,51,100,51,49,51,48,51,48,51,48,51,48,51,54,51,54,51,50,50,54,54,51,55,48,55,53,51,100,50,54,54,49,55,48,55,48,55,54,54,53,55,50,55,51,54,57,54,102,54,101,51,100,51,57,50,101,51,49,50,101,51,50,51,49,50,54,55,53,55,53,54,57,54,52,51,100,50,54,55,54,54,51,54,102,54,52,54,53,51,100,51,49,51,50,51,48,51,57,51,48,51,49,51,50,51,49,51,48,51,49,50,54,55,48,54,99,54,49,55,52,54,54,54,102,55,50,54,100,51,100,51,49,50,54,55,48,55,53,55,51,54,56,53,102,54,53,54,101,54,49,54,50,54,99,54,53,54,52,51,100,51,49,50,54,54,52,54,49,55,52,54,49,55,52,55,57,55,48,54,53,51,100,51,49,50,54,54,100,54,49,55,48,55,52,55,57,55,48,54,53,51,100,55,51,54,102,55,51,54,102,50,54,54,100,54,102,54,52,54,53,54,99,51,100,52,49,52,102,53,51,53,48,50,98,54,102,54,101,50,98,54,100,55,51,54,100,51,56,51,57,51,57,51,54,50,54,55,52,54,57,54,100,54,53,51,100,51,49,51,55,51,54,51,52,51,55,51,52,51,52,51,57,51,55,51,55,51,52,51,53,51,50,50,54,54,99,54,49,54,101,54,55,51,100,55,97,54,56,50,100,52,51,52,101,50,54,54,101,54,53,55,52,55,55,54,102,55,50,54,98,53,52,55,57,55,48,54,53,51,100,53,55,52,57,52,54,52,57,50,54,54,50,55,50,54,49,54,101,54,52,51,100,52,49,54,101,54,52,55,50,54,102,54,57,54,52}));
        String sigText = String.valueOf(sigResult == null ? null : sigResult.getValue());
        System.out.println(sigText.replace("\"", ""));
        return sigText;
    }

    public static void main(String[] args) throws IOException {
        // 1、需要调用的so文件所在路径
        String soFilePath = "D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\libdidiwsg.so";
        // 2、APK的路径
        String apkFilePath="D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\com.sdu.didi.gsui-9.1.21.apk";
        // 3、apk进程名
        String apkProcessname="com.sdu.didi.gsui";
        MainActivity myapp=new MainActivity(apkFilePath,soFilePath,apkProcessname);
        myapp.callAll();
    }

    @Override
    public FileResult<AndroidFileIO> resolve(Emulator<AndroidFileIO> emulator, String pathname, int oflags) {
        long LR = emulator.getBackend().reg_read(Arm64Const.UC_ARM64_REG_LR).longValue();
        System.out.printf("[open]:%s, LR=0x%x\n", pathname, LR);
        emulator.getUnwinder().unwind();
        if(pathname.equals("/data/app/com.sdu.didi.gsui-mGlj-PzyfIpeLiDCnY-Qcw==/base.apk")){
            File apk = new File("D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\com.sdu.didi.gsui-9.1.21.apk");
//            File apk = new File("D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\didi_9.1.21patch.apk");
            return FileResult.<AndroidFileIO>success(new SimpleFileIO(oflags, apk, pathname));
        }
        if(pathname.equals("/proc")){
            File proc = new File("D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\proc");
            return FileResult.<AndroidFileIO>success(new DirectoryFileIO(oflags, pathname, proc));
        }
        if(pathname.equals("proc/self/maps")){
//            File maps = new File("D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\proc\\5\\6587maps.log");
            File maps = new File("D:\\unidbg\\unidbg-0.9.8\\unidbg-android\\src\\test\\java\\com\\didi\\gsui_9_1_21\\proc\\1\\didimaps.log");
            return FileResult.<AndroidFileIO>success(new SimpleFileIO(oflags, maps, pathname));
        }
        return null;
    }

    private void debugger(long offset){
        emulator.attach().addBreakPoint(module, offset, (emulator, address) -> {
            return false;
        });
    }

    private void debugger(long offset, int reg, long value){
        emulator.attach().addBreakPoint(module, offset, (emulator, address) -> {
            long reg_value = emulator.getContext().getLongByReg(reg);
            if (reg_value == value) return false;
            return true;
        });
    }
}