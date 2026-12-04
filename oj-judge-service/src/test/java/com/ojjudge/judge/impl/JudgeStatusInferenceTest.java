package com.ojjudge.judge.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 「137 到底是超时还是内存超限」的判定测试。
 *
 * <h3>为什么单独测这个</h3>
 * <p>SIGKILL(137) 只说明「被强杀」，<b>不说明原因</b>：
 * <ul>
 *   <li>看门狗到点杀 → 超时，用户该去优化算法复杂度</li>
 *   <li>内存耗尽被内核杀 → 内存超限，用户该去减小数据结构</li>
 * </ul>
 * 这两种结论给用户的指引完全不同。判错的话，用户会朝着错误方向改代码很久。
 *
 * <p>老实现只看耗时（{@code elapsed < perCase * 0.9} 就当 OOM）。实测抓到过
 * 死循环在 <b>246ms</b> 就被 SIGKILL 的情况，于是被判成"内存超限" ——
 * 而用户写的就是个死循环。这个测试把判据钉死。
 */
class JudgeStatusInferenceTest {

    // ---------------------------------------------------------------- OOM 证据

    @Test
    @DisplayName("Python 的 MemoryError 是内存超限")
    void pythonMemoryErrorIsOom() {
        assertThat(DockerCodeSandbox.looksLikeOom("Traceback...\nMemoryError"))
                .isTrue();
    }

    @Test
    @DisplayName("真 OOM 时 stderr 常常是空的 —— 所以不能只靠 stderr 判断")
    void emptyStderrDoesNotRuleOutOom() {
        // 内核直接 SIGKILL，进程来不及输出。这是真实 OOM 的常见形态。
        // 所以 lookLikeOom 返回 false 时，还必须看内存峰值（见下）
        assertThat(DockerCodeSandbox.looksLikeOom("")).isFalse();
    }

    @Test
    @DisplayName("内存接近容器上限 → 判定为 OOM（实测真 OOM 是 244MB/256MB）")
    void memoryNearCeilingIsOom() {
        long limit = 256L * 1024 * 1024;
        // 239MB / 256MB
        assertThat(DockerCodeSandbox.nearMemoryCeiling(244_608L * 1024, limit)).isTrue();
        assertThat(DockerCodeSandbox.nearMemoryCeiling(limit, limit)).isTrue();
    }

    @Test
    @DisplayName("死循环的内存只有 ~9MB，远低于上限 → 不是 OOM")
    void normalMemoryUseIsNotOom() {
        long limit = 256L * 1024 * 1024;
        // 实测死循环峰值 9.4~10MB
        assertThat(DockerCodeSandbox.nearMemoryCeiling(9_830_400L, limit)).isFalse();
        assertThat(DockerCodeSandbox.nearMemoryCeiling(10_485_760L, limit)).isFalse();
    }

    @Test
    @DisplayName("拿不到内存数据时不能武断判成 OOM")
    void unknownMemoryIsNotOom() {
        long limit = 256L * 1024 * 1024;
        assertThat(DockerCodeSandbox.nearMemoryCeiling(0L, limit)).isFalse();
        assertThat(DockerCodeSandbox.nearMemoryCeiling(-1L, limit)).isFalse();
        // 题目没配内存上限时同样不判 OOM
        assertThat(DockerCodeSandbox.nearMemoryCeiling(limit, 0L)).isFalse();
    }

    @Test
    @DisplayName("JVM 的 OutOfMemoryError 是内存超限")
    void jvmOutOfMemoryIsOom() {
        assertThat(DockerCodeSandbox.looksLikeOom(
                "Exception in thread \"main\" java.lang.OutOfMemoryError: Java heap space"))
                .isTrue();
    }

    @Test
    @DisplayName("C++ 的 std::bad_alloc 是内存超限")
    void cppBadAllocIsOom() {
        assertThat(DockerCodeSandbox.looksLikeOom(
                "terminate called after throwing an instance of 'std::bad_alloc'"))
                .isTrue();
    }

    @Test
    @DisplayName("内核/cgroup 的 out of memory 提示是内存超限")
    void kernelOomMessageIsOom() {
        assertThat(DockerCodeSandbox.looksLikeOom("Killed\nOut of memory: Killed process 42"))
                .isTrue();
    }

    @Test
    @DisplayName("Go 的 out of memory 是内存超限")
    void goOomIsOom() {
        assertThat(DockerCodeSandbox.looksLikeOom("runtime: out of memory"))
                .isTrue();
    }

    @Test
    @DisplayName("大小写不影响判定")
    void matchingIsCaseInsensitive() {
        assertThat(DockerCodeSandbox.looksLikeOom("MEMORYERROR")).isTrue();
        assertThat(DockerCodeSandbox.looksLikeOom("OutOfMemoryError")).isTrue();
    }

    // ---------------------------------------------------------------- 非 OOM

    @Test
    @DisplayName("死循环被杀时 stderr 是空的 → 不算 OOM，应判超时")
    void emptyStderrIsNotOom() {
        assertThat(DockerCodeSandbox.looksLikeOom("")).isFalse();
        assertThat(DockerCodeSandbox.looksLikeOom(null)).isFalse();
        assertThat(DockerCodeSandbox.looksLikeOom("   \n  ")).isFalse();
    }

    @Test
    @DisplayName("泛化的 killed 字样不该被判成 OOM —— 太宽会误伤正常输出")
    void genericKilledWordIsNotEnough() {
        // 用户程序自己打印了 "killed"，但那是业务输出，不是内存耗尽
        assertThat(DockerCodeSandbox.looksLikeOom("your task is killed by rule"))
                .isFalse();
        assertThat(DockerCodeSandbox.looksLikeOom("the process was killed"))
                .isFalse();
    }

    @Test
    @DisplayName("普通的运行时错误不该被判成内存超限")
    void ordinaryRuntimeErrorIsNotOom() {
        assertThat(DockerCodeSandbox.looksLikeOom(
                "Traceback...\nZeroDivisionError: division by zero")).isFalse();
        assertThat(DockerCodeSandbox.looksLikeOom(
                "Segmentation fault")).isFalse();
    }

    @Test
    @DisplayName("计时为负数时不能武断归因 —— 实测遇到过 elapsed=-2467ms")
    void negativeElapsedIsTreatedAsTimeout() {
        // 容器复用时 docker exec 的时钟基准会跳变，end - start 可能为负。
        // 这种脏数据必须被识别，否则会落到"系统异常"分支，把超时错报成服务故障。
        assertThat(DockerCodeSandbox.isSaneElapsed(-2467L)).isFalse();
        assertThat(DockerCodeSandbox.isSaneElapsed(0L)).isFalse();
        assertThat(DockerCodeSandbox.isSaneElapsed(2042L)).isTrue();
    }

    // ---------------------------------------------------------------- run.sh

    @Test
    @DisplayName("run.sh 里看门狗杀进程后必须把退出码原样落盘")
    void runScriptRecordsExitCode() {
        // 生成的脚本必须包含记录退出码、耗时、内存的三件套，
        // 缺任何一个，宿主机侧就没法判定
        String script = runScript();
        assertThat(script).contains("exit_$i.txt");
        assertThat(script).contains("time_$i.txt");
        assertThat(script).contains("mem_$i.txt");
        // 看门狗必须是 SIGKILL（SIGTERM 杀不掉死循环里的解释器）
        assertThat(script).contains("kill -9");
    }

    @Test
    @DisplayName("run.sh 在一个容器内跑完所有用例，不是每个用例起一次容器")
    void runScriptLoopsInsideContainer() {
        String script = runScript();
        assertThat(script).contains("while [ \"$i\" -lt \"$COUNT\" ]");
        // 容器启动开销只该付一次
        assertThat(script).doesNotContain("docker run");
    }

    /**
     * 通过反射拿到私有的 buildRunScript，避免为了测试把方法改成 public。
     */
    private String runScript() {
        try {
            DockerCodeSandbox sandbox = new DockerCodeSandbox(null);
            var method = DockerCodeSandbox.class.getDeclaredMethod(
                    "buildRunScript", int.class, long.class, String.class);
            method.setAccessible(true);
            return (String) method.invoke(sandbox, 3, 2000L, "python main.py");
        } catch (Exception e) {
            throw new AssertionError("无法生成 run.sh", e);
        }
    }
}
