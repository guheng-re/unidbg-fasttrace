package com.github.unidbg.linux.android.dvm;

/** 可执行 JNI 的来宾线程任务：声明该线程独占的局部引用帧。
 * 普通工作线程与异步回调任务都实现该接口，使局部引用和待定异常与主线程的 callerFrame 隔离，
 * 并在线程任务销毁时统一清理。 */
public interface JniThreadTask {

    /** 该线程任务拥有的局部引用帧；仅在该任务执行期间可见。 */
    BaseVM.LocalFrame jniFrame();
}
