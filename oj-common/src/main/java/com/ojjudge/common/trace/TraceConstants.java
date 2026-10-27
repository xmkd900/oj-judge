package com.ojjudge.common.trace;

/**
 * 链路追踪的常量与上下文工具。
 *
 * <h3>解决什么问题</h3>
 * <p>判题是跨服务异步链路：用户提交（oj-web）→ 发 MQ → 判题（oj-judge-service）
 * → 发结果 MQ → oj-web 回写。四个环节的日志散在两个服务的日志文件里，
 * 出了问题两边日志对不上号。traceId 就是串起它们的"案卷编号"：
 * 请求入口生成一次，之后跟着 MQ 消息头走到哪都带着，两边日志都能按它检索。
 *
 * <h3>为什么手写而不是上 Micrometer Tracing</h3>
 * <p>Micrometer Tracing（+ Zipkin/Jaeger）是标准答案，但它带来 span 树、
 * 采样、上报服务器一整套东西 —— 当前要的只是"两份日志能对上"，手写 MDC
 * + 消息头透传十几行代码就够了，还没有版本兼容的坑。等真需要看 span 瀑布图、
 * 要接 Jaeger 的时候再升级：接口形态（MDC key、消息头名）已经和标准做法对齐，
 * 迁移成本很低。
 *
 * <p>用法：业务代码<b>不用碰这个类</b>。traceId 的生成、透传、清理都在
 * {@code TraceWebFilter}（HTTP）和 {@code TraceMqConfig}（MQ）里自动完成，
 * 日志格式里的 {@code %X{traceId}} 负责把它打到每一行。
 */
public final class TraceConstants {

    /**
     * MDC 的 key，与日志格式里的 {@code %X{traceId}} 对应。
     */
    public static final String MDC_KEY = "traceId";

    /**
     * HTTP 请求头 / MQ 消息头里携带 traceId 用的名字。
     */
    public static final String HEADER = "X-Trace-Id";

    private TraceConstants() {
    }
}
