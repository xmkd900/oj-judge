# 微服务改造说明

这个项目的判题功能被拆成了独立服务，其余部分**刻意保持单体**。
这篇讲清楚：为什么这么拆、怎么跑起来、以及面试时该怎么讲。

---

## 1. 为什么只拆判题

### 三条真实理由（不是"为了用微服务"）

1. **判题跑的是不可信代码**
   用户提交的代码可能死循环、吃满内存、fork 炸弹。虽然已经用 Docker 容器隔离，
   但容器本身会崩、会被 OOM 杀掉。让它和主服务待在同一个进程里，
   就是让一个随时可能出事的家伙住在客厅。

2. **CPU 密集**
   一次判题要起若干容器、耗时几秒到几十秒。和 Web 请求抢资源的话，
   线上表现就是：提交一多，整个网站变卡。

3. **流量独立波动**
   平时没人提交，一场比赛瞬间十倍。判题需要能单独加机器，
   而不是为了扛判题把整个网站扩容一遍。

### 那为什么不拆用户、题目、帖子

**因为它们就是普通增删改查，拆开只会凭空制造问题。**

- 它们之间调用频繁（题目要查作者、帖子要挂在题目下），
  拆开后一次页面请求变成好几次跨服务调用，延迟和失败率都上升
- 会引出一堆本来不存在的问题：分布式事务、服务发现的依赖、链路追踪
- 收益是负的

> 这一段是面试时最值钱的部分。绝大多数候选人说不出"我评估过，但决定不拆"，
> 而这恰恰说明你知道微服务是手段不是目的。

---

## 2. 架构

```
oj-web（主服务，端口 8121）              oj-judge-service（判题服务，无端口）
├─ 用户 / 题目 / 帖子                     ├─ 只做一件事：跑代码
├─ 提交记录（落库 + 回写）                 ├─ Docker 沙箱 + 容器池
├─ 认证鉴权、缓存                         └─ 不连业务数据库
└─ 发判题任务 / 收判题结果                      ↑
        ↕  RabbitMQ（oj.judge.exchange）   ←────┘
```

模块结构：

```
oj-judge/                父 POM（packaging=pom）
├── oj-common/           消息契约 + 共享枚举（两边都要用，且只有这些）
├── oj-web/              主服务
└── oj-judge-service/    判题服务
```

版本：Spring Boot 4.1.1 + Spring Cloud 2025.1.3 + Alibaba 2025.1.0.0

---

## 3. 消息契约

放在 `oj-common`，**两边共用同一份定义**——各自写一份常量的话，
改了一边忘了另一边，消息就悄悄投丢了，而且没有任何编译期提示。

```java
// web → judge
JudgeTaskMessage { submitId, language, code, inputs, expectedOutputs, timeLimit, memoryLimit }

// judge → web
JudgeResultMessage { submitId, status, message, time, memory, errorMessage }

JudgeMqConstants { EXCHANGE = "oj.judge.exchange", QUEUE_TASK, QUEUE_RESULT, ... }
```

### 关键决策：判题服务不连数据库

判题需要的一切都随消息带过来。换来两个好处：

- **判题服务是无状态的**——可以随意起多个实例，挂了也不丢东西
- **两个服务不共享数据库**——共库的话，题目表结构一改判题服务也得跟着改，那不叫解耦

### 关键决策：判定放在判题服务

`expectedOutputs` 一起带过去，判题服务执行完直接给出「通过 / 答案错误 / 编译错误」。
否则它只是个"执行器"，真正的判定还得在 web 再做一遍——
那样判定逻辑就散在两个服务里，题目用例格式一改两边都得动。

### 关键决策：提交记录只有 web 一个写方

判题服务算完**不直接写库**，而是把结果发回来由 web 落库。
这样不会出现两个服务同时改一行、互相覆盖的情况。

---

## 4. 怎么跑起来

### 依赖的中间件

```bash
# RabbitMQ（判题任务与结果的通道）
docker run -d --name rabbitmq -p 5672:5672 -p 15672:15672 rabbitmq:3-management

# Nacos（注册中心，可选 —— 见下）
docker run -d --name nacos -p 8848:8848 \
  -e MODE=standalone nacos/nacos-server:latest
```

### 构建与启动

```bash
mvn package -DskipTests

# 判题服务
java -jar oj-judge-service/target/oj-judge-service-0.0.1-SNAPSHOT.jar

# 主服务
java -jar oj-web/target/oj-web-0.0.1-SNAPSHOT.jar
```

### 实测：两个判题实例分摊任务

起两个 `oj-judge-service` 实例，RabbitMQ 管理界面显示 `oj.judge.task` 队列
**消费者 = 2**，10 个判题任务被分摊成 7 + 3：

```
任务队列：消费者=2（两个实例各 1 个）
第 16 秒：队列已清空
实例 1 处理 7 个 / 实例 2 处理 3 个
```

这就是"独立扩容"能落地的证据：判题服务无状态，想加几个实例就加几个，
RabbitMQ 自动把任务分给它们。比赛时判题量暴涨，就靠多加实例扛。

### Nacos 已接入（注册中心）

```bash
docker run -d --name nacos --restart unless-stopped \
  -e MODE=standalone -e NACOS_AUTH_ENABLE=false \
  -p 8848:8848 -p 9848:9848 -p 9849:9849 \
  nacos/nacos-server:v2.3.2
```

三个端口都要映射：**9848 / 9849 是 Nacos 2.x 客户端走的 gRPC 端口**，
只开 8848 的话，客户端连上后会被重定向到 9848 然后超时。

实测结果：

```
oj-web             192.168.56.1:8199  健康
oj-judge-service   192.168.56.1:8122  健康
```

#### 三个要注意的点

**1. 只引 discovery，不引 config**

`nacos-config` 一旦出现在 classpath 里就要求配置 `spring.config.import=nacos:...`，
且 Nacos 里必须真有那个配置文件，否则应用起不来。
我们目前要的是"服务能被发现"，不是"配置集中管理"，所以只引 discovery。

**2. 判题服务必须带 Web 容器**

哪怕它不提供任何业务接口。因为 Nacos 注册要知道 `ip:port`，
它靠 `WebServerInitializedEvent` 拿端口；纯 `spring-boot-starter`（非 Web）
会直接 `ClassNotFoundException` 起不来。现实中微服务也都要 Web 容器——
就算没业务接口，也得有 `/actuator/health` 给注册中心心跳、给运维探活。

**3. 注册中心不是单点故障**

实测：Nacos 不可达时，两个服务照常启动并响应请求，
只是注册不上。业务不依赖注册中心才能跑。

> 注意这两个服务之间**通过消息队列通信，并不互相调用**，
> 所以注册中心对它们不是必需的，它是为将来加网关、加别的服务准备的。
> 被问到"为什么还要 Nacos"时，这么答比"大家都用"实在。

#### 地址怎么配

WSL2 会把容器端口转发到 Windows 的 localhost 上，
所以配 `localhost:8848` 就能连上（拿 WSL 那个 `192.168.x.x` 反而连不通）。
换环境时启动加 `--spring.cloud.nacos.discovery.server-addr=host:8848` 覆盖。

> ⚠️ 如果你在 WorkBuddy 之类的集成终端里跑，注意环境可能注入了
> `SERVER__PORT` / `SERVER__HOST`，Spring Boot 会当成 `server.port` 用，
> 优先级高于 yml，会把端口顶掉。遇到端口莫名其妙不对时先查这个。

---

## 5. 几个能讲的设计细节

### 5.1 判题服务刻意不往外抛异常

沙箱出任何问题，都转成一条 `SYSTEM_ERROR` 的结果发回去，而不是抛异常。

- 抛了消息会重新入队、无限重试，**一条有问题的提交能把整个队列堵死**
- 而"判不出来"本身就是一个合法结论——让用户看到「判题服务异常」，
  也远好过永远卡在"等待中"

（实测过：Docker 没启动时，提交拿到的是明确的错误提示，而不是无限等待。）

### 5.2 消息用 JSON，不用默认的 JDK 序列化

默认的 `SimpleMessageConverter` 走 JDK 序列化，会撞上 Spring AMQP 的反序列化白名单：

```
SecurityException: Attempt to deserialize unauthorized class JudgeTaskMessage
```

**正确做法是换 `Jackson2JsonMessageConverter`，而不是放开白名单（trust all）——
后者等于把防反序列化漏洞的门拆了。**

顺带的好处：消息内容是 JSON，肉眼可读，排查时能直接看。

### 5.3 队列声明各自负责

- `oj-web` 声明交换机 + 结果队列（它消费结果）
- `oj-judge-service` 声明交换机 + 任务队列（它消费任务）

交换机两边都声明（RabbitMQ 声明是幂等的），这样无论谁先启动都能正常工作。
每个服务只管自己消费的那个队列，职责清楚。

### 5.4 启动恢复还在主服务

`PendingSubmitRecovery` 保留在 web 侧：进程被杀时，那些停在"等待中"的记录
会被标记成「判题服务异常」。注释里也写了——多实例部署时必须关掉，
否则另一个实例可能正在判这些记录。

---

## 6. 限流与过载保护

这一节讲清楚：**保护的是资源，不是调用**。两个服务之间没有同步调用，
所以传统熔断（防调用链雪崩）在这里没有用武之地。

### 6.1 消费侧并发：用 MQ 自带的 prefetch，不引框架

```yaml
spring:
  rabbitmq:
    listener:
      simple:
        prefetch: 1
        concurrency: 2
        max-concurrency: 4
```

- `prefetch=1`：一个消费者判完一条才拿下一条，任务不会在实例之间堆得不均
- `concurrency=2`：两个实例 × 2 = 4 个并发判题，正好对齐 `judgeExecutor(max=4)`

**消息队列本身就是流量调节器**，控制消费速率是它的本职工作，不需要额外引限流框架。
实测：RabbitMQ 管理界面显示 `oj.judge.task` 队列 **consumers = 2**。

### 6.2 提交限流：Redis 滑动窗口，按用户

一次判题要占一个 Docker 容器，不限的话一个人就能把判题资源刷爆。

- **按用户不按 IP**：登录才能提交；按 IP 会误伤同一个出口 IP 后面的人
- **滑动窗口不用固定窗口**：固定窗口有临界突刺——第 59 秒打满、第 61 秒又打满，
  实际 2 秒放过了 2 倍的量
- **用 Redis 不用本地内存**：多实例下本地限流的实际配额 = 实例数 × 单机配额，
  加机器就等于放开限流，那是假限流
- **整段 Lua 保证原子**："数一下 → 没超就加一条"分开做会有竞态
- **Redis 挂了就放行**：限流是保护机制，不是必须拦住的门禁

配置：`rate-limit.submit.limit-per-minute`（0 = 不限）

实测（阈值临时调成 3）：

```
第 1~3 次：code=0 通过
第 4~5 次：code=42900 提交太频繁了，每分钟最多 3 次
换一个用户提交：code=0（没被上一个用户连坐）
```

### 6.3 队列堆积：过载保护（异步架构该做的事）

传统熔断保护「调用」，异步架构该保护「堆积」。

队列已经很长时继续往里塞，只会让所有人的等待时间一起变长，最后谁都拿不到结果；
不如让新来的立刻知道"现在忙"。

配置：`judge.max-pending-tasks`（0 = 不启用）

实测（判题服务故意不启动让消息堆积，阈值=2）：

```
第 1、2 次：status=0 等待中（消息进了队列）
第 3、4 次：status=3 系统繁忙，请稍后再试
             errorMessage：当前待判题的提交过多（超过 2 条），请稍等一会儿再提交
```

⚠️ 同样是"查不到就放行"：`RabbitAdmin` 取不到队列信息时放行，
不能因为一次查询失败就把正常提交挡在外面。

### 6.4 为什么没做传统熔断

| 位置 | 需不需要 | 原因 |
|---|---|---|
| 主服务 ↔ 判题服务 | 不需要 | 异步，MQ 已经隔离了故障 |
| 主服务 → Redis | 不需要 | 已有缓存降级 |
| 判题服务 → Docker | **需要**（本次暂缓） | 唯一真正需要保护的同步调用 |

判题 → Docker 的熔断建议**等压测数据出来再定阈值**，
拍脑袋定"失败 5 次就断开"没有说服力，按实测 P99 定才站得住。

---

## 7. 链路追踪

一次判题横跨**两个进程、两次消息传递**，日志散在两个文件里，出问题时对不上号。

```
用户提交(oj-web) → 发 MQ → 判题(oj-judge-service) → 发结果 MQ → oj-web 回写
   ↑                                                              ↑
   同一个 traceId 贯穿全程，grep 一个号就能把整条链路捞出来
```

### 7.1 为什么手写，不上 Micrometer Tracing

Micrometer Tracing（+ Zipkin/Jaeger）是标准答案，但它带来 span 树、采样、
上报服务器一整套。当前要的只是"两份日志能对上"，**手写 MDC + 消息头透传几十行就够了**。

接口形态（MDC key、消息头名 `X-Trace-Id`）已经和标准做法对齐，
将来真需要看 span 瀑布图、接 Jaeger 时迁移成本很低。

代码在 `oj-common` 的 `com.ojjudge.common.trace` 包：

| 类 | 职责 |
|---|---|
| `TraceConstants` | MDC key 与消息头名 |
| `TraceContext` | 生成 / 存取 / 清理（32 位 hex，多实例不碰头） |
| `TraceWebFilter` | HTTP 入口生成或继承 traceId，并写回响应头 |
| `TraceMqConfig` | 生产端写消息头、消费端读出来放 MDC |

### 7.2 ⚠️ 最容易踩的坑：MDC 不跨线程

这是实现时真正卡住的地方，值得单独说：

**traceId 放在 HTTP 请求线程上，但判题走 `@Async` 的线程。`ThreadLocal` 不跨线程，
异步线程里 MDC 是空的** —— 于是它发出去的 MQ 消息头上没有 traceId，
判题服务读不到，整条链路从这之后全是空的。

表现是日志里出现 `[oj-web,]`（逗号后面什么都没有），但响应头里 traceId 是对的。

解法是给线程池加 `TaskDecorator`：**提交任务时快照 MDC，异步线程执行前还原，finally 里清掉**
（线程是池化复用的，不清会串到下一条提交上）。见 `JudgeConfig#mdcTaskDecorator`。

### 7.3 实测：一个号串起四跳

```
15:10:57.950  [oj-web, de6cdd7a…]         判题任务已发出：submitId=80007
15:11:00.599  [oj-judge-service, de6cdd7a…] 清理临时目录失败（沙箱内部）
15:11:00.831  [oj-judge-service, de6cdd7a…] 判题完成：status=WRONG_ANSWER
15:11:00.845  [oj-web, de6cdd7a…]         判题结果已回写：submitId=80007
```

排障时让用户提供响应头里的 `X-Trace-Id`，就能在两个服务的日志里检索到完整链路。

---

## 8. 踩过的坑

| 坑 | 表现 | 解法 |
|---|---|---|
| 本地仓库 Spring Cloud 版本不兼容 | 只有 2023.0.3，配不上 Boot 4.1 | 联网下 2025.1.3 |
| Nacos config 依赖 | 应用起不来 | 暂时注释掉依赖 |
| JDK 序列化被白名单拦 | `SecurityException`，消息无限重试（日志 400 万行） | 换 JSON 转换器 |
| 注入 `ObjectMapper` 失败 | 项目没把它注册成 bean | 自建一个专用于 MQ 的 |
| 判题服务起不来 | `ClassNotFoundException: WebServerInitializedEvent` | Nacos 注册需要端口，
必须带 Web 容器 |
| 端口莫名其妙是 59955 | 环境注入了 `SERVER__PORT` | 显式传 `--server.port` |
| `RabbitAdmin` 注入失败 | Boot 4 不会自动创建它 | 在 MQ 配置里显式声明 @Bean |
| 自签 token 报「未登录」 | 用户 id 在库里不存在，
被认证过滤器查库挡掉 | 测试要用真实存在的 userId |
| `ContainerCustomizer` 找不到 | 它已从 Spring Boot 挪到
`org.springframework.amqp.rabbit.config` | 改 import |
| 日志里 `[oj-web,]` 是空的 | MDC 不跨线程，`@Async` 线程拿不到
traceId | 线程池加 `TaskDecorator` 传递 MDC |
| 测试跑的是旧代码 | 改了代码以为没生效 | 多模块后必须跑 `oj-web/target/*.jar`，
不能再指 `target/classes` |
| Nacos 地址用 WSL IP 连不通 | 8848 不可达 | WSL2 会转发到 localhost，用 localhost |

---

## 9. 面试怎么讲

> 问：你的项目为什么用微服务？
>
> **没有全拆。** 用户、题目、帖子就是普通增删改查，互相调用频繁，
> 拆开只会凭空多出分布式事务和服务治理的成本，收益是负的，所以保持单体。
>
> 只拆了判题，因为它执行不可信代码、CPU 密集、流量独立波动——
> 这三条决定了它必须能独立部署和扩容。
>
> 服务间用消息队列异步通信，因为判题耗时秒级到分钟级，同步调用会超时。
> 判题服务不连业务数据库，需要的数据都随消息带过去，所以它是无状态的，
> 可以随意加实例。判定逻辑整个放在判题服务，它执行完直接给出结论，
> 结果通过消息发回来由主服务落库，这样提交记录始终只有一个写方。

可选的追问答法：

- **"消息丢了怎么办"**：开启 publisher confirm，任务丢了宁可报错；
  判题服务算完不直接写库而是发结果消息，由主服务落库，两边职责清晰
- **"结果一直不回来怎么办"**：主服务有启动恢复，把长时间停在等待中的记录
  标记成判题服务异常，用户重新提交即可（并且这条在多实例时要关掉）
- **"判题服务崩了会怎样"**：消息还在 RabbitMQ 里，重启后继续消费，不会丢
