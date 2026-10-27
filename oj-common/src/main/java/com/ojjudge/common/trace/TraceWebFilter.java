package com.ojjudge.common.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * HTTP 入口的 traceId 过滤器：每个请求进来生成（或继承上游的）traceId，
 * 放进 MDC 让本请求的所有日志都带上，并在响应头里回传 ——
 * 调用方（前端 / curl / 上游服务）拿到它，下一次调用带上就能串起来。
 *
 * <p>顺序刻意排到最前（HIGHEST_PRECEDENCE）：这样连 401、限流拒绝的日志
 * 也有 traceId，排查"为什么被拒"时同样能按号检索。
 *
 * <p>注册方式：@Component + 组件扫描。oj-web 的扫描根包是 com.ojjudge，
 * 自动覆盖本包；判题服务<b>没有 web starter</b>（classpath 上没有 servlet API，
 * 见 JudgeServiceApplication 的说明），所以它刻意不扫描这个类 ——
 * 只通过 @Import 导入 {@link TraceMqConfig}，本类在那边不会被加载。
 */
@Order(Ordered.HIGHEST_PRECEDENCE)
@org.springframework.stereotype.Component
public class TraceWebFilter extends OncePerRequestFilter {

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // 优先继承上游带来的（服务间调用 / 客户端重试），没有才新生成
        String traceId = request.getHeader(TraceConstants.HEADER);
        boolean generated = traceId == null || traceId.isBlank();
        if (generated) {
            traceId = TraceContext.newTraceId();
        }
        TraceContext.set(traceId);
        // 回传给调用方：排障时让用户提供这一串，就能在两边日志里检索到
        response.setHeader(TraceConstants.HEADER, traceId);
        try {
            chain.doFilter(request, response);
        } finally {
            // 线程来自容器线程池，必须清干净，否则 traceId 泄漏给下一个请求
            TraceContext.clear();
        }
    }
}
