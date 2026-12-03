package com.ojjudge.judge;

import com.ojjudge.common.mq.JudgeMqConstants;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitAdmin;

import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 队列堆积估算的单元测试。
 *
 * <p>这段逻辑替换掉了原来"每次提交同步查一次 RabbitMQ"的写法，
 * 属于把一次网络 IO 从热路径上挪走 —— 好处是延迟，<b>风险是估算不准</b>：
 * <ul>
 *   <li>估低了 → 保护失效，队列被击穿，所有人都拿不到结果</li>
 *   <li>估高了 → 误拒，用户明明不忙却被告知"系统繁忙"</li>
 * </ul>
 * 所以每一条边界都得有用例钉住。
 */
class JudgeQueueMonitorTest {

    private final RabbitAdmin rabbitAdmin = mock(RabbitAdmin.class);

    private JudgeQueueMonitor monitor() {
        return new JudgeQueueMonitor(rabbitAdmin);
    }

    private void queueDepthIs(int depth) {
        Properties props = new Properties();
        props.put(RabbitAdmin.QUEUE_MESSAGE_COUNT, depth);
        when(rabbitAdmin.getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK))).thenReturn(props);
    }

    // ------------------------------------------------------------------ 采样

    @Test
    @DisplayName("采样一次后，估算值等于真实队列深度")
    void sampleSetsDepth() {
        queueDepthIs(42);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        assertThat(monitor.estimate()).isEqualTo(42);
        assertThat(monitor.lastSampledDepth()).isEqualTo(42);
    }

    @Test
    @DisplayName("发布后估算值 +1，收到结果后 -1")
    void publishAndCompleteAdjustEstimate() {
        queueDepthIs(10);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        monitor.onPublished();
        monitor.onPublished();
        assertThat(monitor.estimate()).isEqualTo(12);

        monitor.onCompleted();
        assertThat(monitor.estimate()).isEqualTo(11);
    }

    @Test
    @DisplayName("下一次采样会把增量清零 —— 估算不会永久漂移")
    void sampleResetsDelta() {
        queueDepthIs(10);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        // 假设某一批结果消息丢了，增量凭空多了 5 条
        for (int i = 0; i < 5; i++) {
            monitor.onPublished();
        }
        assertThat(monitor.estimate()).isEqualTo(15);

        // 下一次采样以真实值为准，误差最多持续一个采样周期
        queueDepthIs(10);
        monitor.sample();
        assertThat(monitor.estimate()).isEqualTo(10);
    }

    @Test
    @DisplayName("收到比发布更多的结果，增量不会变成负数")
    void completedBelowZeroIsClamped() {
        queueDepthIs(5);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        // 采样值里本来就含有一批在途任务，结果陆续回来，本地却没有对应的发布记账
        monitor.onCompleted();
        monitor.onCompleted();
        monitor.onCompleted();

        assertThat(monitor.estimate()).isEqualTo(5);
    }

    @Test
    @DisplayName("采样失败时保留上一次的成功值，不因为抖动撤掉保护")
    void sampleFailureKeepsLastKnownDepth() {
        queueDepthIs(300);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();
        assertThat(monitor.estimate()).isEqualTo(300);

        // 之后 RabbitMQ 查询开始报错
        when(rabbitAdmin.getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK)))
                .thenThrow(new IllegalStateException("连接抖动"));
        monitor.sample();

        // 仍然是 300：不能退回 0（保护失效），也不该变成无穷大（全部误拒）
        assertThat(monitor.estimate()).isEqualTo(300);
    }

    @Test
    @DisplayName("从未采样成功时只信本地增量 —— 首轮采样前也得有个估算值")
    void beforeFirstSuccessfulSampleUsesDeltaOnly() {
        when(rabbitAdmin.getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK)))
                .thenThrow(new IllegalStateException("还没连上"));

        JudgeQueueMonitor monitor = monitor();
        assertThat(monitor.estimate()).isZero();

        monitor.onPublished();
        assertThat(monitor.estimate()).isEqualTo(1);
    }

    @Test
    @DisplayName("队列信息里没有 message_count 时不崩溃，保持上次的值")
    void missingCountIsSafe() {
        when(rabbitAdmin.getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK)))
                .thenReturn(new Properties());        // 空属性

        JudgeQueueMonitor monitor = monitor();
        monitor.sample();                             // 不应抛异常

        assertThat(monitor.estimate()).isZero();
    }

    @Test
    @DisplayName("返回 null 的队列信息（RabbitAdmin 没拿到）也不会 NPE")
    void nullQueuePropertiesIsSafe() {
        when(rabbitAdmin.getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK)))
                .thenReturn(null);

        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        assertThat(monitor.estimate()).isZero();
    }

    // ------------------------------------------------------------------ 热路径

    @Test
    @DisplayName("estimate() 不产生任何 RabbitMQ 调用 —— 这是整个改动的意义")
    void estimateNeverTouchesRabbit() {
        queueDepthIs(10);
        JudgeQueueMonitor monitor = monitor();
        monitor.sample();

        // 采样只该发生一次；之后无论问多少次，都不该再访问 RabbitMQ
        for (int i = 0; i < 1000; i++) {
            monitor.estimate();
        }

        verify(rabbitAdmin, org.mockito.Mockito.times(1))
                .getQueueProperties(eq(JudgeMqConstants.QUEUE_TASK));
    }
}
