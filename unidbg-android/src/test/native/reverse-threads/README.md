# 原生线程与异步回调测试样本

本目录的源文件用于验证真实 libc 共享库内部使用 `pthread_create` 创建工作线程的可运行性，以及多线程异步 JNI 回调的真实性。不依赖外部应用、运行库或原始算法样本，也不依赖逆向调试引擎。

## 样本

| 文件 | 用途 |
| --- | --- |
| `trace_threads.c` | 主入口经 `GetJavaVM` 取得 JavaVM；两个工作线程各自 `AttachCurrentThread` 获取环境、结束时 `DetachCurrentThread`，不共用主入口的环境指针。A 建局部引用、调用宿主 JNI、由宿主在本线程抛待定异常后持异常阻塞在相位字；B 建局部引用并把探针对象提升为合法全局引用、调用宿主 JNI、在 A 持异常阻塞时检查自己的帧（确定性交错点）、登记异步通知并以 `sched_yield` 延迟退出。主入口 futex 阻塞等待回调唤醒，释放相位字后经 `pthread_join` 收取两个退出值（线程退出按 CLONE_CHILD_CLEARTID 清零线程号字并唤醒 join 等待者），在主线程验证全局引用存活后 `DeleteGlobalRef` 释放，返回确定结果 |

另有 `trace_threads_futex_run` 入口：两个工作线程等待同一门禁字（原子报到 + 主任务有界让出等待），主任务连续三次计数唤醒（val=1/1/1），验证同址多等待者时"至多唤醒 val 位、无可唤醒者不唤醒任何人"，与线程退出 `clear_tid` 唤醒共用同一计数逻辑。`trace_threads_run` 的 `mode=1` 为挂起暂停模式：工作线程持有非空帧阻塞，供挂起/恢复等效验证使用（外部确认唤醒字后 `resume()` 恢复原线程，不重跑主入口）。

关键观察点（导出符号 `trace_thread_state`、`trace_thread_wake` 等）：

| 槽位 | 含义 |
| --- | --- |
| 0 / 1 | 主入口计数、回调执行计数（每轮各一次） |
| 2 / 3 | 工作线程 A、B 的宿主 JNI 调用次数（每轮各两次） |
| 4 / 5 | A、B 的确定结果贡献 |
| 6 / 7 | `pthread_join` 收到的 A、B 退出值 |
| 8 | B 的 `sched_yield` 完成次数（保证 join 真正阻塞过） |
| 9 / 10 | A、B 的局部引用句柄（线程退出后均须清理） |
| 11–14 | A 的异常可见性（持异常阻塞前后、清除后）与 B 在交错点的检查（须 0） |
| 15 | B 创建的全局引用句柄（即探针对象） |
| 16 | 主线程上下文的 ExceptionCheck（应为 0，异常不串线程） |
| 17 / 18 | 主线程验证全局引用存活的调用结果、DeleteGlobalRef 已执行标记 |
| 19 / 20 | 回调实际收到的参数（须与本轮种子和标记一致） |
| 21–25 | futex 计数入口：三次唤醒计数（1/1/0）与两个工作线程的唤醒记录 |

## 构建

在仓库根目录使用 PowerShell（命令行工具）运行：

```powershell
./unidbg-android/src/test/native/reverse-threads/build.ps1
```

默认使用本机 `D:\AndroidSDK\ndk\27.0.12077973` 下的 Android NDK（安卓原生开发工具包），其它位置通过 `-Ndk` 参数指定。生成两种架构（armeabi-v7a、arm64-v8a）的共享库，保存在 `unidbg-android/src/test/resources/reverse-threads` 对应子目录；编译临时文件保存在仓库根的 `target/reverse-threads-temp`，不改写开发工具安装目录。共享库只链接 `libc.so`，由内置 `AndroidResolver(23)` 解析（`/system/lib{,64}/` 路径回退到 SDK lib 目录）；aarch64 使用 `-mno-outline-atomics`，避免 `-nostdlib` 下引用 libatomic 符号。

## 运行

仍在仓库根目录执行：

```powershell
./mvnw.cmd -o -pl unidbg-android -am `
  '-Dmaven.test.skip=false' '-DskipTests=false' '-DfailIfNoTests=false' `
  '-Dmaven.javadoc.skip=true' '-Dtest=NativePthreadJniTest' test
```

测试覆盖两种架构下的协作调度与时间片抢占：工作线程全部由库内 `pthread_create` 创建并自行 Attach/Detach（宿主不直接构造线程任务），回调只执行一次且参数与轮次一致、主入口每轮只执行一次、重复三轮运行、调度任务清零、有界超时排空；验证局部引用随线程退出清理、全局引用由主线程验证后释放不逐轮泄漏、异常不串线程、工作线程宿主异常按严格模式上报且失败任务的帧被清理、同址多等待者计数唤醒不越数，以及非空线程帧在挂起/外部确认/`resume()` 恢复后异常与引用状态完整收敛且不重跑主入口。相关回归：`JniCallbackTaskTest`、`ThreadSignalDemoTest`、`NetworkCallbackDemoTest`、`FiniteWaitTimeoutTest`、`JniSvcLookupTest`。