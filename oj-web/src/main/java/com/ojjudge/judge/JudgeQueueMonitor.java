package com.ojjudge.judge;

import com.ojjudge.common.mq.JudgeMqConstants;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Properties;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 判题队列堆积量的观测者。
 *
 * <h3>为什么需要它</h3>
 * <p>原来的过载保护是<b>每次提交都同步查一次队列长度</b>
 * （{@code rabbitAdmin.getQueueProperties(...)}）。这是一次完整的 AMQP 往返，
 * 却挂在最热的写路径上 —— 压测里已经量到了后果：判题正常时 P99 只有 127ms，
 * 一旦队列堆积让保护介入，P99 就变成 417~441ms，因为每个请求都要先付这次往返。
 *
 * <p>但"队列有多深"这个信息<b>不需要为每个请求各查一次</b>：
 * 它是全局状态，三秒前的值和现在的值对"要不要拒绝"这个判断没有实质差别。
 * 所以改成<b>定时采样</b>，热路径只读内存里的一份快照。
 *
 * <h3>为什么要额外维护一个增量</h3>
 * <p>只读采样值的话，两次采样之间（默认 3 秒）堆了 400 条，保护都看不见，
 * 拒绝会明显滞后。所以在采样值之上叠一个本地增量：
 *
 * <pre>
 *   估算深度 = 上次采样的真实深度 + 此后新发布的任务数 − 此后收到的结果数
 * </pre>
 *
 * <p>增量只影响两次采样之间的精度，<b>每次采样都会把增量清零</b> ——
 * 也就是说即使某条结果消息丢了导致增量偏高，最多错一个采样周期就会自动纠正，
 * 不会永久漂移。这是它比"单纯累加在途计数"更可靠的地方。
 *
 * <h3>查不到就放行（fail-open）</h3>
 * <p>与原有语义一致：采样失败（权限不足、连接抖动）时不能让采样值变成 0
 * 到把保护撤掉、也不能变成很大到把所有提交都拒了。这里保留上一次的成功采样值；
 * 从未成功采样过时才退回纯增量估算。限流是保护机制，不是门禁。
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class JudgeQueueMonitor {

    private final RabbitAdmin rabbitAdmin;

    /**
     * 最近一次成功采样到的队列深度。
     */
    private volatile int sampledDepth = 0;

    /**
     * 上次采样之后"发布了但还没收到结果"的增量。
     */
    private final AtomicInteger delta = new AtomicInteger(0);

    /**
     * 是否成功采样过。false 时 {@link #estimate()} 只信本地增量。
     */
    private volatile boolean sampledOnce = false;

    /**
     * 采样间隔（毫秒）。
     *
     * <p>3 秒是在"拒绝及时性"和"对 RabbitMQ 的额外负载"之间取的：
     * 判题本身是秒级操作，3 秒的观测延迟相对于判题耗时可以忽略。
     */
    @Value("${judge.queue-sample-ms:3000}")
    private long sampleIntervalMs;

    /**
     * 定时采样真实队列深度。这是<strong>唯一</strong>会访问 RabbitMQ 的地方。
     *
     * <p>{@code fixedDelay} 而不是 {@code fixedRate}：上一轮慢了就拉开间隔，
     * 不堆积重复的采样任务。上一轮抛异常也不影响下一轮（Spring 的
     * fixedDelay 任务异常不会终止后续调度）。
     */
    @Scheduled(fixedDelayString = "${judge.queue-sample-ms:3000}")
    public void sample() {
        try {
            Properties props = rabbitAdmin.getQueueProperties(JudgeMqConstants.QUEUE_TASK);
            Object count = props == null ? null : props.get(RabbitAdmin.QUEUE_MESSAGE_COUNT);
            if (count instanceof Number number) {
                sampledDepth = number.intValue();
                // 采样值已经包含了之前发布的任务，增量从头开始算
                delta.set(0);
                sampledOnce = true;
            }
        } catch (Exception e) {
            // 保留上一次的成功采样值，不因为一次查询失败就把保护撤掉或误判
            log.debug("采样判题队列深度失败，沿用上次结果（当前 {}）", sampledDepth, e);
        }
    }

    /**
     * 成功发布一条判题任务后调用。
     *
     * <p>⚠️ 只在 {@code convertAndSend} 返回之后调用。发布失败时任务根本没进队列，
     * 加了就会凭空多算一条，把保护推向误拒。
     */
    public void onPublished() {
        delta.incrementAndGet();
    }

    /**
     * 收到一条判题结果后调用。
     *
     * <p>用 {@code max(0, ...)} 兜底：结果可能先于发布被观测到（并发下这是允许的），
     * 也可能对应一条比上次采样更早的任务。让增量变成负数没有意义，
     * 而且会让估算深度偏低、保护失效。
     */
    public void onCompleted() {
        delta.updateAndGet(current -> current <= 0 ? 0 : current - 1);
    }

    /**
     * 当前估算的待判任务数。热路径调用，<b>不产生任何网络 IO</b>。
     */
    public int estimate() {
        if (!sampledOnce) {
            // 还没成功采样过：只能信本地增量。首轮采样前这是唯一可用的信号。
            return delta.get();
        }
        return Math.max(0, sampledDepth + delta.get());
    }

    /**
     * 最近一次采样到的真实深度，用于监控与测试（不含增量）。
     */
    public int lastSampledDepth() {
        return sampledDepth;
    }

    /**
     * 采样间隔，供测试与文档引用。
     */
    public long sampleIntervalMs() {
        return sampleIntervalMs;
    }
}
