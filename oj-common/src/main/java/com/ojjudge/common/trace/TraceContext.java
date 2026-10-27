package com.ojjudge.common.trace;

import org.slf4j.MDC;

import java.util.UUID;

/**
 * traceId 的 MDC 存取工具。见 {@link TraceConstants} 的说明。
 *
 * <p>线程模型：MDC 基于 ThreadLocal，所以"换了线程就要重新放一次"——
 * HTTP 靠过滤器在请求线程上放，MQ 靠 advice 在容器线程上放，
 * finally 里必须清（容器线程是复用的，不清会串到下一条消息上）。
 */
public final class TraceContext {

    private TraceContext() {
    }

    /**
     * 生成新 traceId：32 位 hex（UUID 去横线）。
     * 用 UUID 而不是自增：多实例部署时不碰头，日志检索时也足够独特。
     */
    public static String newTraceId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    /**
     * 当前线程的 traceId；没有就返回 null（比如还没经过入口的线程）。
     */
    public static String current() {
        return MDC.get(TraceConstants.MDC_KEY);
    }

    public static void set(String traceId) {
        MDC.put(TraceConstants.MDC_KEY, traceId);
    }

    /**
     * 清理。入口（过滤器 / MQ advice）的 finally 必须调，
     * 否则线程池复用时会把上一个请求的 traceId 泄漏给下一个。
     */
    public static void clear() {
        MDC.remove(TraceConstants.MDC_KEY);
    }
}
