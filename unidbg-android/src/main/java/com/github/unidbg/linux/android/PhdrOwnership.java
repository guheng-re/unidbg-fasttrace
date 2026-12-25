package com.github.unidbg.linux.android;

import com.github.unidbg.Emulator;
import com.github.unidbg.memory.MemoryBlock;

import java.util.List;
import java.util.Objects;

/** 模块枚举帧的调用归属配对：32/64 位共享。frames 与 owners 同序压栈，后回调按当前调用归属严格匹配取帧。 */
final class PhdrOwnership {

    private PhdrOwnership() { }

    /** 当前调用归属：有调度任务时取任务编号；无调度任务（如原生直调）为 null。 */
    static Integer ownerOf(Emulator<?> emulator) {
        Object task = emulator.get(com.github.unidbg.thread.Task.TASK_KEY);
        return task instanceof com.github.unidbg.thread.Task ? ((com.github.unidbg.thread.Task) task).getId() : null;
    }

    /** 从栈顶向下取最近的同归属帧并移出栈，调用方负责释放帧块。
     * null 归属只匹配 null（无调度上下文），归属不符不取用他人的帧；无匹配时给出明确诊断异常。 */
    static MemoryBlock takeOwnedFrame(Emulator<?> emulator, List<MemoryBlock> frames, List<Integer> owners) {
        Integer owner = ownerOf(emulator);
        for (int i = frames.size() - 1; i >= 0; i--) {
            if (Objects.equals(owners.get(i), owner)) {
                MemoryBlock block = frames.remove(i);
                owners.remove(i);
                return block;
            }
        }
        throw new IllegalStateException("phdr.owner: 请求归属=" + owner + " 无匹配帧，现存归属=" + owners);
    }
}
