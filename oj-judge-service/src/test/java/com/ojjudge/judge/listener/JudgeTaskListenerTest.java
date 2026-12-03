package com.ojjudge.judge.listener;

import com.ojjudge.common.mq.JudgeMqConstants;
import com.ojjudge.judge.CodeSandbox;
import com.ojjudge.judge.model.ExecuteResult;
import com.ojjudge.judge.model.JudgeStatus;
import com.ojjudge.common.mq.JudgeResultMessage;
import com.ojjudge.common.mq.JudgeTaskMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 判题结果判定的单元测试。
 *
 * <p>这一层是<b>整个系统里唯一会给出"对/错"结论的地方</b>，判错了用户会直接受损：
 * <ul>
 *   <li>该 AC 的被判 WA —— 用户反复检查代码，问题却在平台</li>
 *   <li>该 WA 的被判 AC —— 用户以为自己做对了</li>
 * </ul>
 * 而它又是纯逻辑（喂输入、看输出），不依赖 Docker、不依赖数据库，最适合用单测钉死。
 */
class JudgeTaskListenerTest {

    private final CodeSandbox codeSandbox = mock(CodeSandbox.class);
    private final RabbitTemplate rabbitTemplate = mock(RabbitTemplate.class);

    private final JudgeTaskListener listener = new JudgeTaskListener(codeSandbox, rabbitTemplate);

    /**
     * 构造一个任务：期望输出若干条。
     */
    private static JudgeTaskMessage task(String... expectedOutputs) {
        JudgeTaskMessage task = new JudgeTaskMessage();
        task.setSubmitId(1L);
        task.setLanguage("java");
        task.setCode("irrelevant");
        task.setInputs(List.of("1 2"));
        task.setExpectedOutputs(List.of(expectedOutputs));
        task.setTimeLimit(1000L);
        task.setMemoryLimit(256L * 1024 * 1024);
        return task;
    }

    /**
     * 让沙箱返回"跑通了 + 这些输出"。判定对错是 listener 的责任。
     */
    private void sandboxReturns(String... outputs) {
        ExecuteResult result = ExecuteResult.success(
                List.of(outputs), List.of(100L), 1024L, 0);
        when(codeSandbox.execute(any())).thenReturn(result);
    }
    /**
     * 抓取发回去的结果消息。
     */
    private JudgeResultMessage runAndCapture(JudgeTaskMessage task) {
        listener.onJudgeTask(task);
        var captor = org.mockito.ArgumentCaptor.forClass(JudgeResultMessage.class);
        verify(rabbitTemplate).convertAndSend(
                eq(JudgeMqConstants.EXCHANGE), eq(JudgeMqConstants.ROUTING_RESULT), captor.capture());
        return captor.getValue();
    }

    // ------------------------------------------------------------------ 比对

    @Test
    @DisplayName("输出完全一致 → ACCEPTED")
    void exactMatchIsAccepted() {
        sandboxReturns("3");
        JudgeResultMessage result = runAndCapture(task("3"));

        assertThat(result.getStatus()).isEqualTo(JudgeStatus.ACCEPTED);
        assertThat(result.getSubmitId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("行尾多出空格不算错 —— 这是最常见的误判来源")
    void trailingSpacesAreNotWrongAnswer() {
        sandboxReturns("3   ");
        assertThat(runAndCapture(task("3")).getStatus())
                .isEqualTo(JudgeStatus.ACCEPTED);
    }

    @Test
    @DisplayName("Windows 换行 CRLF 与 LF 等价")
    void crlfEqualsLf() {
        sandboxReturns("1\r\n2\r\n");
        assertThat(runAndCapture(task("1\n2")).getStatus())
                .isEqualTo(JudgeStatus.ACCEPTED);
    }

    @Test
    @DisplayName("末尾多出的空行被忽略")
    void trailingBlankLinesIgnored() {
        sandboxReturns("3\n\n\n");
        assertThat(runAndCapture(task("3")).getStatus())
                .isEqualTo(JudgeStatus.ACCEPTED);
    }

    @Test
    @DisplayName("答案真的不同 → WRONG_ANSWER")
    void differentOutputIsWrongAnswer() {
        sandboxReturns("4");
        assertThat(runAndCapture(task("3")).getStatus())
                .isEqualTo(JudgeStatus.WRONG_ANSWER);
    }

    @Test
    @DisplayName("中间的空行是有效内容，不能被规范化吃掉")
    void innerBlankLineIsSignificant() {
        // "1\n\n2" 和 "1\n2" 是不同答案 —— 归一化只该去行尾空白和末尾空行
        sandboxReturns("1\n\n2");
        assertThat(runAndCapture(task("1\n2")).getStatus())
                .isEqualTo(JudgeStatus.WRONG_ANSWER);
    }

    @Test
    @DisplayName("行首空白也要保留 —— printf 的格式错误应当被判错")
    void leadingWhitespaceIsSignificant() {
        sandboxReturns("  3");
        assertThat(runAndCapture(task("3")).getStatus())
                .isEqualTo(JudgeStatus.WRONG_ANSWER);
    }

    @Test
    @DisplayName("用例数量不齐 → 运行错误，而不是误判成通过")
    void outputCountMismatchIsRuntimeError() {
        sandboxReturns("3");                 // 只给了 1 个输出
        JudgeResultMessage result = runAndCapture(task("3", "4"));   // 期望 2 个

        assertThat(result.getStatus()).isEqualTo(JudgeStatus.RUNTIME_ERROR);
    }

    // ------------------------------------------------------------------ 状态透传

    @Test
    @DisplayName("沙箱判出的编译错误原样透传，且不再比对输出")
    void compileErrorPassesThrough() {
        when(codeSandbox.execute(any())).thenReturn(ExecuteResult.fail(
                JudgeStatus.COMPILE_ERROR, "Main.java:1: error: ';' expected"));

        JudgeResultMessage result = runAndCapture(task("3"));

        assertThat(result.getStatus()).isEqualTo(JudgeStatus.COMPILE_ERROR);
        assertThat(result.getErrorMessage()).contains("';' expected");
    }

    @Test
    @DisplayName("超时透传，不能被当成答案错误")
    void timeLimitPassesThrough() {
        when(codeSandbox.execute(any())).thenReturn(ExecuteResult.fail(
                JudgeStatus.TIME_LIMIT_EXCEEDED, "运行超时（单个用例上限 1000 ms）"));

        assertThat(runAndCapture(task("3")).getStatus())
                .isEqualTo(JudgeStatus.TIME_LIMIT_EXCEEDED);
    }

    @Test
    @DisplayName("沙箱抛异常 → SYSTEM_ERROR，且消息仍然发出去")
    void sandboxExceptionBecomesSystemError() {
        when(codeSandbox.execute(any())).thenThrow(new IllegalStateException("docker 挂了"));

        JudgeResultMessage result = runAndCapture(task("3"));

        assertThat(result.getStatus()).isEqualTo(JudgeStatus.SYSTEM_ERROR);
        assertThat(result.getErrorMessage()).contains("docker 挂了");
        // 关键：必须把结果发回去。不然用户永远停在"等待中"
        assertThat(result.getSubmitId()).isEqualTo(1L);
    }

    @Test
    @DisplayName("耗时取所有用例的最大值，不是最后一个")
    void timeIsMaxAcrossCases() {
        ExecuteResult result = ExecuteResult.success(
                List.of("1", "2", "3"),
                List.of(10L, 250L, 30L), 4096L, 0);
        when(codeSandbox.execute(any())).thenReturn(result);

        JudgeTaskMessage multi = task("1", "2", "3");
        multi.setInputs(List.of("a", "b", "c"));

        assertThat(runAndCapture(multi).getTime()).isEqualTo(250L);
    }
}
