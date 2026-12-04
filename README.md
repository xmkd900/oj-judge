# OJ Judge — 在线判题平台

一个把「用户提交的代码真的跑起来、真的判对错」做完整的在线判题系统。
Java 后端（Spring Boot 4 / Java 21）+ Vue 3 前端，判题跑在 Docker 沙箱里。

<table>
<tr><td><b>后端</b></td><td>Spring Boot 4.1 · Java 21 · MyBatis-Plus · Spring Security + JWT</td></tr>
<tr><td><b>中间件</b></td><td>MySQL 8 · Redis · RabbitMQ · MinIO</td></tr>
<tr><td><b>判题</b></td><td>Docker 沙箱（Java / C++ / Go / Python），容器池 + 预热</td></tr>
<tr><td><b>前端</b></td><td>Vue 3 · TypeScript · Arco Design · Monaco Editor · Vite</td></tr>
<tr><td><b>规模</b></td><td>~8,300 行 Java / 117 个类 · ~2,900 行 Vue · 10,895 道题真实数据</td></tr>
</table>

---

## 目录

- [这个项目解决什么问题](#这个项目解决什么问题)
- [架构](#架构)
- [四个值得看的技术点](#四个值得看的技术点)
- [跑起来](#跑起来)（Docker Compose 一键 / 本地运行）
- [功能截图](#功能截图)
- [提交记录的两级设计](#提交记录的两级设计)
- [测试](#测试)（60 项单测 + 31 项端到端）
- [实测数据](#实测数据)（含水平扩容验证）
- [已知局限](#已知局限)

---

## 这个项目解决什么问题

在线判题（Online Judge）的核心难点不在于 CRUD，而在于**安全地执行不可信代码**，
以及在这个前提下让系统在突发流量下不崩。这个项目围绕这两件事做了取舍：

| 问题 | 做法 | 为什么 |
|---|---|---|
| 用户代码是恶意的怎么办 | Docker 容器 + 五层隔离 | 见[沙箱](#1-判题沙箱安全地运行不可信代码) |
| 判题慢，会拖垮网站 | 拆成独立服务 + MQ 异步 | 见[微服务](#2-只拆判题-其余刻意保持单体) |
| 一次比赛流量涨十倍 | 显式背压，宁可快速拒绝 | 见[过载保护](#3-异步解耦--显式背压) |
| 热门题把数据库打爆 | 多级缓存 + 击穿防护 | 见[缓存](#4-缓存一致性而不是缓存) |

---

## 架构

```
┌─────────────────────────────────────────────────────────────────┐
│                        浏览器（Vue 3）                            │
└───────────────────────────┬─────────────────────────────────────┘
                            │ HTTP/JSON + JWT
┌───────────────────────────▼─────────────────────────────────────┐
│  oj-web  :8121                                                   │
│  ┌──────────┬──────────┬──────────┬──────────┬───────────────┐  │
│  │ 用户/认证 │  题目    │  帖子    │ 提交记录 │   判题调度     │  │
│  │ JWT+刷新 │ 多级缓存 │ 点赞分层  │          │  发任务/收结果  │  │
│  └──────────┴──────────┴──────────┴──────────┴───────────────┘  │
└───┬──────────────┬──────────────┬────────────────┬──────────────┘
    │              │              │                │
┌───▼────┐   ┌─────▼─────┐  ┌─────▼─────┐   ┌──────▼─────────────┐
│ MySQL  │   │   Redis   │  │   MinIO   │   │  RabbitMQ          │
│ 业务数据│   │缓存/令牌/ │  │  头像存储 │   │  oj.judge.exchange │
│        │   │限流/计数器│  │           │   │  ├ 任务队列        │
└────────┘   └───────────┘  └───────────┘   │  └ 结果队列        │
                                             └──────┬─────────────┘
                                                    │ 消费任务
                                     ┌──────────────▼─────────────┐
                                     │  oj-judge-service :8122    │
                                     │  只做一件事：跑代码          │
                                     │  ├ 容器池（预热 + 复用）     │
                                     │  ├ Docker 沙箱（五层隔离）   │
                                     │  └ 不连业务数据库            │
                                     └────────────────────────────┘
                                       可水平扩容：多开几个实例，
                                       MQ 自动把任务均摊给它们
```

**没有注册中心。** 两个服务只通过 RabbitMQ 通信，不存在远程调用，
所以不需要服务发现（`@FeignClient` / `DiscoveryClient` 全项目零引用）。
水平扩容靠的是队列天然分摊，不是注册中心 —— 这一点已实测验证，见下方「扩容」。

**消息契约放在 `oj-common`**，两个服务共用同一份定义 —— 各写一份的话，
改了一边忘了另一边，消息会悄悄投丢，而且没有任何编译期提示。

```java
// web → judge
JudgeTaskMessage { submitId, language, code, inputs[], expectedOutputs[], timeLimit, memoryLimit }
// judge → web
JudgeResultMessage { submitId, status, message, time, memory, errorMessage }
```

**判题服务不连数据库。** 判题需要的一切随消息带过来，判完只回一条结果。
落库只有 `oj-web` 一个写方，`question_submit` 表不会出现两个服务同时改一行互相覆盖。
副作用是这个服务完全无状态 —— 想开几个实例就开几个，RabbitMQ 会均匀分发。

---

## 四个值得看的技术点

### 1. 判题沙箱：安全地运行不可信代码

代码在 [`DockerCodeSandbox`](oj-judge-service/src/main/java/com/ojjudge/judge/impl/DockerCodeSandbox.java)
与 [`SandboxHardening`](oj-judge-service/src/main/java/com/ojjudge/judge/impl/SandboxHardening.java)。

安全边界是**叠加**的，不依赖任何单一手段：

| 层 | 参数 | 挡住什么 |
|---|---|---|
| 网络 | `--network=none` | 外连、扫描内网 |
| 内存 | `--memory` / `--memory-swap` | 内存爆炸，超限 OOM kill |
| 进程 | `--pids-limit=512` | fork 炸弹 |
| 身份 | `--user 65534:65534` | 容器内不是 root |
| 文件系统 | `--read-only` + `--tmpfs /tmp` | 篡改镜像内任何文件 |
| 权限 | `--cap-drop=ALL` + `no-new-privileges` | 挂载、改身份、setuid 提权 |

这些都是真的验证过生效的，不是照着文档抄的：

```
$ docker exec oj-pool-... id
uid=65534(nobody) gid=65534(nogroup)

$ docker run --user 65534 --read-only ... sh -c 'touch /etc/pwned'
touch: cannot touch '/etc/pwned': Read-only file system

$ ... sh -c 'su root -c id'
su: Authentication failure
```

**耗时口径是个坑。** 早期用宿主机 `System.currentTimeMillis()` 包住整个
`docker run`，把容器启停的几百毫秒也算进成绩，于是会出现「用时 1450ms / 限制 1000ms」
却判 Accepted 这种自相矛盾的展示。现在耗时由**容器内**打点，只算程序本身，
不含容器生命周期；超时判定也交给容器内的看门狗（`kill -9` → 退出码 137），
宿主机的 `waitFor` 只作兜底，防止容器卡死时判题线程被永久占住。

**137 不等于超时。** SIGKILL 既可能来自看门狗（超时），也可能来自内核 OOM。
两者给用户的指引完全不同，判错会让人朝着错误方向改很久代码。这里踩过两次坑：

1. 一开始按"耗时是否接近时限"判断 —— 实测抓到死循环在 **246ms** 就被 SIGKILL，
   于是被判成「内存超限」，而用户写的就是个死循环。
2. 想改用 stderr 里的 OOM 关键字 —— 但**真实 OOM 时 stderr 往往是空的**
   （内核直接 SIGKILL，进程来不及输出）。

最终用的是**内存峰值**：真 OOM 会冲到容器上限附近（实测 244MB / 256MB 上限），
而超时的死循环只有 9~10MB，差距 20 倍以上。另外还加了耗时脏数据防护 ——
容器复用时 `docker exec` 的时钟基准会跳变，实测出现过 `elapsed = -2467ms`。

验证结果：死循环 8/8 判超时、真 OOM 4/4 判内存超限。

**容器池**把 `docker run`（400~500ms）换成 `docker exec`（几十毫秒）。
预热阶段真的编译并运行一遍 hello world —— 因为容器里的工具链缓存是冷的，
Go 实测冷编译 14 秒、热编译 4 秒。池借不到容器会自动退回一次性容器，
所以池是**纯加速优化**，不是判题的前置依赖。

### 2. 只拆判题，其余刻意保持单体

判题值得拆的三条真实理由：

1. **它跑不可信代码** —— 容器会崩、会被 OOM 杀，不该和主服务同生共死
2. **它 CPU 密集** —— 一次判题几秒到几十秒，和 Web 请求抢资源
3. **流量独立波动** —— 平时没人提交，比赛瞬间十倍，需要能单独加机器

**为什么不拆用户/题目/帖子**：它们就是普通增删改查，之间调用频繁
（题目要查作者、帖子挂在题目下），拆开后一次页面请求变成好几次跨服务调用，
延迟和失败率都上升，还要处理分布式事务。收益是负的。

> 面试时这一段比"我用了微服务"值钱：**说不出"我评估过但决定不拆"，
> 通常意味着微服务是抄来的。**

### 3. 异步解耦 + 显式背压

提交 API 只做「鉴权 → 限流 → 落库 → 发 MQ」，判题完全异步。
压测暴露出这条链路的真实比例：**提交 2,512 QPS vs 判题 2.1 题/秒，差约 1200 倍**
—— 所以异步对这个系统是必需的，不是可选的。

队列堆积时不是无限排队，而是**快速拒绝**（`max-pending-tasks`）。理由：
队列已经很长时继续塞，只会让所有人等待时间一起变长，最后谁都拿不到结果；
不如让新来的立刻知道"现在忙"。

⚠️ 这和熔断不是一回事：熔断保护的是「调用」，这里保护的是「堆积」——
两个服务之间是异步的，没有调用链可断。

**队列深度不能每次提交都去问一次。** 这曾是热路径上的一次完整 AMQP 往返，
实测在堆积场景把 P99 从 127ms 抬到 417~441ms。现在改成
[`JudgeQueueMonitor`](oj-web/src/main/java/com/ojjudge/judge/JudgeQueueMonitor.java)
定时采样 + 本地增量估算，热路径只读内存：

```
估算深度 = 上次采样的真实深度 + 此后发布的任务数 − 此后收到的结果数
```

每次采样都会把增量清零，所以即使某条结果丢了导致增量偏高，
最多错一个采样周期就自动纠正，不会永久漂移。

### 4. 缓存一致性，而不是缓存

「加个 Redis」不是难点，**失效策略**才是。

**两段式缓存**：列表拆成「骨架（总数 + id 顺序）」和「单题详情」两份。
判题每完成一题只失效那一题的详情，列表骨架不受影响（TTL 30 分钟）。
如果合在一起，每次判题回写都会把整个列表缓存清空，命中率归零。

**点赞数从列表缓存里摘出去**。它每次点赞都变，塞进同一个缓存对象的话，
谁点个赞整个列表就得重建。现在它单独放 Redis，`post_thumb` 关系表是最终依据。
实测：并发点赞 4,347 次的同时读列表，Redis misses 增量**正好等于点赞次数**
—— 说明每次点赞只碰自己的计数器，列表缓存一次都没被失效过，命中率 95.3%。

**击穿防护**（[`SingleFlight`](oj-web/src/main/java/com/ojjudge/cache/SingleFlight.java)）：
热点 key 过期瞬间，并发请求会一起发现"缓存没了"然后全部涌向数据库。
用 Redis 分布式锁（Lua 保证原子释放）只放一个线程回源。
不用 `@Cacheable(sync=true)` 的原因：它是**本地锁**，多实例下等于没锁；
而且它不能和 `unless` 同时用，而"帖子太多就不缓存"这条必须保留。

**防穿透**：随机不存在 id 的探测请求，用短 TTL 标记挡住，实测 37,810 次请求
**0 次 MySQL 查询**。

**搜索优化**：原来 `LIKE '%x%'` 前置通配符让索引完全用不上（扫 4,266 行）。
这批题目是 Codeforces 导入的，题号就在标题开头，于是改成前缀优先
`LIKE 'x%'` 走 `idx_title`，完全没命中才退回全模糊。**吞吐 ×20.3，P99 −87.6%**。

---

## 跑起来

### 依赖

- JDK 21（**不是 17**，Maven 默认可能指向 17，注意 `JAVA_HOME`）
- Docker Desktop（判题必需）

### 方式一：Docker Compose（推荐）

一条命令起全部（MySQL / Redis / RabbitMQ / MinIO / 两个服务）：

```bash
# 先拉好判题镜像
docker pull eclipse-temurin:21-jdk gcc:13 golang:1.22-alpine python:3.12-slim

docker compose up -d --build
```

起来之后：

| 入口 | 地址 |
|---|---|
| 接口 | http://localhost:8121 |
| RabbitMQ 控制台 | http://localhost:15672（guest / guest） |
| MinIO 控制台 | http://localhost:9001（minioadmin / minioadmin） |

首次启动会自动建库、建表、建索引（`db-init` 服务）和准备判题目录
（`workdir-init` 服务）。

> ⚠️ **判题服务要挂 Docker socket**。它判题时执行 `docker run` 起沙箱容器，
> 所以镜像里装了 Docker CLI，并挂载 `/var/run/docker.sock`（docker-outside-of-docker）。
> 这让它实际使用**宿主机**的 Docker，因此判题目录用宿主机绝对路径
> `/opt/oj-judge`（两侧路径必须一致）。
>
> 本地开发可以接受，**生产环境应把判题放到独立节点**，而不是和主服务共用 Docker。

### 方式二：本地运行（开发调试用）

中间件自己装，或者用 Docker 单独起：

```bash
docker run -d --name mysql   -p 3306:3306 -e MYSQL_ROOT_PASSWORD=123456 mysql:8.0
docker run -d --name redis   -p 6379:6379 redis:8-alpine
docker run -d --name rabbit  -p 5672:5672 -p 15672:15672 rabbitmq:3-management
docker run -d --name minio   -p 9000:9000 -p 9001:9001 \
  -e MINIO_ROOT_USER=minioadmin -e MINIO_ROOT_PASSWORD=minioadmin minio/minio server /data
```

判题镜像：

```bash
docker pull eclipse-temurin:21-jdk   # Java
docker pull gcc:13                   # C++
docker pull golang:1.22-alpine       # Go
docker pull python:3.12-slim         # Python
```

建库：

```bash
mysql -uroot -p123456 -e "CREATE DATABASE IF NOT EXISTS oj DEFAULT CHARSET utf8mb4"
mysql -uroot -p123456 oj < sql/oj_schema.sql
mysql -uroot -p123456 oj < sql/oj_index.sql
mysql -uroot -p123456 oj < sql/oj_accepted_migration.sql
```

启动：

```bash
export JAVA_HOME=/path/to/jdk-21
mvn clean install -DskipTests

# 终端 1：判题服务（无业务接口，只消费 MQ）
java -jar oj-judge-service/target/oj-judge-service-0.0.1-SNAPSHOT.jar

# 终端 2：主服务
java -jar oj-web/target/oj-web-0.0.1-SNAPSHOT.jar
```

### 前端

```bash
cd frontent-master
yarn install
yarn dev      # http://localhost:8080
```

### 设成管理员

系统里没有管理员时，用户管理页进不去。先正常注册，再：

```sql
UPDATE `user` SET user_role = 'admin' WHERE user_account = '你的账号';
```

然后**重新登录** —— 令牌里的角色是签发时固定的，不重登不会生效。

### 配置

数据库、Redis、RabbitMQ、MinIO 的地址都支持环境变量覆盖
（见 [`application.yml`](oj-web/src/main/resources/application.yml)），
所以同一份 jar 既能连 localhost 也能连容器里的服务名。

**上生产务必换掉** JWT 密钥与数据库密码。

---

## 功能截图

**提交记录列表** —— 显示题目标题（可点击直达题目）、结论、耗时/内存，
最右侧进详情看源码：

![提交记录列表](docs/screenshots/submit-list.png)

**提交详情** —— 判题概况 + 源代码（Monaco 只读，带语法高亮和一键复制）。
代码框高度随内容自适应，短代码不会留一大片空白：

![提交详情](docs/screenshots/submit-detail.png)

报错时会额外给一块详情，并附一句"下一步该干什么"：

![提交详情-长代码](docs/screenshots/submit-detail-long.png)

**越权访问** —— 别人的提交打不开，页面给明确提示，源码不会下发：

![越权提示](docs/screenshots/submit-unauthorized.png)

---

## 提交记录的两级设计

列表和详情是**两个接口**，不是"列表把代码也带回来"：

| | 列表 `list/page` | 详情 `get?id=` |
|---|---|---|
| 题目标题 / 提交者 | ✅ 批量 IN 查询填充 | ✅ |
| 源代码 | ❌ 不返回 | ✅ 本人或管理员 |
| 用途 | 快速扫一遍 | 看这一条到底写了什么 |

**为什么列表不给代码**：一页 10 条代码可能几十 KB，而列表根本用不到。
把"看源码"做成一次主动跳转，列表接口就能保持轻量。

**为什么详情是独立路由而不是弹窗**：几十上百行代码在弹窗里要来回滚，
而且独立 URL（`/question_submit/:id`）可以直接分享/收藏到某一次提交。

权限沿用同一套判断：非本人且非管理员时，后端返回 40101，
且**接口层就把 code 置为 null**（不是靠前端不显示）。

---

## 测试

### 自动化测试（60 项）

```bash
mvn test
```

| 测试 | 项数 | 覆盖什么 |
|---|---|---|
| `JudgeTaskListenerTest` | 12 | 输出比对与状态判定 |
| `JudgeStatusInferenceTest` | 16 | 137 到底是超时还是内存超限 |
| `JudgeQueueMonitorTest` | 9 | 队列估算的边界与 fail-open |
| `RateLimitServiceTest` | 7 | 滑动窗口（真 Redis，含并发抢名额） |
| `SandboxHardeningTest` | 6 | 沙箱安全参数 |
| `SingleFlightTest` | 4 | 击穿防护（真 Redis） |
| `QuestionAcceptedConcurrencyTest` | 3 | `accepted_num` 并发幂等 |
| `AcceptedNumRaceConditionEvidenceTest` | 2 | 对照组：证明旧写法确实会数错 |
| `OjJudgeApplicationTests` | 1 | 上下文加载 |

设计上的两个考量：

- **需要中间件的测试用 `assumeTrue` 而不是硬失败。** 没有 Redis/MySQL 的机器上
  跳过而不是红一片 —— 这样别人 clone 下来能先确认「能不能编译、能过多少」。
  但只要中间件在，它们就真实执行。
- **既要有「修复有效」的测试，也要有「bug 真实存在」的对照组。**
  一个"并发下只加 1"的测试如果本来就不会失败，它证明不了任何事。
  `AcceptedNumRaceConditionEvidenceTest` 把修复前的 check-then-act 原样复现一遍，
  断言它**会**数错，两边的对比才形成证据链。

### 端到端回归（31 项，真实 Docker 判题）

```bash
# 两个服务都起来之后
python oj-web/src/test/resources/e2e_test.py

# 如果服务不在 8121（比如 compose 里映射到别的端口）
E2E_BASE=http://127.0.0.1:18121 python oj-web/src/test/resources/e2e_test.py
```

覆盖注册 / 登录 / 令牌 / 题目 / 提交 / 四种语言真实判题
（AC / WA / CE / TLE / **内存超限与超时的区分** / 危险代码）/ 限流 / 帖子 / 点赞幂等。
判题是真的起容器跑的，不是 mock。

**本地 `java -jar` 和 Docker Compose 两种部署方式都跑过 31/31。**

### 压测

```bash
cd bench
python bench.py --name A --method POST --path "/api/question/list/page/vo" \
  --body '{"current":1,"pageSize":15}' --threads 64 --duration 30 --warmup 8
```

> Git Bash 下必须 `export MSYS_NO_PATHCONV=1`，否则 `/api/...` 会被改写成 Windows 路径。

---

## 实测数据

本机自压（客户端与服务共享 CPU，**绝对值偏保守，看相对差距**）。
数据规模：10,895 道题、约 5.6 万条提交、10,000 帖子、600 用户。

| 场景 | 吞吐 | P50 | P99 |
|---|---|---|---|
| A 题目列表首屏（骨架缓存 + 批量详情全命中） | **1,639 QPS** | 37.4ms | 59.3ms |
| B 热题详情（单题缓存命中） | **4,788 QPS** | 11.7ms | 40.3ms |
| D 标签列表（Redis 缓存） | 4,752 QPS | 11.9ms | 40.2ms |
| E 用户登录（BCrypt 慢哈希） | 168 QPS | 375ms | 585ms |
| F 提交（限流生效） | 1,749 QPS | 16.3ms | **42.8ms** |

几组有说服力的对照：

| 验证 | 结果 |
|---|---|
| 缓存击穿（100 并发同 key） | 实际查库 **1 次**；100 个不同 key → 100 次（证明锁是按 key 的） |
| 防穿透 | 37,810 次随机 id 请求，**0 次 MySQL 查询** |
| 标题搜索前缀优化 | 109 → **2,213 QPS（×20.3）**，P99 371.8 → 46.2ms（−87.6%） |
| 点赞与列表解耦 | 4,347 次点赞期间 misses 增量 = 4,347，列表缓存**一次未失效**，命中率 95.3% |
| 限流精度 | 15 次提交 → 通过 10 / 拒绝 5，正好卡阈值 |
| `accepted_num` 并发 | 20 线程抢同一(题,人) → 计数只 +1；旧写法对照组会多算 |

**BCrypt 的 168 QPS 不是缺陷**：cost 10 单次约 100ms 是安全特性，
说明登录接口必须限流、也不能作为高频接口开放。

### 水平扩容：判题服务 1 → 2 实例

这是"为什么值得拆微服务"最直接的答案。方法：提交**固定 40 个**判题任务，
等队列排空，测总耗时。

| 配置 | 判题耗时 | 吞吐 | 相对提升 |
|---|---|---|---|
| 1 实例 | 66.0s | **0.606 题/秒** | — |
| 2 实例 | 40.5s / 40.1s（两轮） | **0.989 / 0.998 题/秒** | **×1.63** |

**任务分布是精确的 50/50**：双实例期间两个实例各判了 40 条。

> 为什么不是 ×2：宿主机 CPU 是共享的，两个实例的容器池会争抢同一批核心。
> 吞吐接近翻倍说明瓶颈确实在"能并行起多少个沙箱"，这也正是拆分想解决的问题。
>
> 扩容**不需要注册中心** —— 多起一个进程，RabbitMQ 就自动把队列里的任务
> 分给它。这就是删掉 Nacos 之后扩容依然成立的原因。
>
> ⚠️ 多实例时要把 `judge.recovery.enabled` 设为 false，
> 否则一个实例启动时会把另一个正在判的记录标成异常。

---

## 已知局限

诚实列出来，每一条都知道该往哪走：

1. **自压数据的绝对值偏保守** —— 客户端和服务端同机抢 CPU。所以关注场景间的
   相对差距（如命中 vs 未命中），而不是绝对 QPS。
2. **搜索只索引 `title`** —— 不支持搜题面内容。搜标题中间的词仍走全模糊兜底。
   没上 FULLTEXT / ES 是刻意的：题目 99.99% 是英文、总量约 1.1 万行，
   前缀索引已覆盖最高频的搜题号场景，引 ES 会带来双写一致性和同步延迟，属于过度设计。
3. **沙箱黑名单只是第一道廉价过滤** —— 字符串匹配能被绕过（拼字符串、反射）。
   真正的边界是容器，不是黑名单。代码里也这么注释了。
4. **没有 CI** —— 有 Dockerfile 和 compose，但还没有 GitHub Actions。
5. **前端基于开源模板改造** —— 不是从零写的，主要在对接接口和调整交互。
6. **`judge.recovery.enabled` 多实例时必须关掉** —— 另一个实例可能正在判那些记录。
7. **容器池按实例独立** —— 2 个判题实例 = 2 套池（4 语言 × 2 = 8 个容器），
   内存要按实例数翻倍预估。池本身是"用内存换启动延迟"的优化，可关。
8. **HikariCP 默认 10 连接是瓶颈** —— 连发登录（BCrypt 约 100ms/次）会把连接池打满。
   生产需要调 `maximum-pool-size`，或给登录单独限流。
9. **判题服务以 root 运行**（compose 场景）—— 因为它要访问 docker.sock，
   而 docker 组 gid 因主机而异。用户代码的隔离仍在沙箱容器内完成。
   生产应把判题放到独立节点。

---

## 项目结构

```
oj-judge/
├── pom.xml                   父 POM（packaging=pom，只做版本管理）
├── Dockerfile                两阶段构建，MODULE 参数区分两个服务
├── docker-compose.yml        一键启动全套
├── docker-compose.verify.yml 端口偏移的覆盖文件（本机已有中间件时验证用）
├── oj-common/                消息契约 + 共享枚举（两边都要用，且只有这些）
│   └── judge/
│       ├── LanguageEnum      四种语言的镜像/编译/运行命令
│       └── model/JudgeStatus 判题结论
├── oj-web/                   主服务 :8121
│   ├── cache/                多级缓存 + SingleFlight
│   ├── security/             JWT + Refresh Token
│   ├── ratelimit/            滑动窗口限流
│   ├── judge/                判题调度 + 队列监控
│   └── service/Impl/         业务实现
├── oj-judge-service/         判题服务 :8122
│   └── judge/impl/
│       ├── DockerCodeSandbox 沙箱主流程
│       ├── ContainerPool     容器池 + 预热
│       └── SandboxHardening  安全参数（两条创建路径共用）
├── frontent-master/          Vue 3 前端
└── sql/                      建表 / 索引 / 迁移
```

---

## 许可

学习与求职用途。
