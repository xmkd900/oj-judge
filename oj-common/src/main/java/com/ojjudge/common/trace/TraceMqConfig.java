package com.ojjudge.common.trace;

import org.aopalliance.intercept.MethodInterceptor;
import org.aopalliance.intercept.MethodInvocation;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.listener.SimpleMessageListenerContainer;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
// ⚠️ 这两个 import 在 Boot 4 上很容易写错：
//   ContainerCustomizer     → 已挪到 spring-rabbit 自己的 config 包（不再是 Spring Boot 的）
//   RabbitTemplateCustomizer→ 挪到独立的 spring-boot-amqp jar，包名也变了
import org.springframework.amqp.rabbit.config.ContainerCustomizer;
import org.springframework.boot.amqp.autoconfigure.RabbitTemplateCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * MQ 链路的 traceId 透传：生产端写消息头，消费端读出来放 MDC。
 *
 * <h3>生产端</h3>
 * <p>{@link RabbitTemplateCustomizer} 对自动配置的每个 RabbitTemplate 生效：
 * 发消息前把当前 MDC 里的 traceId 写进消息头。MDC 里没有（比如定时任务发起的）
 * 就不写，消费端会自己生成新的。
 *
 * <h3>消费端</h3>
 * <p>{@link ContainerCustomizer} 给监听容器加一个 advice：监听方法调用前
 * 从消息头取 traceId 放进 MDC，finally 里清掉。@RabbitListener 的方法
 * 签名不需要任何改动 —— advice 包在 MessageListener 的最外层，
 * 两个服务的两个监听器（发任务 / 收结果）自动被覆盖，
 * 于是"回写结果"和"用户最初的提交"共享同一个 traceId。
 *
 * <p>判题结果那条消息是在判题线程里发的：advice 已经把 traceId 放进了
 * 当前线程的 MDC，生产端的 post-processor 自然取得到 —— 透传就是这样接力下去的。
 */
@Configuration
public class TraceMqConfig {

    @Bean
    public RabbitTemplateCustomizer tracePublishCustomizer() {
        return template -> template.setBeforePublishPostProcessors(message -> {
            String traceId = TraceContext.current();
            if (traceId != null) {
                message.getMessageProperties().setHeader(TraceConstants.HEADER, traceId);
            }
            return message;
        });
    }

    @Bean
    public ContainerCustomizer<SimpleMessageListenerContainer> traceListenerCustomizer() {
        return container -> container.setAdviceChain((MethodInterceptor) invocation -> {
            String traceId = extractTraceId(invocation);
            boolean applied = traceId != null;
            if (applied) {
                TraceContext.set(traceId);
            }
            try {
                return invocation.proceed();
            } finally {
                if (applied) {
                    TraceContext.clear();
                }
            }
        });
    }

    /**
     * advice 拦到的是 MessageListener 的最外层调用，参数里带着原始 Message。
     * 找不到 Message（理论上不会）就返回 null，调用照常进行，只是没有 traceId。
     */
    private String extractTraceId(MethodInvocation invocation) {
        for (Object arg : invocation.getArguments()) {
            if (arg instanceof Message message) {
                return message.getMessageProperties().getHeader(TraceConstants.HEADER);
            }
        }
        return null;
    }
}
