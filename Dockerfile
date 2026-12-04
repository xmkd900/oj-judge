# =============================================================================
# oj-judge 多模块构建
#
# 同一份 Dockerfile 服务两个模块，用 build arg 区分：
#   docker build --build-arg MODULE=oj-web -t oj-web .
#   docker build --build-arg MODULE=oj-judge-service -t oj-judge-service .
#
# 阶段一：在带 Maven 的镜像里编译（不污染最终镜像，体积差一个数量级）
# 阶段二：只拷 jar 进 JRE 镜像运行
# =============================================================================

# ---------------------------------------------------------------- 构建阶段
FROM maven:3.9-eclipse-temurin-21 AS builder

WORKDIR /build

# 先只拷 POM，把依赖层单独缓存起来。
# 这样改代码不会触发重新下载依赖 —— 构建从几分钟降到几十秒。
COPY pom.xml .
COPY oj-common/pom.xml      oj-common/
COPY oj-web/pom.xml         oj-web/
COPY oj-judge-service/pom.xml oj-judge-service/

# -B 批量模式（日志更干净）；-DskipTests 测试在 CI 里单独跑，不打进镜像
RUN mvn -B -q dependency:go-offline -DskipTests || true

# 再拷源码编译
COPY oj-common/src             oj-common/src
COPY oj-web/src                oj-web/src
COPY oj-judge-service/src      oj-judge-service/src

RUN mvn -B -q package -DskipTests

# ---------------------------------------------------------------- 运行阶段
FROM eclipse-temurin:21-jre

ARG MODULE=oj-web
ENV MODULE=${MODULE}

WORKDIR /app

# 从构建阶段拷出对应的 jar
COPY --from=builder /build/${MODULE}/target/${MODULE}-0.0.1-SNAPSHOT.jar /app/app.jar

# ⚠️ 只有判题服务需要 Docker CLI（它要执行 `docker run` 起沙箱容器）。
# oj-web 不执行任何 docker 命令，所以用构建参数控制，避免白白增大多余体积。
#
# 不装会怎样（实测）：容器内报
#   Cannot run program "docker": No such file or directory
# 表现为所有判题退回一次性容器、而一次性容器同样起不来，
# 最终每条提交都判"判题服务异常" —— 排查时极易误判成 Docker socket 权限问题。
ARG WITH_DOCKER_CLI=false
RUN if [ "$WITH_DOCKER_CLI" = "true" ]; then \
      apt-get update \
      && apt-get install -y --no-install-recommends ca-certificates \
      && (apt-get install -y --no-install-recommends docker.io \
          || apt-get install -y --no-install-recommends docker-ce-cli) \
      && rm -rf /var/lib/apt/lists/* \
      && docker --version; \
    fi

# 时区设成东八区：日志时间、Token 过期时间需要和本地一致
ENV TZ=Asia/Shanghai \
    JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Shanghai"

# 默认以非 root 运行 —— 对 oj-web 来说这是正确的做法。
#
# ⚠️ 但 oj-judge-service 例外：它要访问 /var/run/docker.sock 才能起沙箱容器，
# 而那个 socket 的属主是 root:docker（权限 660）。docker 组的 **gid 在不同
# 主机上不一样**（这台是 110，别的机器可能是 999），没法在镜像里写死，
# 所以 compose 里对它单独声明 `user: "0:0"` 并以 root 运行。
#
# 这个取舍可以接受：judge-service 本身不接触业务数据，而它执行用户代码的隔离
# 是在**沙箱容器**里做的（--user nobody / 只读根 / 无网络 / 无 capability），
# 与 judge-service 进程自己的身份无关。生产环境应改用独立判题节点。
RUN groupadd -r oj && useradd -r -g oj oj
USER oj

EXPOSE 8121 8122

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
