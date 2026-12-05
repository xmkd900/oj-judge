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
# RabbitMQ（判题任务与结果的通道）—— 只需要这一个
docker run -d --name rabbitmq -p 5672:5672 -p 15672:15672 rabbitmq:3-management
```

**不需要 Nacos。** 早期版本引过它，后来删了 —— 原因见第 5 节。

### 构建与启动

```bash
mvn package -DskipTests

# 判题服务
java -jar oj-judge-service/target/oj-judge-service-0.0.1-SNAPSHOT.jar

# 主服务
java -jar oj-web/target/oj-web-0.0.1-SNAPSHOT.jar
```

也可以用 `docker compose up -d --build` 一把起全套（见根目录 README）。

### 实测：两个判题实例分摊任务（2026-12-04 重跑）

起两个 `oj-judge-service` 实例，队列消费者变成 4（每个实例 `concurrency: 2`），
提交 **40 个**判题任务，测到队列排空：

| 配置 | 判题耗时 | 吞吐 |
|---|---|---|
| 1 实例 | 66.0s | 0.606 题/秒 |
| 2 实例 | 40.5s / 40.1s（两轮） | **0.989 / 0.998 题/秒** |

**两个实例各判了 40 条，分布精确 50/50。**

这就是"独立扩容"能落地的证据：判题服务无状态，想加几个实例就加几个，
RabbitMQ 自动把任务分给它们。比赛时判题量暴涨，就靠多加实例扛。

> 为什么不是 ×2：宿主机 CPU 共享，两个实例的容器池争抢同一批核心。
> ×1.63 说明瓶颈确实在"能并行起多少个沙箱"，也正是拆分要解决的问题。
>
> ⚠️ 多实例时把 `judge.recovery.enabled` 设为 false。

### 为什么删掉了 Nacos（原来接过，后来移除）

早期版本确实引了 Nacos，两个服务也都能注册上去。后来查了一遍代码，
发现**全项目没有任何一行用它**：

```
@FeignClient / @EnableFeignClients / @LoadBalanced / DiscoveryClient
RestTemplate / WebClient          →  全项目 0 引用
```

两个服务之间只通过 RabbitMQ 收发消息，`oj-judge-service` 连一个
`@RestController` 都没有 —— `oj-web` 从来没有"调用"过它。

也就是说注册中心唯一的作用是"在控制台里显示成在线"，零功能收益、
纯运维负担（启动还要多拉一个中间件、多配三个端口）。

原文档里那段"注册中心不是单点故障 / 是为将来加网关准备的"其实已经
说明了问题：**它是为假设中的未来准备的，不是当前架构的一部分。**

#### 删掉之后扩容依然成立

这一点值得单独说，因为它反直觉：

> **水平扩容靠的是队列，不是服务发现。**

`RabbitMQ` 天然把同一个队列上的消息分给所有消费者。多起一个
`oj-judge-service` 进程，它自动成为消费者、自动开始分担任务 ——
不需要任何人告诉它"有哪些实例"、也不需要发现"别的实例在哪"。
实测 2 实例时任务分布精确 50/50（见上一节）。

服务发现只在一种场景下才需要：**一个服务要主动调用另一个服务，
且对方的地址会变**。本项目不存在这种调用。

#### 什么时候该重新引进

不是"永远不需要"，而是"现在不需要"。触发条件很具体：

- 要加 **API 网关**做统一入口 → 网关需要知道后端实例，这时才需要发现
- 要把用户/题目/帖子也拆成独立服务 → 服务间出现远程调用
- 判题要分语言/优先级的多个队列 → 需要一个地方下发路由配置

在那之前，`Spring Cloud` 整套 BOM 都不该出现在 `dependencyManagement` 里。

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
| JDK 序列化被白名单拦 | `SecurityException`，消息无限重试（日志 400 万行） | 换 JSON 转换器 |
| 注入 `ObjectMapper` 失败 | 项目没把它注册成 bean | 自建一个专用于 MQ 的 |
| 端口莫名其妙是 59955 | 环境注入了 `SERVER__PORT` | 显式传 `--server.port` |
| `RabbitAdmin` 注入失败 | Boot 4 不会自动创建它 | 在 MQ 配置里显式声明 @Bean |
| 自签 token 报「未登录」 | 用户 id 在库里不存在，被认证过滤器查库挡掉 | 测试要用真实存在的 userId |
| `ContainerCustomizer` 找不到 | 它已从 Spring Boot 挪到 `org.springframework.amqp.rabbit.config` | 改 import |
| 日志里 `[oj-web,]` 是空的 | MDC 不跨线程，`@Async` 线程拿不到 traceId | 线程池加 `TaskDecorator` 传递 MDC |
| 测试跑的是旧代码 | 改了代码以为没生效 | 多模块后必须跑 `oj-web/target/*.jar`，不能再指 `target/classes` |

### 容器化部署（docker compose）踩的新坑

这几个是 2026-12 加 compose 时才暴露的，**本地 `java -jar` 完全不会出现**，
很值得记：

| 坑 | 表现 | 原因与解法 |
|---|---|---|
| 容器内没有 docker 命令 | `Cannot run program "docker": No such file or directory`，所有提交判「判题服务异常」 | JRE 镜像不带 CLI。Dockerfile 里加 `WITH_DOCKER_CLI` 构建参数装 `docker.io` |
| docker.sock 权限拒绝 | `permission denied while trying to connect to the docker API` | socket 属主 `root:docker`(660)，组 gid 因主机而异。compose 里 `user: "0:0"` |
| 二进制无法执行 | `./cb: Permission denied`，退出码 126，文件明明有 `-rwxr-xr-x` | `/tmp` 是 **tmpfs + noexec**。判题目录改到 `/opt/oj-judge` |
| 池容器里 `/oj` 是空的 | `chdir to cwd "/oj/.warmup-java" failed: no such file` | 用了**命名卷**，daemon 解析成 `/var/lib/docker/volumes/...`，与容器内路径对不上。必须用宿主机真实路径 |
| 非 root 写不进判题目录 | `mkdir: permission denied` / 编译产物写不出 | 宿主目录属主 root、755。代码里 `makeDirWritableForContainer` 放开，顶层目录用 `workdir-init` 一次性容器预建 |
| **宿主机 chmod 在 Windows 上"假成功"** | `go: failed to trim cache: open /ojcache/go-build/trim.txt: permission denied`<br>以及 nobody 写不出 `out_i.txt` / 编译产物 | **见下方专题**。宿主机 `Files.setPosixFilePermissions` 不抛异常、`stat` 甚至显示 777，但容器里看到的仍是 `root:755` |

> 共同点：**沙箱容器是"容器里的容器"**，它看到的路径是 daemon 视角的宿主机路径，
> 不是 judge-service 容器内的路径。理解这一点，上面几个坑都能自己推出来。

#### 专题：为什么"宿主机 chmod"在 Windows 上无效

这是最容易踩、最难查的一类，因为它**不报错**。

读题服务的容器以 `--user 65534`（nobody）运行，而判题目录和工具链缓存目录
都是**宿主机侧建的**，属主 root、权限 755。最初的做法是在 Java 里调：

```java
Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxrwx"));
```

实测结果（同一个目录、同一个镜像）：

```
宿主机 Python os.chmod(p, 0o777)   → 不抛异常，宿主机 stat 显示 777
宿主机 Java setPosixFilePermissions → 同上，"成功"
但容器里 ls -ldn                   → drwxr-xr-x root root   ← 完全没变
容器内 root 执行 chmod 777         → drwxrwxrwx            ← 有效且持久
```

原因：Windows 的 NTFS 没有 POSIX 权限位，bind mount 的属主/权限由
Docker Desktop 的文件共享层统一映射。**宿主机侧的 chmod 根本传不过去**，
而 API 又不会报错，于是变成"看起来修好了、实际没修"。

暴露出两个真实故障：

1. **Go 编译失败**：`failed to trim cache: open /ojcache/go-build/trim.txt: permission denied`
   （Go 编译完会写 trim.txt 维护缓存，写不了就报错，被当成「编译错误」）
2. **判题莫名失败**：`out_0.txt`、`Main.class`、`main` 都写不出来 ——
   用户看到的是「运行错误」，但代码本身完全没问题

修法：**改由容器内以 root 执行 chmod**。起一个一次性 `alpine` 容器，
把目标目录挂进去 `chmod -R a+rwX`，用完即删。

```java
// 用 a+rwX（大写 X）而不是 a+rwx：目录加执行位，普通文件不加
docker run --rm --network=none -v <hostDir>:<containerPath> alpine sh -c "chmod -R a+rwX <containerPath>"
```

两个实现要点：

- **挂载目标目录本身，不是父目录**。判题目录和缓存目录在判题时是两个独立的
  `-v`，只挂父目录的话另一个在容器里根本不存在（会报 `No such file or directory`）。
- **判断是否可信要看操作系统，不能看权限位**。因为 Windows 上 `stat` 会说 777。
  代码里 `isHostChmodTrustworthy()` 直接看 `os.name`：
  Windows/macOS 一律走容器内 chmod；Linux 上宿主机 chmod 是真的，省掉这次开销。

性能取舍：
- 缓存目录修一次就够了（`cacheChmodDone` 标记），它是长期复用的
- 判题目录每次新建，所以每个判题进程第一次判断平台后，后续按结论走

> 这个坑的价值在于：**"操作成功但没效果"比"操作失败"难查得多**。
> 排查时不能只看 API 有没有报错，必须到容器里 `ls -ldn` 看真实权限。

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
