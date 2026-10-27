package com.ojjudge.config;

import org.slf4j.MDC;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.TaskDecorator;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * 判题线程池。
 *
 * <p>为什么要单独的池而不是用默认的：一次判题要起若干容器、耗时几秒到几十秒，
 * 跟普通请求不是一个量级。单独限流能避免判题把业务线程吃光。
 *
 * <p>队列用有界的（不是默认的 {@code Integer.MAX_VALUE}）——
 * 高峰期宁可让新提交快速失败，也不要无限堆积把内存撑爆。
 */
@Configuration
@EnableAsync
// 启用定时任务：目前只有点赞数校准在用（PostThumbSyncTask）。
// 它是后台兜底任务，跑不跑都不影响主流程。
@EnableScheduling
public class JudgeConfig {

    public static final int CORE_POOL_SIZE = 2;

    public static final int MAX_POOL_SIZE = 4;

    public static final int QUEUE_CAPACITY = 100;

    @Bean("judgeExecutor")
    public Executor judgeExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(CORE_POOL_SIZE);
        executor.setMaxPoolSize(MAX_POOL_SIZE);
        executor.setQueueCapacity(QUEUE_CAPACITY);
        executor.setThreadNamePrefix("judge-");
        // 队列满了就交给调用方线程执行，等于让提交动作自然变慢（背压），
        // 比无限堆积或直接丢弃都好
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        // 关键：把 traceId 带进异步线程，见 mdcTaskDecorator 的说明
        executor.setTaskDecorator(mdcTaskDecorator());
        executor.initialize();
        return executor;
    }

    /**
     * 把 MDC（也就是 traceId）从提交线程带进异步线程。
     *
     * <p><b>没有它，链路追踪在这一跳就断了。</b>
     * MDC 是 ThreadLocal，而 traceId 是 {@code TraceWebFilter} 放在
     * <b>HTTP 请求线程</b>上的。判题走 {@code @Async} 的 judge- 线程，
     * 天然拿不到 —— 于是它发出去的 MQ 消息头上没有 traceId，
     * 判题服务那边也读不到，整条链路从这之后全是空的。
     *
     * <p>装饰器在任务提交时<b>快照</b>当前 MDC，在异步线程执行前还原，
     * finally 里清掉（线程是池化复用的，不清会串到下一条提交上）。
     *
     * <p>快照而不是引用：Map 一旦被复制，之后主线程的修改不会影响它，
     * 这正是对的 —— 异步任务需要的是"提交那一刻"的上下文。
     */
    private TaskDecorator mdcTaskDecorator() {
        return runnable -> {
            Map<String, String> snapshot = MDC.getCopyOfContextMap();
            return () -> {
                if (snapshot != null) {
                    MDC.setContextMap(snapshot);
                }
                try {
                    runnable.run();
                } finally {
                    MDC.clear();
                }
            };
        };
    }
}
