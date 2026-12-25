# 安卓异步本地回调与线程调度（本目标实际操作）

适用于本仓库 32 位和 64 位安卓模拟器的多线程调度与异步回调。所有示例与测试只使用自建来宾指令和本地服务函数，不加载外部应用，不发起真实网络请求。本文描述的是本目标当前实际具备的行为；逆向调试、时间回退与录音后端等模块不在本目标范围内。

## 何时使用

宿主正在处理 JNI（本地方法接口）或 SVC（服务调用）时，模拟器仍在执行原任务。此时不能同步调用另一个本地入口，也不能递归运行调度器。若原任务需要等待该事件，应在登记处排队，由调度器在原任务让出执行权后调用。等原函数返回才投递，无法唤醒已经结束的那次等待。

## 接入

初始化时启用线程调度。严格执行可选，建议在排查异常时开启。

```java
emulator.getSyscallHandler().setEnableThreadDispatcher(true);
emulator.setStrictExecution(true);
```

## 登记回调

在宿主侧向同一个模拟器提交已注册或已导出的本地方法，随后正常返回。类名和签名需要对应实际测试库。

```java
DvmClass callbacks = vm.resolveClass("test/Callbacks");
DvmObject<?> event = vm.resolveClass("test/Event").newObject("ready");
int callbackTid = callbacks.postStaticJniMethod(emulator,
        "event(ILjava/lang/Object;Ljava/lang/Object;)V", 42, event, null);
```

实例方法使用 `receiver.postJniMethod(emulator, "handle(IJ)V", 1, 100L)`。

两种投递时机都支持：

- 直接入队：调度尚未开始时登记，任务进入排队列表，下一次 `eFunc`、`resume()` 或 `runThreads` 在轮次边界将其并入调度。
- 挂起后投递：主任务已挂起（`eFunc` 返回 `null`）后登记，随后用 `resume()` 或 `runThreads` 推进；回调在原任务让出执行权之后执行。

两个入口都返回任务编号，不是执行结果。每次登记生成一个任务；不去重，不自动重试。登记操作不执行应用层 Java 字节码，只是把本地方法（或测试登记的服务函数）排入调度队列；它也不是真实网络回调，唤醒动作（如 `FUTEX_WAKE`）由回调自身或宿主完成。

参数与签名限制：

- 只支持无返回值（`V`）的本地方法签名；整数描述符是 `I`，后面不能额外写分号。
- 参数支持布尔、字符、整数、长整数、对象、数组引用和空引用；浮点标量暂不支持，登记时报错。
- 对象优先传入同一虚拟机的 `DvmObject`；单个空参数写成 `(Object) null`。参数数组按次复制，对象本身不是深复制。
- 回调使用独立的栈、线程描述、TLS（线程本地存储）、局部引用帧和待处理异常；共享来宾内存和全局引用。它不是完整的系统线程运行库。

## 不要重入、不要重复主调用

- 模拟执行中（`emulator.isRunning()`）只能登记异步回调，不能启动新的主入口或再次进入调度。
- 存在挂起主任务时，`runMainForResult`/`eFunc` 主入口与类型化同步入口都会被拒绝，并给出含 `resume()` 指引的诊断；登记回调不受影响。
- 继续执行要用 `resume()`，不要再次调用原入口来模拟“继续”。

## 等待和继续

1. 原任务登记回调，执行到等待或主动让出的位置，调度器保存任务上下文。
2. 回调执行实际的唤醒操作。例如对同一地址执行 `FUTEX_WAKE`（快速用户态锁唤醒）。只写入内存或从回调返回，不会自动唤醒等待者。
3. 已唤醒的原任务恢复寄存器，从等待点之后继续。
4. 如果当前没有可运行任务，`eFunc` 可能返回 `null`，表示尚未取得返回值，不是整数零。外部事件就绪后调用 `resume()` 取回主任务结果；仍在挂起时 `resume()` 同样返回 `null`，可再次恢复。
5. 若主任务先完成，回调可能仍有收尾指令。只在模拟器空闲时用下面的方式推进。该方法调度所有就绪任务，不能用来取得主任务返回值。

```java
ThreadDispatcher dispatcher = emulator.getThreadDispatcher();
if (dispatcher.findTask(callbackTid) != null) {
    dispatcher.runThreads(100, java.util.concurrent.TimeUnit.MILLISECONDS);
}
```

`runThreads`（限时推进线程）在正常结束、耗尽调度时间或抛出异常时还原调用者的寄存器、栈位置。已经产生的内存修改和已保存的任务进度保留。时限在调度轮次间检查，不能抢占一直不让出的本地代码，也不会自动推进固定虚拟时钟。

`resume()` 保留原有 `Number` 语义：返回主任务结果或 `null`（仍挂起）。对象返回的类型化同步入口挂起后，可用公有的 `resumeJniCallObject` / `resumeStaticJniCallObject` 恢复：正常完成时先取出对象、再在 `finally` 中清理局部引用；仍在挂起时返回 `null`，可再次调用。恢复前校验实例归属：传入的模拟器必须属于本虚拟机（`vm.getEmulator()` 一致），且确有挂起的主任务，否则给出指明该用哪个恢复方法的诊断，不推进错误的实例、不清理错误的帧。非对象返回的类型化入口挂起后，帧引用的清理由主任务销毁时登记的清理动作自动完成，调用者不需要触碰包私有的 `deleteLocalRefs`。裸 `eFunc` 主入口手动管理的局部引用不被自动清理，仍由调用者显式处理。

## 同宿主线程

在模拟器的宿主执行线程登记和推进调度；不要从另一个宿主线程并发操作模拟器。该接口不是定时器，也不会创建宿主线程。所有任务都等待时，调度按各等待者的期限休眠（有限等待按剩余时长停到期限），不会忙转。

## 故障判读

- 方法签名、参数或线程调度配置错误会在入队前报错。
- 异步任务始终向宿主传播未处理的执行异常（回调任务按严格失败处理，与全局严格开关无关）；退出时若存在未清除的虚拟机异常也会报错。失败入口无论严格与否都移出调度并清理，不会残留重跑；原等待者不会被伪造的成功事件唤醒。
- 类型化同步调用抛出失败时按真实任务状态处理：主任务仍挂起（错误来自其新投递的异步回调等其它任务）时保留引用——整数/void 入口把清理挂接到主任务完成销毁时，对象返回入口不提前登记销毁清理（恢复方法在读到对象之后才清理）；主任务自身失败（已移出调度）才立即清理当前帧。对象恢复中主任务自身抛异常时清理并原样抛出；错误来自其它任务且父任务仍挂起时保留引用供下次恢复。
- `setStrictExecution(true)` 使普通任务也向宿主抛出未处理的运行异常。默认关闭以兼容原有调用。来宾可处理的信号、正常让出和进程退出沿用原语义。
- 任务编号只能用于检查任务是否仍在队列。排查时应同时记录入口次数、实际唤醒数量、正常返回点和输出值，不能仅凭输出缓冲区初始值为零判定调用成功。

## 测试命令

在仓库根目录执行，使用 JDK 21，确保已设置 `JAVA_HOME`。以下命令离线构建并运行回调、多线程与信号相关测试（`-am` 必需）：

```powershell
$env:JAVA_HOME = "C:/Program Files/Java/jdk-21.0.10"
.\mvnw.cmd -o -pl unidbg-android -am "-Dmaven.test.skip=false" "-DskipTests=false" "-DfailIfNoTests=false" "-Dmaven.javadoc.skip=true" "-Dtest=JniCallbackTaskTest,NetworkCallbackDemoTest,NativePthreadJniTest,FiniteWaitTimeoutTest,SynchronousEntryTest,ThreadSignalDemoTest,RtSigTimedWaitTest,Unicorn2EngineStressTest" test
```

完整示例见 [异步回调测试](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/JniCallbackTaskTest.java)、[网络回调演示](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/NetworkCallbackDemoTest.java)、[同步入口语义](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/SynchronousEntryTest.java)、[信号等待](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/ThreadSignalDemoTest.java) 与 [引擎压力回归](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/Unicorn2EngineStressTest.java)。

[网络回调演示](../unidbg-android/src/test/java/com/github/unidbg/linux/android/dvm/NetworkCallbackDemoTest.java) 的第二个场景演示了在服务里入队：请求服务在登记时即提交回调，主入口的 5 秒有限等待在期限前就被回调唤醒，无需等到原调用超时；同一宿主线程上的有限等待场景优先采用这种方式。它仍然不是真实网络回调。

## 运行库与三个配套 jar

运行本套测试需要重新构建并一起使用三个配套 jar（均为 `0.9.10-SNAPSHOT`）：

| jar | 构建后路径 | 内容 |
| --- | --- | --- |
| `unidbg-api` | `unidbg-api/target/unidbg-api-0.9.10-SNAPSHOT.jar` | 模拟器 API、调度器、信号与任务基础 |
| `unidbg-unicorn2` | `backend/unicorn2/target/unidbg-unicorn2-0.9.10-SNAPSHOT.jar` | Unicorn2 后端与各平台原生库（含 `natives/windows_64/unicorn.dll`） |
| `unidbg-android` | `unidbg-android/target/unidbg-android-0.9.10-SNAPSHOT.jar` | 安卓加载器、JNI、文件与系统调用实现 |

**Windows 执行库已变更，不得混用旧 native。** 本目标的 Windows 64 位执行库取自只读参考源仓库的同名相对路径 `backend/unicorn2/src/main/resources/natives/windows_64/unicorn.dll`，未做修改或重编：

- 新库：2,203,136 字节，SHA256 `0aa2823be2d5fc95979d52fcce99fa4db1b12510fe1c0775f57b1032adb4fa44`。
- 被替换的旧库：4,898,346 字节，SHA256 `55c38bb782fc6e6e394bf0c69bf642ef9bc832b592359fb45d446b6f218b38dc`。
- 平台：仅 Windows x64；Linux（x64/arm64）与 macOS（x64/arm64）的原生库未变动。
- 已验证范围：在上述 Windows x64 环境（JDK 21，Unicorn2 后端）上，ARM32 与 ARM64 的异步回调、多线程调度、信号投递、故障判读与引擎反复创建销毁的压力回归全部通过。Windows 的 `uc_close` 曾在 39-bit 来宾映射后故障（对应下面的 0001 补丁）；本目标的 `Unicorn2Backend.destroy` 明确调用 `unicorn.closeAll()` → `closeAll(true)` → `nativeDestroy`，并不跳过销毁（`Unicorn.java` 中过时的注释已更正，执行语义未变）。

随仓库保留的引擎补丁文本（按原始字节自只读源仓库 `backend/unicorn2/src/main/native/patches/` 复制，保留原名，未提交、未被 gitignore 忽略；本轮未执行补丁、未重编 DLL）：

- `backend/unicorn2/src/main/native/patches/0001-win32-qht-overflow-bucket.patch`（4,870 字节，SHA256 `d22a19a79b0aa66ca26c308c05829f02452933908f74891ee40c82eb69e1c907`）：修复 Windows 上 QEMU 散列表溢出桶用 `VirtualAlloc`/`VirtualFree` 分配释放导致的越界踩踏，`uc_emu_start` 遍历 `qht_bucket.next` 时的原生崩溃；改为保留加提交分配并对齐分配/释放。
- `backend/unicorn2/src/main/native/patches/0002-precise-data-fault.patch`（2,451 字节，SHA256 `32e1fdb9ef83db39ab42c53344f6182ea029e6f11d520698a4ef84982408a37f`）：未安装逐指令监听时，在未映射/无权限的读写回调前按宿主返回地址与翻译块映射恢复来宾指令位置；未处理的写错误立即退出当前翻译块。正常读写不增加逐指令监听。
- 来源说明：源仓库 README 指明两份补丁针对 `zhkl0228/unicorn` 的 `unicorn2` 分支基线 `548eda4`，源仓库构建脚本（如 `build-windows-msvc.ps1`）逐个应用补丁后重新合并静态库。因此仅凭这两份补丁并不能保证原样重建当前 DLL；补丁文本在此只作来源追溯，不作为重建输入承诺。

外部工程应重新构建三个 jar 并确认实际加载的是本次修改后的运行库；旧的合并依赖包（uber jar）不会自动更新，混用旧 native 会出现难以定位的引擎行为差异。
