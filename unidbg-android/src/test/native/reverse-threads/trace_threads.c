/* 线程样本库：库内用真实 libc pthread_create 创建工作线程；工作线程经入口 GetJavaVM 得到的
 * JavaVM 自行 AttachCurrentThread/DetachCurrentThread 获取环境，不复用主入口的环境指针。
 * 工作线程交错调用 JNI，并由宿主 JNI 实现登记一个异步通知（JniCallbackTask 只入队，不在服务内重入）。
 * 原等待任务通过 futex 唤醒和 pthread_join 收到确定结果。只依赖 libc（pthread、syscall），
 * 不使用外部运行时或真实应用。 */
#include <jni.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <sys/syscall.h>
#include <unistd.h>

/* 内核 futex 常量，ABI 稳定；与调度器的 FUTEX_WAIT(0)/FUTEX_WAKE(1) 处理一致。 */
#define TRACE_FUTEX_WAIT 0
#define TRACE_FUTEX_WAKE 1

/* 工作线程 B 的让出次数：确保主任务进入 pthread_join 时 B 仍存活，join 真正阻塞并依赖退出唤醒返回。 */
#define TRACE_YIELDS 8

/* 触发宿主侧异常的探针种子；失败清理测试专用。 */
#define TRACE_FAIL_SEED (-777)

/* 主线程验证调用种子；宿主 verify 实现返回种子加五。 */
#define TRACE_VERIFY_SEED 999

/* 共享观察区，测试直接读取；计数槽位跨多轮运行累加。 */
__attribute__((visibility("default"))) volatile uint64_t trace_thread_state[28];
/* 原等待任务的唤醒字（32 位，供 futex 使用）；唤醒方必须先置字非零再唤醒。 */
__attribute__((visibility("default"))) volatile uint32_t trace_thread_wake;
/* 确定性交错点：工作线程 A 持有待定异常时阻塞在此字，主任务被回调唤醒后释放。 */
__attribute__((visibility("default"))) volatile uint32_t trace_thread_phase;
/* futex 计数回归：两个工作线程共用的等待字；值不变，按单次等待语义区分唤醒。 */
__attribute__((visibility("default"))) volatile uint32_t trace_thread_gate;
/* futex 计数回归：已到门禁的工作线程数；主任务等到二后才发起计数唤醒，避免唤醒空。 */
__attribute__((visibility("default"))) volatile uint32_t trace_thread_armed;

static JavaVM *trace_java_vm;
static jobject trace_shared;
static jobject trace_probe_object;
static volatile jobject trace_probe_global; /* 工作线程 B 创建的探针全局引用，主线程验证后释放。 */
static jmethodID trace_get_id;
static jmethodID trace_probe;
static jmethodID trace_notify;
static jmethodID trace_verify;
static int trace_a_seed;
static int trace_b_seed;
static int trace_mode; /* 0=正常；1=挂起暂停：工作线程阻塞在相位字，不登记异步通知，由宿主外部确认后 resume 恢复。 */

static long trace_futex(volatile uint32_t *addr, int op, int val) {
    return syscall(SYS_futex, (long) (uintptr_t) addr, (long) op, (long) val, 0L);
}

/* 工作线程经 AttachCurrentThread 获取自己的环境；失败返回 NULL。 */
static JNIEnv *trace_attach(void) {
    JNIEnv *env = NULL;
    if (trace_java_vm == NULL || (*trace_java_vm)->AttachCurrentThread(trace_java_vm, &env, NULL) != 0) {
        return NULL;
    }
    return env;
}

static void trace_detach(void) {
    if (trace_java_vm != NULL) { (*trace_java_vm)->DetachCurrentThread(trace_java_vm); }
}

/* 阻塞等待字变非零；唤醒方必须先置字再唤醒，非 EAGAIN 错误直接返回失败码。 */
static int trace_wait_word(volatile uint32_t *addr) {
    while (*addr == 0) {
        long ret = trace_futex(addr, TRACE_FUTEX_WAIT, 0);
        if (ret != 0 && *addr == 0) { return (int) (-1000 - ret); }
    }
    return 0;
}

/* 门禁字单次等待：唤醒不改字值，futex 返回 0 即被唤醒；EAGAIN 且字未变按失败处理。 */
static int trace_wait_gate(void) {
    long ret = trace_futex(&trace_thread_gate, TRACE_FUTEX_WAIT, 0);
    if (ret == 0) { return 0; }
    return trace_thread_gate != 0 ? 0 : (int) (-1000 - ret);
}

/* 工作线程 A：持有待定异常后阻塞在相位字，与工作线程 B 形成确定性交错点。 */
static void *trace_worker_a(void *arg) {
    (void) arg;
    JNIEnv *env = trace_attach();
    if (env == NULL) { return (void *) (uintptr_t) -1; }
    /* 局部引用建在当前工作线程帧内，线程结束时应随线程清理。 */
    jstring local = (*env)->NewStringUTF(env, "reverse-thread-a");
    trace_thread_state[9] = (uint64_t) (uintptr_t) local;
    /* 宿主 JNI 调用：宿主实现记录调用线程并返回确定值。 */
    trace_thread_state[2]++;
    jint got = (*env)->CallIntMethod(env, trace_shared, trace_get_id, (jint) trace_a_seed);
    trace_thread_state[4] = (uint64_t) (got * 3 + 1);
    /* 宿主在本线程抛出待定异常；A 检查后持异常阻塞，主任务被回调唤醒后释放。 */
    trace_thread_state[2]++;
    (*env)->CallIntMethod(env, trace_shared, trace_probe, (jint) trace_a_seed);
    trace_thread_state[12] = (*env)->ExceptionCheck(env) ? 1 : 0;
    int waited = trace_wait_word(&trace_thread_phase);
    if (waited == 0) {
        /* 释放后异常仍须可见：挂起/恢复不得浅层丢失线程帧。 */
        trace_thread_state[11] = (uint64_t) (uintptr_t) (*env)->ExceptionOccurred(env);
        (*env)->ExceptionClear(env);
        trace_thread_state[13] = (*env)->ExceptionCheck(env) ? 1 : 0;
    }
    trace_detach();
    return (void *) (uintptr_t) trace_a_seed;
}

/* 工作线程 B：探针对象提升为合法全局引用；正常模式登记异步通知后让出延迟退出。 */
static void *trace_worker_b(void *arg) {
    (void) arg;
    JNIEnv *env = trace_attach();
    if (env == NULL) { return (void *) (uintptr_t) -1; }
    jstring local = (*env)->NewStringUTF(env, "reverse-thread-b");
    trace_thread_state[10] = (uint64_t) (uintptr_t) local;
    /* 合法全局引用：不随线程结束释放，由主线程验证存活后 DeleteGlobalRef。 */
    trace_probe_global = (*env)->NewGlobalRef(env, trace_probe_object);
    trace_thread_state[15] = (uint64_t) (uintptr_t) trace_probe_global;
    trace_thread_state[3]++;
    jint got = (*env)->CallIntMethod(env, trace_shared, trace_get_id, (jint) trace_b_seed);
    trace_thread_state[5] = (uint64_t) (got * 5 + 2);
    /* 确定性交错：A 已持异常阻塞，B 检查自己的帧，必须为 0。 */
    trace_thread_state[14] = (*env)->ExceptionCheck(env) ? 1 : 0;
    if (trace_mode == 0) {
        /* 登记异步通知：参数携带本轮种子，回调侧核对一致。 */
        trace_thread_state[3]++;
        (*env)->CallVoidMethod(env, trace_shared, trace_notify, (jint) trace_b_seed, (jint) 17);
        /* 延迟退出：每次让出交还调度权，主任务可在此之间进入 join 阻塞。 */
        int yielded = 0;
        while (yielded < TRACE_YIELDS) {
            if (sched_yield() != 0) { break; }
            yielded++;
        }
        trace_thread_state[8] = (uint64_t) yielded;
    } else {
        trace_wait_word(&trace_thread_phase);
    }
    trace_detach();
    return (void *) (uintptr_t) trace_b_seed;
}

/* 主入口：两个真实 pthread 工作线程 + futex 等待 + pthread_join 收取确定结果。 */
__attribute__((visibility("default")))
jint trace_threads_run(JNIEnv *env, jobject shared, jobject probe, jclass clazz,
                       jint a_seed, jint b_seed, jint mode) {
    trace_shared = shared;
    trace_probe_object = probe;
    trace_a_seed = a_seed;
    trace_b_seed = b_seed;
    trace_mode = mode;
    trace_java_vm = NULL;
    trace_probe_global = NULL;
    if ((*env)->GetJavaVM(env, &trace_java_vm) != 0 || trace_java_vm == NULL) { return -902; }
    trace_thread_state[0]++;                 /* 主入口计数：每轮一次。 */
    trace_thread_wake = 0;                   /* 重置本轮唤醒字。 */
    trace_thread_phase = 0;                  /* 重置本轮相位字。 */
    trace_get_id = (*env)->GetMethodID(env, clazz, "getId", "(I)I");
    trace_probe = (*env)->GetMethodID(env, clazz, "probe", "(I)I");
    trace_notify = (*env)->GetMethodID(env, clazz, "notify", "(II)V");
    trace_verify = (*env)->GetMethodID(env, clazz, "verify", "(I)I");
    if (trace_get_id == 0 || trace_probe == 0 || trace_notify == 0 || trace_verify == 0) { return -901; }
    pthread_t a, b;
    int failed = 0;
    if (pthread_create(&a, NULL, trace_worker_a, NULL) != 0) { failed = 1; }
    if (pthread_create(&b, NULL, trace_worker_b, NULL) != 0) { failed = 2; }
    if (failed != 0) { return -900 - failed; }
    /* 原等待任务：阻塞直到异步回调唤醒（暂停模式由宿主置字唤醒）。 */
    int waited = trace_wait_word(&trace_thread_wake);
    if (waited != 0) { return waited; }
    /* 主线程上下文不得看到工作线程的待定异常。 */
    trace_thread_state[16] = (*env)->ExceptionCheck(env) ? 1 : 0;
    /* 释放持有异常的工作线程 A；至多唤醒两位，正常模式只有 A 在相位字上等待。 */
    trace_thread_phase = 1;
    trace_futex(&trace_thread_phase, TRACE_FUTEX_WAKE, 2);
    void *value_a = NULL;
    void *value_b = NULL;
    int joined_a = pthread_join(a, &value_a);
    int joined_b = pthread_join(b, &value_b);
    if (joined_a != 0 || joined_b != 0) { return -800 - joined_a; }
    trace_thread_state[6] = (uint64_t) (uintptr_t) value_a;   /* join 收到的 A 退出值。 */
    trace_thread_state[7] = (uint64_t) (uintptr_t) value_b;   /* join 收到的 B 退出值。 */
    /* 主线程验证 B 的全局引用在线程退出后仍存活，随后释放，避免每轮泄漏。 */
    if (trace_probe_global == NULL) { return -850; }
    trace_thread_state[17] = (uint64_t) (*env)->CallIntMethod(env, trace_probe_global, trace_verify, TRACE_VERIFY_SEED);
    (*env)->DeleteGlobalRef(env, trace_probe_global);
    trace_thread_state[18] = 1;    /* 释放已执行（DeleteGlobalRef 无返回值）。 */
    /* 确定结果：两个工作线程贡献加回调确认位。 */
    return (jint) (trace_thread_state[4] + trace_thread_state[5] + 1000);
}

/* 异步回调体（登记为宿主本地回调）：只执行一次，核对参数并唤醒原等待任务。 */
__attribute__((visibility("default")))
void trace_threads_notify(JNIEnv *env, jobject receiver, jint value, jint marker) {
    (void) env;
    (void) receiver;
    trace_thread_state[1]++;                       /* 回调只执行一次。 */
    trace_thread_state[19] = (uint64_t) value;     /* 回调参数须与本轮种子一致。 */
    trace_thread_state[20] = (uint64_t) marker;    /* 回调参数标记须为 17。 */
    trace_thread_wake = 1;                         /* 先置字再唤醒原等待任务。 */
    trace_futex(&trace_thread_wake, TRACE_FUTEX_WAKE, 1);
}

/* futex 计数回归工作线程：两个线程等待同一门禁字，报到后被计数唤醒并记录。
 * 报到用原子加；主任务以有界让出等待报到，确定性调度下让出会推进工作线程真正阻塞。 */
static void *trace_futex_worker(void *arg) {
    uintptr_t which = (uintptr_t) arg; /* 0=A，1=B。 */
    JNIEnv *env = trace_attach();
    if (env == NULL) { return (void *) which; }
    __atomic_fetch_add(&trace_thread_armed, 1, __ATOMIC_SEQ_CST);
    int waited = trace_wait_gate();
    if (which == 0) { trace_thread_state[24] = waited == 0 ? 1 : (uint64_t) (uintptr_t) waited; }
    else { trace_thread_state[25] = waited == 0 ? 1 : (uint64_t) (uintptr_t) waited; }
    trace_detach();
    return (void *) which;
}

/* futex 计数回归入口：验证同址多等待者时计数唤醒“至多 val、零个不唤醒”。 */
__attribute__((visibility("default")))
jint trace_threads_futex_run(JNIEnv *env, jobject shared, jclass clazz, jint seed) {
    (void) shared;
    (void) seed;
    (void) clazz;
    trace_java_vm = NULL;
    if ((*env)->GetJavaVM(env, &trace_java_vm) != 0 || trace_java_vm == NULL) { return -902; }
    trace_thread_state[0]++;
    trace_thread_gate = 0;
    trace_thread_armed = 0;
    pthread_t a, b;
    if (pthread_create(&a, NULL, trace_futex_worker, (void *) (uintptr_t) 0) != 0) { return -900; }
    if (pthread_create(&b, NULL, trace_futex_worker, (void *) (uintptr_t) 1) != 0) { return -901; }
    /* 有界让出等待两个工作线程报到：确定性调度下每次让出都会推进工作线程阻塞到门禁字，
     * 不靠碰运气；超过上限仍未报到则按失败返回，不死循环。 */
    int armed_rounds = 0;
    while (trace_thread_armed < 2 && armed_rounds < 64) {
        if (sched_yield() != 0) { break; }
        armed_rounds++;
    }
    if (trace_thread_armed < 2) { return -950; }
    long w1 = trace_futex(&trace_thread_gate, TRACE_FUTEX_WAKE, 1);
    trace_thread_state[21] = (uint64_t) w1;   /* 应为 1：同址只唤醒一位。 */
    long w2 = trace_futex(&trace_thread_gate, TRACE_FUTEX_WAKE, 1);
    trace_thread_state[22] = (uint64_t) w2;   /* 应为 1：唤醒另一位。 */
    long w3 = trace_futex(&trace_thread_gate, TRACE_FUTEX_WAKE, 1);
    trace_thread_state[23] = (uint64_t) w3;   /* 应为 0：没有可唤醒等待者，不唤醒任何人。 */
    void *value_a = NULL;
    void *value_b = NULL;
    int joined_a = pthread_join(a, &value_a);
    int joined_b = pthread_join(b, &value_b);
    if (joined_a != 0 || joined_b != 0) { return -800 - joined_a; }
    return (jint) (w1 * 100 + w2 * 10 + w3);
}