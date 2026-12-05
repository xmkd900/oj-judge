package com.ojjudge.judge.impl;

import com.ojjudge.common.ErrorCode;
import com.ojjudge.exception.BusinessException;
import com.ojjudge.judge.CodeSandbox;
import com.ojjudge.judge.JudgeConstant;
import com.ojjudge.judge.LanguageEnum;
import com.ojjudge.judge.impl.ContainerPool.PooledContainer;
import com.ojjudge.judge.model.ExecuteRequest;
import com.ojjudge.judge.model.ExecuteResult;
import com.ojjudge.judge.model.JudgeStatus;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

/**
 * 基于 Docker 容器的代码沙箱。
 *
 * <p>只负责一件事：给一段代码 + 一组输入，跑出每个输入对应的输出、耗时和内存。
 * 它不知道题目、不判定对错 —— 那是 JudgeService 的事。
 *
 * <h3>流程（容器只起 2 次，与用例数无关）</h3>
 * <ol>
 *   <li><b>编译</b>：起一次容器跑编译命令，stderr 落到 compile_error.txt</li>
 *   <li><b>运行</b>：再起一次容器，里面跑生成的 {@code run.sh}，
 *       <b>在一个容器内循环跑完所有用例</b>，每个用例写出
 *       {@code out_i.txt / err_i.txt / exit_i.txt / time_i.txt / mem_i.txt}</li>
 *   <li>宿主机读回这批文件，清理临时目录</li>
 * </ol>
 *
 * <p>之前是「一个用例一个容器」，10 个用例就是 11 次 {@code docker run}，
 * 每次几百毫秒全花在容器启停上。改成一个容器跑完后，启动开销从 N+1 次降到 2 次。
 *
 * <h3>耗时口径（重要）</h3>
 * <p>耗时由<b>容器内</b>用 {@code date} 前后打点算出（见 run.sh），
 * 只统计用户程序本身的运行时间（含 JVM 这类运行时启动开销），
 * <b>不含容器创建/销毁</b>。以前用宿主机 {@code System.currentTimeMillis()}
 * 包住整个 {@code docker run}，把容器启停的几百毫秒也算进成绩，
 * 于是会出现「用时 1450ms / 限制 1000ms」却判 Accepted 这种自相矛盾的展示。
 *
 * <h3>超时判定</h3>
 * <p>由容器内的看门狗负责：到点 {@code kill -9}，退出码 137 即超时。
 * 宿主机的 {@code waitFor} 只作为<b>兜底</b>（预算 = 用例数 × 单用例时限 + buffer），
 * 防止容器卡死时判题线程被永久占住 —— 它不再决定用户是否超时。
 *
 * <p><b>137 不等于一定是超时</b>：内存耗尽被 OOM kill 也是 137。
 * 区分时<b>先看 stderr 里的 OOM 证据</b>（{@link #looksLikeOom}），
 * 没有证据才按"贴着时限"判超时。早期只看耗时（{@code elapsed < perCase*0.9}
 * 就当 OOM），实测会把 246ms 就被杀的死循环误报成"内存超限"。
 *
 * <h3>内存统计</h3>
 * <p>容器内每 20ms 采样一次用户进程的 {@code /proc/<pid>/status} 的 VmHWM
 * （进程峰值 RSS，天然按进程隔离，容器复用也不会串），
 * 取所有用例的最大值。极短的程序可能一次都没采到，
 * 此时兜底读 cgroup 峰值（v2 的 {@code memory.peak} 或 v1 的
 * {@code memory.max_usage_in_bytes}）—— 只在一次性容器模式下可信，
 * 复用容器里它是累计值。
 *
 * <h3>安全边界（叠加，不依赖任何单一手段）</h3>
 * <ul>
 *   <li>{@code --network=none}  禁用网络，防外连 / 扫描内网</li>
 *   <li>{@code --memory}        限制内存，超限被 OOM kill（退出码 137）</li>
 *   <li>{@code --pids-limit}    限制进程数，防 fork 炸弹</li>
 *   <li>{@code --user nobody}   <b>容器内不是 root</b>（见 {@link SandboxHardening}）</li>
 *   <li>{@code --read-only}     根文件系统只读，篡改镜像内任何文件都会失败</li>
 *   <li>{@code --cap-drop=ALL}  丢掉全部 Linux capabilities，无法挂载 / 改身份 / 发原始包</li>
 *   <li>{@code no-new-privileges}  setuid 提权失效（{@code su} / {@code sudo} 都不可用）</li>
 *   <li>容器内看门狗        精确的每用例限时</li>
 *   <li>宿主机侧超时        {@code waitFor} + {@code destroyForcibly} + {@code docker rm -f}</li>
 *   <li>源码黑名单扫描    仅第一道廉价过滤，<b>不能当防线</b></li>
 * </ul>
 *
 * <p>⚠️ 用户代码的工作目录（bind mount 进来的判题目录）<b>必须可写</b>，
 * 编译产物和输出文件都写在那里。{@code --read-only} 只作用于镜像层，不影响它。
 * 这个目录判完即删，生命周期由本类管。
 *
 * <p>⚠️ Windows 上要让 Docker 能挂载判题目录，需在 Docker Desktop 里
 * 开启对应盘符的 File sharing，否则 {@code docker run} 会挂不上卷。
 */
@Service
@Slf4j
public class DockerCodeSandbox implements CodeSandbox {

    /**
     * 容器内挂载点：宿主机的判题根目录挂到这里，每次判题用它的一个子目录。
     */
    static final String MOUNT_POINT = "/oj";

    /**
     * 工具链缓存的容器内挂载点。
     *
     * <p>Go 之类的编译器需要持久化的构建缓存，否则每个新容器都要重编一遍标准库
     * （实测冷 14 秒 / 热 4 秒）。把缓存目录一起挂载就能跨次复用。
     */
    static final String CACHE_MOUNT_POINT = "/ojcache";

    /**
     * 工具链缓存的宿主机目录名，挂在判题根目录下。
     */
    static final String CACHE_DIR_NAME = ".toolchain-cache";

    /**
     * 危险 API 黑名单。
     *
     * ⚠️ 这只是第一道廉价过滤，不是防线。字符串匹配很容易被绕过
     * （拼字符串、反射、Unicode 转义……）。真正的安全边界是容器。
     */
    private static final List<String> DANGEROUS_PATTERNS = List.of(
            // Java
            "Runtime.getRuntime",
            "ProcessBuilder",
            "System.exit",
            "java.io.File",
            "java.nio.file",
            "FileOutputStream",
            "FileInputStream",
            "sun.misc.Unsafe",
            // Python / 通用
            "os.system",
            "subprocess",
            "__import__",
            "shutil.rmtree"
    );

    /**
     * 宿主机侧的兜底宽限（毫秒），叠加在整个运行阶段预算之上。
     *
     * <p>它<b>不是</b>给用户代码的宽限 —— 用户代码的时限由容器内看门狗精确控制。
     * 这里只是留给容器启停、文件读写的余量，防止正常判题被宿主机误杀。
     */
    @Value("${judge.sandbox.timeout-buffer-ms:5000}")
    private long timeoutBufferMs;

    /**
     * 单用例硬超时上限（毫秒），防止题目配了荒谬时限长期占住判题线程。
     */
    @Value("${judge.sandbox.max-time-per-case-ms:10000}")
    private long maxTimePerCaseMs;

    /**
     * 容器内存硬上限（MB）。注意这是<b>运行</b>阶段的默认值，
     * 编译阶段另有一个更宽松的预算（见 {@code compile-memory-mb}）。
     */
    @Value("${judge.sandbox.max-memory-mb:256}")
    private long maxMemoryMb;

    /**
     * 编译阶段的内存上限（MB）。
     *
     * <p>为什么要比运行阶段大：编译器本身的开销和用户程序完全不是一个量级。
     * Go 冷启动时要连着编译一整张标准库依赖图，256MB 会很紧张。
     * 给编译单独一份预算，用户程序的限制该是多少还是多少。
     */
    @Value("${judge.sandbox.compile-memory-mb:512}")
    private long compileMemoryMb;

    /**
     * 容器可用的 CPU 核数上限。
     *
     * <p>限制核数有两个作用：一是防止一个多线程提交把宿主机所有核吃满，
     * 二是让耗时在不同机器上更可比（不然同一份代码在 4 核和 16 核机器上跑出来的
     * 时间可能差一大截）。
     *
     * <p>⚠️ 别以为加了它就能限制 Go 的构建并行度 —— Go 1.22 <b>不读</b> cgroup 的
     * CPU quota，{@code GOMAXPROCS} 依然会等于宿主机核数。
     * 构建并行度是在 {@link LanguageEnum#GO} 的编译命令里显式限制的。
     */
    @Value("${judge.sandbox.max-cpus:1}")
    private double maxCpus;

    /**
     * 容器内进程 + 线程总数上限。
     *
     * <p>这个值数的是 <b>cgroup pids.max 的 task 数，也就是线程也算</b>，不是进程数。
     * 一开始设成 64，结果 Go 完全跑不了：构建会按 host 核数并发 fork 十几个
     * {@code compile}，每个还带若干线程，轻轻松松顶破配额，之后所有 fork 都返回
     * EAGAIN（{@code resource temporarily unavailable}）。
     * 详细的排查过程见 SANDBOX-TUTORIAL.md 第 7 节。
     *
     * <p>放宽到 512 仍然能挡住 fork 炸弹 —— 那种东西是指数级翻倍的，
     * 几毫秒内就会撞到上限。
     */
    @Value("${judge.sandbox.pids-limit:512}")
    private long pidsLimit;

    /**
     * 编译阶段的超时（毫秒）。编译不该受题目时限约束，单独给一个宽松的值。
     */
    @Value("${judge.sandbox.compile-timeout-ms:30000}")
    private long compileTimeoutMs;

    /**
     * 判题临时目录的根。留空则用系统临时目录
     * （Windows 上通常是 {@code C:\Users\...\AppData\Local\Temp}）。
     *
     * <p>想避开 C 盘就填 E 盘路径，比如 {@code E:/oj-judge-tmp}。
     * 这样只需要把 E 盘加进 Docker Desktop 的 File sharing，C 盘不用共享。
     *
     * <p>注意：这里只放<strong>源码和用例输入输出</strong>（几 KB 的临时文件），
     * 判完即删。真正吃磁盘的是 Docker 的镜像和容器本体 —— 那要在
     * Docker Desktop → Settings → Resources → Advanced → Disk image location 里改。
     *
     * <p>容器池会把这个根目录整体挂进常驻容器，所以路径必须是<b>稳定</b>的。
     */
    @Value("${judge.sandbox.work-dir:}")
    private String workDirRoot;

    /**
     * 容器内以哪个用户身份跑用户代码。默认 {@code 65534:65534}（nobody）。
     *
     * <p>留空则不加 {@code --user}，退回镜像默认用户（几乎都是 root）。
     * <b>只在宿主机文件权限不允许 nobody 访问判题目录时才该清空</b> ——
     * 那意味着用户代码以 root 运行，等于放弃了这一层防护。
     */
    @Value("${judge.sandbox.run-as-user:" + SandboxHardening.DEFAULT_RUN_AS_USER + "}")
    private String runAsUser;

    /**
     * 是否把容器根文件系统挂成只读。
     *
     * <p>关掉的理由只有一个：某个镜像的工具链必须写镜像内的固定路径
     * （比如把缓存硬编码到 {@code /usr/lib/...}）。目前四种语言都不需要，
     * 所以默认开着。
     */
    @Value("${judge.sandbox.read-only-rootfs:true}")
    private boolean readOnlyRootfs;

    /**
     * 容器内可写临时区（配合只读根文件系统）。
     *
     * <p>编译器、解释器都会往 {@code /tmp} 写中间文件，没有它只读根就完全跑不动。
     */
    @Value("${judge.sandbox.tmpfs:" + SandboxHardening.DEFAULT_TMPFS + "}")
    private String hardeningTmpfs;

    private final ContainerPool pool;

    /**
     * 缓存目录权限是否已经修正过。
     *
     * <p>修正需要起一个一次性容器，不能每次判题都做。
     * 容器内的 chmod 是持久的（写在挂载目录上），所以成功一次就不用再试。
     *
     * <p>用 {@code volatile}：判题线程池是多线程的，多个线程可能同时走到这里。
     * 即使两个线程都去 chmod 也无害（幂等），但至少要保证可见性，
     * 避免"明明修过了却一直重试"。
     */
    private volatile boolean cacheChmodDone = false;

    /**
     * 宿主机侧的 chmod 是否可信。
     *
     * <p>Linux 上 {@code Files.setPosixFilePermissions} 是真的生效，不必再起容器；
     * Windows + Docker Desktop 上它假成功（宿主机看到 777，容器里仍是 755），
     * 必须额外在容器内 chmod。
     *
     * <p>用 {@code volatile Boolean}：null = 还没判断过。
     * 判一次就够了，之后所有判题按同一个结论走。
     */
    private volatile Boolean hostChmodReliable = null;

    public DockerCodeSandbox(ContainerPool pool) {
        this.pool = pool;
    }

    @Override
    public ExecuteResult execute(ExecuteRequest request) {
        LanguageEnum language = LanguageEnum.of(request.getLanguage());
        if (language == null) {
            return ExecuteResult.fail(JudgeStatus.COMPILE_ERROR,
                "不支持的编程语言：" + request.getLanguage());
        }
        if (containsDangerousCode(request.getCode())) {
            return ExecuteResult.fail(JudgeStatus.DANGEROUS, "代码包含危险操作");
        }

        List<String> inputs = request.getInputs() == null ? List.of() : request.getInputs();
        if (inputs.isEmpty()) {
            // 没有用例不能算通过，否则"空题目"会被误判成 AC
            return ExecuteResult.fail(JudgeStatus.COMPILE_ERROR, "这道题还没有配置判题用例");
        }

        String dirName = "oj-" + UUID.randomUUID().toString().substring(0, 8);
        Path judgeDir = null;
        // 编译和运行复用同一个池容器：借一次、还一次，中间过程共享同一个工作目录
        PooledContainer pooled = pool.borrow(language);
        try {
            judgeDir = createJudgeDir(dirName);
            Files.writeString(judgeDir.resolve(language.getFileName()),
                    nullToEmpty(request.getCode()), StandardCharsets.UTF_8);
            for (int i = 0; i < inputs.size(); i++) {
                Files.writeString(judgeDir.resolve("in_" + i + ".txt"),
                        nullToEmpty(inputs.get(i)), StandardCharsets.UTF_8);
            }
            Files.writeString(judgeDir.resolve("run.sh"),
                    buildRunScript(inputs.size(), perCaseMs(request.getTimeLimit()), language.getRunCommand()),
                    StandardCharsets.UTF_8);
            makeWorldWritable(judgeDir);
            // 工具链缓存是长期复用的挂载目录，宿主机建出来时是 root:755，
            // 容器内的 nobody 写不进去（Go 会报 build cache 初始化失败）。
            // 每次判题都修正一遍，代价可以忽略，换来的是"换台机器也能跑"。
            makeCacheWritable(resolveCacheDir());

            String memory = memoryLimit(request.getMemoryLimit());
            long memoryBytes = memoryLimitBytes(request.getMemoryLimit());
            // 编译和运行用不同的口径：编译器开销远大于用户程序，
            // 拿运行阶段的内存预算去限制编译器，Go 这种要连编标准库的会先把自己饿死
            String compileMemory = compileMemoryMb + "m";

            // 1) 编译
            Outcome compile = exec(language, pooled, dirName,
                    language.getCompileCommand() + " 2> compile_error.txt",
                    compileTimeoutMs, compileMemory);
            if (compile.timedOut()) {
                return ExecuteResult.fail(JudgeStatus.TIME_LIMIT_EXCEEDED, "编译超时");
            }
            // Docker 连不上 ≠ 用户代码有问题。必须先排除，否则会误报成"编译错误"
            if (isDaemonUnavailable(compile.stderr())) {
                return ExecuteResult.fail(JudgeStatus.SYSTEM_ERROR,
                        "判题服务不可用：Docker 守护进程未启动或无法连接。请启动 Docker Desktop 后重试。"
                                + "\n原始错误：" + compile.stderr());
            }
            if (isContainerGone(compile.stderr())) {
                // 池容器在判题过程中没了（被手动删 / Docker 重启过），
                // 销毁它让下次重建，并如实报错 —— 不要伪装成编译错误
                pool.discard(pooled);
                return ExecuteResult.fail(JudgeStatus.SYSTEM_ERROR,
                        "判题容器异常退出，请重试。\n原始错误：" + compile.stderr());
            }
            if (compile.exitCode() != 0) {
                return ExecuteResult.fail(JudgeStatus.COMPILE_ERROR,
                        readIfExists(judgeDir.resolve("compile_error.txt")) + compile.stderr());
            }

            // 2) 运行：一个容器跑完所有用例
            long perCase = perCaseMs(request.getTimeLimit());
            long runBudget = perCase * (long) inputs.size() + timeoutBufferMs;
            Outcome run = exec(language, pooled, dirName, "sh run.sh", runBudget, memory);

            if (isDaemonUnavailable(run.stderr())) {
                return ExecuteResult.fail(JudgeStatus.SYSTEM_ERROR,
                        "判题服务不可用：Docker 守护进程未启动或无法连接。\n原始错误：" + run.stderr());
            }
            if (isContainerGone(run.stderr())) {
                pool.discard(pooled);
                return ExecuteResult.fail(JudgeStatus.SYSTEM_ERROR,
                        "判题容器异常退出，请重试。\n原始错误：" + run.stderr());
            }

            // 3) 读回每个用例的产物
            List<String> outputs = new ArrayList<>();
            List<Long> times = new ArrayList<>();
            long peakMemory = 0;
            for (int i = 0; i < inputs.size(); i++) {
                String exitFile = readIfExists(judgeDir.resolve("exit_" + i + ".txt"));
                if (exitFile.isBlank()) {
                    // 连退出码都没写出来：容器被兜底预算杀掉了，确实太慢
                    return ExecuteResult.fail(run.timedOut()
                            ? JudgeStatus.TIME_LIMIT_EXCEEDED : JudgeStatus.SYSTEM_ERROR,
                            run.timedOut() ? "运行超时" : "判题容器未产出结果，请重试");
                }
                int exit = (int) parseLong(exitFile, -1);
                long elapsed = parseLong(readIfExists(judgeDir.resolve("time_" + i + ".txt")), 0);
                long mem = parseLong(readIfExists(judgeDir.resolve("mem_" + i + ".txt")), 0);
                peakMemory = Math.max(peakMemory, mem);
                times.add(elapsed);
                outputs.add(readIfExists(judgeDir.resolve("out_" + i + ".txt")));

                if (exit != 0) {
                    String err = readIfExists(judgeDir.resolve("err_" + i + ".txt"));
                    // 137 = 128 + SIGKILL。看门狗超时和容器 OOM 都会产生它，
                    // 必须区分清楚 —— 两者给用户的指引完全不同。
                    //
                    // ⚠️ 判据不能只看耗时，也不能只看 stderr：
                    //   1. 只看耗时（早期做法：elapsed < perCase*0.9 就当 OOM）会误判 ——
                    //      实测死循环在某些情况下 246ms 就被 SIGKILL，被判成"内存超限"。
                    //   2. 只看 stderr 也不可靠 —— <b>真实 OOM 时 stderr 往往是空的</b>
                    //      （内核直接 SIGKILL，进程来不及输出任何东西）。
                    //
                    // 可靠的信号是<b>内存峰值</b>：真 OOM 会冲到容器上限附近
                    // （实测 244MB / 256MB 上限），而超时的死循环只有 9~10MB。
                    boolean nearMemoryCeiling = nearMemoryCeiling(mem, memoryBytes);

                    if (exit == 137 && (looksLikeOom(err) || nearMemoryCeiling)) {
                        return ExecuteResult.fail(JudgeStatus.MEMORY_LIMIT_EXCEEDED,
                                "内存超出限制（峰值 " + (mem / 1024 / 1024) + " MB，上限 "
                                        + (memoryBytes / 1024 / 1024) + " MB）"
                                        + (err.isBlank() ? "" : "\n" + truncate(err, 500)));
                    }
                    if (exit == 137) {
                        // 耗时异常（负数 / 0）说明计时本身出了问题。
                        // 实测遇到过 elapsed = -2467ms：容器复用时 docker exec 的
                        // 时钟基准会跳变，导致 end - start 为负。
                        // 这种时候唯一的合理结论是"没跑完就被杀了"，也就是超时 ——
                        // 绝不能因为脏数据判成别的结论。
                        if (!isSaneElapsed(elapsed)) {
                            log.warn("用例 {} 计时异常（elapsed={}ms），按超时处理", i, elapsed);
                            return ExecuteResult.fail(JudgeStatus.TIME_LIMIT_EXCEEDED,
                                    "运行超时（计时异常，已按超时处理）");
                        }
                        // 跑到接近时限才被杀 → 超时
                        if (elapsed >= perCase * 0.5) {
                            return ExecuteResult.fail(JudgeStatus.TIME_LIMIT_EXCEEDED,
                                    "运行超时（单个用例上限 " + perCase + " ms）");
                        }
                        // 既没有 OOM 迹象、又远早于时限被杀：无法归因，如实上报
                        log.warn("用例 {} 在 {}ms 被 SIGKILL，无 OOM 迹象且远早于时限 {}ms，"
                                + "按系统异常上报（峰值 {}B）", i, elapsed, perCase, mem);
                        return ExecuteResult.fail(JudgeStatus.SYSTEM_ERROR,
                                "判题进程被意外终止（耗时 " + elapsed + "ms，远早于时限）"
                                        + (err.isBlank() ? "" : "\n" + truncate(err, 500)));
                    }
                    return ExecuteResult.fail(JudgeStatus.RUNTIME_ERROR, truncate(err, 1000));
                }
            }

            // 采样一次都没命中（程序太短）时，用 cgroup 峰值兜底。
            // 复用容器里这个值是累计的，不能信，所以只在一次性容器模式下用。
            if (peakMemory <= 0 && pooled == null) {
                peakMemory = parseLong(readIfExists(judgeDir.resolve("cg_mem.txt")), 0);
            }
            // 内存超限但程序正常退出：容器没 OOM 不代表没超题目限制
            if (peakMemory > 0 && memoryBytes > 0 && peakMemory > memoryBytes) {
                return failed(JudgeStatus.MEMORY_LIMIT_EXCEEDED,
                        "内存超出限制（峰值 " + (peakMemory / 1024 / 1024) + " MB，上限 "
                                + (memoryBytes / 1024 / 1024) + " MB）",
                        outputs, times, peakMemory);
            }

            return ExecuteResult.success(outputs, times, peakMemory > 0 ? peakMemory : null, 0);
        } catch (IOException e) {
            log.error("沙箱执行失败", e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "判题服务异常");
        } catch (InterruptedException e) {
            // 被中断时要把中断状态补回去，否则上层（线程池 / 容器）感知不到
            Thread.currentThread().interrupt();
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "判题被中断");
        } finally {
            if (judgeDir != null) {
                // 复用容器时先在容器里删（容器里是 root，权限一定够），
                // 再从宿主机删一遍兜底
                if (pooled != null) {
                    removeInContainer(pooled.name(), MOUNT_POINT + "/" + dirName);
                }
                deleteDirectory(judgeDir);
            }
            pool.release(pooled);
        }
    }

    // ------------------------------------------------------------------ 脚本

    /**
     * 生成容器内批量跑用例的脚本。
     *
     * <p>为什么不直接在 Java 里循环 {@code docker run}：那样容器启停开销会乘以用例数。
     * 把循环放进容器，启动成本就只付一次。
     *
     * <p>为什么用看门狗而不是 {@code timeout} 命令：三个镜像的 {@code timeout}
     * 语法不一致 —— {@code golang:1.22-alpine} 是 busybox（只支持整数秒 {@code -t}），
     * 另外两个是 GNU coreutils（支持小数秒）。用 shell 自己实现，
     * 三个镜像行为完全一致，还能顺便把内存采样做了。
     *
     * @param caseCount   用例数
     * @param perCaseMs   单用例时限（毫秒）
     * @param runCommand  语言对应的运行命令，使用相对路径（如 {@code java -cp . Main}）
     */
    private String buildRunScript(int caseCount, long perCaseMs, String runCommand) {
        return """
                #!/bin/sh
                # 判题运行脚本：在单个容器内依次跑完所有用例。
                # 每个用例：后台启动用户程序 → 后台看门狗到点 SIGKILL → 采样内存 → 记耗时与退出码。
                COUNT=__COUNT__

                # busybox 的 date 可能不支持 %N（纳秒），退化到秒级 —— 精度差但不会算出垃圾值
                case "$(date +%s%N 2>/dev/null)" in
                  ''|*[!0-9]*) NS=0 ;;
                  *) NS=1 ;;
                esac

                # 采样间隔；不支持小数 sleep 的 busybox 退化成 1 秒，
                # 此时看门狗也只能按整秒计时（向上取整，宁可宽松也不误杀）
                if sleep 0.05 2>/dev/null; then
                  TICK=0.05
                  LIMIT_S=__LIMIT_S__
                else
                  TICK=1
                  LIMIT_S=__LIMIT_S_CEIL__
                fi

                now_ms() {
                  if [ "$NS" = "1" ]; then
                    echo $(( $(date +%s%N) / 1000000 ))
                  else
                    echo $(( $(date +%s) * 1000 ))
                  fi
                }

                i=0
                while [ "$i" -lt "$COUNT" ]; do
                  start=$(now_ms)
                  __RUN_CMD__ < "in_$i.txt" > "out_$i.txt" 2> "err_$i.txt" &
                  pid=$!
                  # 看门狗：到点直接 SIGKILL。
                  # 为什么不在下面那个轮询里反复调 date 判超时：每次 date 都是一次
                  # fork/exec，塞在 50ms 一轮的循环里会抢用户程序的 CPU，
                  # 把本来一两百毫秒的程序拖成几百毫秒 —— 反而更不准。
                  ( sleep "$LIMIT_S"; kill -9 "$pid" 2>/dev/null ) &
                  wd=$!
                  peak=0
                  while kill -0 "$pid" 2>/dev/null; do
                    v=$(awk '/VmHWM/{print $2}' "/proc/$pid/status" 2>/dev/null)
                    if [ -n "$v" ] && [ "$v" -gt "$peak" ] 2>/dev/null; then peak=$v; fi
                    sleep "$TICK"
                  done
                  wait "$pid" 2>/dev/null
                  rc=$?
                  kill "$wd" 2>/dev/null
                  echo "$rc" > "exit_$i.txt"
                  echo $(( $(now_ms) - start )) > "time_$i.txt"
                  echo $(( peak * 1024 )) > "mem_$i.txt"
                  i=$((i + 1))
                done

                # cgroup 峰值兜底：程序可能在采样间隔内就跑完了，VmHWM 一次都没采到
                cg=0
                if [ -f /sys/fs/cgroup/memory.peak ]; then
                  cg=$(cat /sys/fs/cgroup/memory.peak 2>/dev/null)
                elif [ -f /sys/fs/cgroup/memory/memory.max_usage_in_bytes ]; then
                  cg=$(cat /sys/fs/cgroup/memory/memory.max_usage_in_bytes 2>/dev/null)
                fi
                echo "${cg:-0}" > cg_mem.txt
                """
                .replace("__COUNT__", String.valueOf(caseCount))
                .replace("__LIMIT_S__", secondsLiteral(perCaseMs))
                .replace("__LIMIT_S_CEIL__", String.valueOf((perCaseMs + 999) / 1000))
                .replace("__RUN_CMD__", runCommand);
    }

    /**
     * 毫秒 → {@code sleep} 认得的秒数字面量。
     *
     * <pre>
     *   1000 -> "1"     1500 -> "1.5"     2000 -> "2"
     * </pre>
     */
    private static String secondsLiteral(long ms) {
        if (ms % 1000 == 0) {
            return String.valueOf(ms / 1000);
        }
        return String.format(Locale.ROOT, "%.3f", ms / 1000.0)
                .replaceAll("0+$", "");
    }

    // ------------------------------------------------------------------ 执行

    /**
     * 在容器里执行一条命令：优先用借来的池容器（{@code docker exec}），
     * 否则起一次性容器（{@code docker run --rm}）。
     *
     * <p>命令以 {@code sh -c} 形式传进去，工作目录是本次判题的子目录，
     * 所以脚本里可以直接用相对路径。
     */
    private Outcome exec(LanguageEnum language, PooledContainer pooled, String dirName,
                         String command, long budgetMs, String memory)
            throws IOException, InterruptedException {
        String workDir = MOUNT_POINT + "/" + dirName;
        if (pooled != null) {
            return dockerExec(pooled.name(), workDir, command, budgetMs);
        }
        return dockerRun(language, workDir, command, budgetMs, memory);
    }

    /**
     * 容器资源限制参数（内存 / 换页 / 进程数 / CPU）。
     *
     * <p>和 {@link SandboxHardening} 分开：那边是"安全边界"，这边是"公平性与稳定性"。
     * 两件事的取舍依据不同，混在一起以后想调哪一个都得先读懂另一个。
     */
    private List<String> resourceArgs(String memory) {
        return List.of(
                "--memory=" + memory,
                "--memory-swap=" + memory,
                "--pids-limit=" + pidsLimit,
                "--cpus=" + maxCpus);
    }

    /**
     * 一次性容器：跑完即销毁（{@code --rm}）。
     *
     * <p>参数用 List 传给 ProcessBuilder，<b>不做字符串拼接</b> ——
     * 这样宿主机 shell 不会把命令里的引号、分号当成语法解释。
     */
    private Outcome dockerRun(LanguageEnum language, String workDir, String command,
                              long budgetMs, String memory)
            throws IOException, InterruptedException {
        String containerName = "oj-judge-" + UUID.randomUUID().toString().substring(0, 8);

        // 资源限制 + 安全加固。两者的顺序无所谓，但必须都在镜像名之前 ——
        // docker 把镜像名之后的一切都当作用户命令。
        List<String> args = new ArrayList<>(List.of("docker", "run", "--rm"));
        args.addAll(resourceArgs(memory));
        args.addAll(SandboxHardening.args(
                runAsUser, readOnlyRootfs, hardeningTmpfs, true));
        args.addAll(List.of(
                "--name", containerName,
                "-v", mountArg(resolveRoot(), MOUNT_POINT),
                "-v", mountArg(resolveCacheDir(), CACHE_MOUNT_POINT),
                "-w", workDir,
                // HOME 指向可写临时区：工具链会往 $HOME 写配置和缓存，
                // 指到 /tmp 才不会在只读根文件系统上失败
                "-e", "HOME=/tmp",
                language.getImage(),
                "sh", "-c", command));

        Process process = new ProcessBuilder(args).start();

        // 没有 stdin 要喂（用例输入是文件），直接关掉，避免某些镜像一直等输入
        try (OutputStream os = process.getOutputStream()) {
            os.close();
        }

        boolean finished = process.waitFor(budgetMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            // destroyForcibly 只能杀掉 docker CLI 这一层，容器未必跟着退出，
            // 所以还要 docker rm -f 兜底
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            forceRemove(containerName);
            return Outcome.timeout();
        }
        return Outcome.done(process.exitValue(),
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8),
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /**
     * 在常驻容器里执行（{@code docker exec}），省掉容器创建/销毁的开销。
     *
     * <p>注意 {@code docker exec} 没法再设 {@code --memory} 等参数，
     * 那些限制在池容器创建时就定好了。
     */
    private Outcome dockerExec(String containerName, String workDir, String command, long budgetMs)
            throws IOException, InterruptedException {
        Process process = new ProcessBuilder("docker", "exec",
                        "-w", workDir,
                        containerName,
                        "sh", "-c", command)
                .start();

        try (OutputStream os = process.getOutputStream()) {
            os.close();
        }

        boolean finished = process.waitFor(budgetMs, TimeUnit.MILLISECONDS);
        if (!finished) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
            return Outcome.timeout();
        }
        return Outcome.done(process.exitValue(),
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8),
                new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    // ------------------------------------------------------------------ 目录

    /**
     * 计时值是否可信。
     *
     * <p>容器复用时 {@code docker exec} 的时钟基准会跳变，{@code end - start}
     * 可能算出负数（实测 {@code -2467ms}）。脏的耗时不能拿去做任何判断 ——
     * 它会让"接近时限"的比较全部失效，最终把超时错报成服务故障。
     */
    static boolean isSaneElapsed(long elapsedMs) {
        return elapsedMs > 0;
    }

    /**
     * 内存峰值是否接近容器上限 —— 真 OOM 的可靠信号。
     *
     * <h3>为什么用这个而不是 stderr</h3>
     * <p>实测数据：
     * <ul>
     *   <li>真 OOM（持续分配）：{@code peak_kb=244608}，即 239MB / 256MB 上限，
     *       耗时 555ms，<b>stderr 完全是空的</b> —— 内核直接 SIGKILL，来不及输出</li>
     *   <li>死循环超时：{@code mem≈9.4~10MB}，耗时贴着时限</li>
     * </ul>
     * 两者的内存差距有 20 倍以上，比"耗时是否接近时限"可靠得多。
     *
     * <p>取 75% 作阈值：既覆盖"刚好顶到上限"的情况，又不会把正常程序
     * （通常几 MB 到几十 MB）误判成 OOM。
     *
     * @param peakBytes  实测峰值内存（字节），0 或负数表示没采样到
     * @param limitBytes 题目配置的内存上限（字节），0 表示没配
     * @return 有数据且达到上限的 75% 以上
     */
    static boolean nearMemoryCeiling(long peakBytes, long limitBytes) {
        if (peakBytes <= 0 || limitBytes <= 0) {
            return false;       // 没有可信数据就不下这个结论
        }
        return peakBytes * 4 >= limitBytes * 3;
    }

    /**
     * stderr 里有没有**真正的内存耗尽证据**。
     *
     * <p>为什么要看证据而不是只看退出码 + 耗时：SIGKILL(137) 只说明"被强杀"，
     * 不等于"内存超限"。实测遇到过死循环在 246ms 就被 SIGKILL 的情况
     * （容器内存压力下内核挑了个进程杀掉），按"远早于时限 = OOM"的老判据
     * 会把它误报成内存超限，而用户写的是个死循环 —— 两种结论对用户是完全不同的指引。
     *
     * <p>这些关键字来自各运行时真实的 OOM 表现：
     * <ul>
     *   <li>{@code Killed} / {@code Out of memory} —— 内核 OOM killer 与 cgroup 的提示</li>
     *   <li>{@code MemoryError} —— Python</li>
     *   <li>{@code std::bad_alloc} / {@code Cannot allocate memory} —— C++ / 系统调用</li>
     *   <li>{@code OutOfMemoryError} —— JVM</li>
     *   <li>{@code cannot allocate memory} / {@code runtime: out of memory} —— Go</li>
     * </ul>
     */
    static boolean looksLikeOom(String err) {
        if (err == null || err.isBlank()) {
            return false;
        }
        String lower = err.toLowerCase(Locale.ROOT);
        return OOM_MARKERS.stream().anyMatch(lower::contains);
    }

    /**
     * 内存耗尽的 stderr 特征（统一小写后匹配）。
     *
     * <p>⚠️ 刻意<b>不放</b>泛化的 {@code killed}：它太宽，任何包含这个词的
     * 用户输出都会命中，等于把判据变成"只要 stderr 里出现 killed 就算 OOM"。
     * 只保留真正指向内存耗尽的具体写法。
     */
    private static final List<String> OOM_MARKERS = List.of(
            "out of memory",
            "outofmemoryerror",
            "memoryerror",
            "bad_alloc",
            "cannot allocate memory",
            "oom-kill"
    );

    /**
     * 建一个本次判题专用的子目录（在判题根目录下）。
     *
     * <p>⚠️ 这里除了建子目录，还必须<b>把根目录本身</b>放开写权限。
     *
     * <p>根目录（{@code /oj}，即宿主机侧的判题根）是宿主机进程建的，
     * 属主通常是 root、权限 755。容器内是 {@code nobody}，于是：
     * <ul>
     *   <li>宿主机侧建好子目录没问题（宿主机进程有权限）</li>
     *   <li>但容器内写<b>根目录下</b>的东西就失败 —— C++ 的
     *       {@code g++ -o main} 若落在根目录、或需要在根下建缓存，会报
     *       {@code run.sh: ./main: Permission denied}</li>
     * </ul>
     *
     * <p>这个错误会被报成「运行错误」，看起来像用户的程序有问题 ——
     * 实测在容器化部署时才暴露，本地 docker run 反而是好的（因为本地宿主机
     * 与容器共享同一套属主关系）。
     */
    private Path createJudgeDir(String dirName) throws IOException {
        Path root = resolveRoot();
        // 根目录对容器内非 root 用户可写/可进入，它只包含判题的临时文件与缓存
        makeDirWritableForContainer(root);
        return Files.createDirectories(root.resolve(dirName));
    }

    /**
     * 把本次判题目录里已有的文件放开写权限，供容器内的非 root 用户使用。
     *
     * <h3>为什么需要这一步</h3>
     * <p>容器现在以 {@code --user 65534}（nobody）运行，而判题目录是<b>宿主机</b>这边
     * 建的 —— 在 Windows/Docker Desktop 上它通常表现为 root 拥有、755 权限。
     * 于是 nobody 能读、但<b>不能写</b>，表现为：
     * <ul>
     *   <li>Python 报 {@code Permission denied: '__pycache__/main.pyc'}</li>
     *   <li>C++ 写不出 {@code main}、Java 写不出 {@code Main.class}</li>
     *   <li>更隐蔽的：{@code out_0.txt} 写不出来，判题结果莫名其妙变成运行错误</li>
     * </ul>
     *
     * <p>这些错误看起来都像"用户代码有问题"，实际是权限配置问题 —— 必须由沙箱负责，
     * 不能让用户去猜。
     *
     * <h3>为什么用「所有人可写」而不是改属主</h3>
     * <p>改属主需要宿主机侧知道容器内的 uid/gid 映射，而 Docker Desktop 的
     * 文件共享层并不可靠地支持这一点；{@code setPosixFilePermissions} 在 NTFS 上也常被忽略。
     *
     * <p>放开到 {@code rwxrwxrwx} 看起来粗，但<b>这个目录的生命周期只有一次判题</b>，
     * 判完立即删除，里面只有用户自己的源码、本次的用例输入、以及输出文件 ——
     * 没有任何"别人的东西"可被篡改。真正的隔离边界是容器（只读根 + 无网络 + 无 capability），
     * 不是这个临时目录的权限位。
     *
     * <p>⚠️ 只对<b>已存在</b>的文件生效。容器运行期新建的文件（{@code out_i.txt} 等）
     * 由容器内进程自己创建，属主就是那个 uid，不需要额外处理。
     */
    private void makeWorldWritable(Path dir) {
        // 宿主机侧先试一次（Linux 上这就是全部所需，成本为零）
        setPermissionsQuietly(dir, "rwxrwxrwx");
        try (Stream<Path> files = Files.list(dir)) {
            files.forEach(file -> setPermissionsQuietly(file, "rw-rw-rw-"));
        } catch (Exception e) {
            log.debug("宿主机侧放开判题目录权限失败：{}", dir, e);
        }

        // ⚠️ Windows + Docker Desktop 上宿主机 chmod 是「假成功」：
        // 不抛异常、stat 甚至显示 777，但容器里看到的仍是 root:755，
        // nobody 于是写不了 out_i.txt 和编译产物，表现为判题莫名变成「运行错误」。
        //
        // 判题目录是每次判题新建的，不能像缓存那样"只做一次"，
        // 但也不能每次判题都起一个 docker run（那要几百毫秒，正好抵消容器池的收益）。
        //
        // 折中：**判一次宿主机 chmod 是否可信，记下来**。
        // Linux 上可信 → 之后一次容器都不起；Windows 上不可信 → 之后每次都走容器内修正。
        if (hostChmodReliable == null) {
            hostChmodReliable = isHostChmodTrustworthy(dir);
        }
        if (Boolean.FALSE.equals(hostChmodReliable)) {
            chmodPathInContainer(dir, MOUNT_POINT + "/" + dir.getFileName());
        }
    }

    /**
     * 宿主机侧的 chmod 在这个平台上是否可信。
     *
     * <p><b>不能只看宿主机 stat</b>：Windows 的 NTFS 没有 POSIX 权限位，
     * {@code setPosixFilePermissions} 不抛异常，宿主机 {@code stat} 甚至显示 777，
     * 但容器里看到的仍是 {@code drwxr-xr-x root root}。
     *
     * <p>所以判断依据是<b>操作系统</b>而不是权限位本身：
     * <ul>
     *   <li>非 Windows（Linux/macOS）→ 可信。macOS 的 Docker Desktop 也有类似
     *       映射问题，但它至少支持 POSIX 权限位，行为比 Windows 好得多；
     *       为稳妥起见 macOS 也当作不可信。</li>
     *   <li>Windows → 一律不可信，必须走容器内 chmod。</li>
     * </ul>
     *
     * <p>这个判断只在进程内第一次判题时做一次，之后按结论走。
     */
    private boolean isHostChmodTrustworthy(Path probeDir) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac")) {
            log.info("当前系统是 {}，宿主机 chmod 对挂载目录不可靠，将在容器内修正权限", os);
            return false;
        }
        // Linux：宿主机 chmod 真的生效，验证一次即可
        boolean ok = isWorldWritable(probeDir);
        if (!ok) {
            log.warn("宿主机 chmod 未生效（目录仍非 777），改在容器内修正：{}", probeDir);
        }
        return ok;
    }

    /**
     * 让工具链缓存目录对容器内的非 root 用户可写。
     *
     * <h3>为什么这个目录也必须处理</h3>
     * <p>它是从宿主机挂进去的（{@code /ojcache}），由<b>宿主机侧</b>创建，
     * 通常是 root 拥有、755。容器以 {@code nobody} 运行时：
     * <pre>
     *   go: failed to trim cache: open /ojcache/go-build/trim.txt: permission denied
     *   go: failed to initialize build cache at /ojcache/go-build:
     *       mkdir /ojcache/go-build: permission denied
     * </pre>
     * 这个错误发生在**编译阶段**，会被报成「编译错误」——
     * 用户会以为是自己的代码有问题，而实际上代码完全没问题。
     *
     * <h3>⚠️ 关键：必须由<b>容器内</b>执行 chmod，宿主机侧改不动</h3>
     * <p>这是踩过的坑。原本这里用 Java 的 {@code Files.setPosixFilePermissions}
     * 在宿主机侧 chmod，在 Windows + Docker Desktop 上会<b>假成功</b>：
     * <ul>
     *   <li>{@code os.chmod(path, 0o777)} 不抛异常，宿主机 {@code stat} 甚至显示 777</li>
     *   <li>但容器里看到的仍然是 {@code drwxr-xr-x root root}</li>
     * </ul>
     * 原因是 Windows 的 NTFS 没有 POSIX 权限位，bind mount 的属主/权限由
     * Docker Desktop 的文件共享层统一映射，宿主机侧的 chmod 传不过去。
     *
     * <p>实测对比（同一个目录，同一个容器镜像）：
     * <pre>
     *   宿主机 chmod 777  → 容器里仍 drwxr-xr-x root root   ← 无效
     *   容器内 chmod 777  → 容器里 drwxrwxrwx             ← 有效且持久
     * </pre>
     * 所以这里改成用一个一次性 root 容器进去 chmod。代价是每次判题多一次
     * {@code docker run}，但只在缓存目录需要修正时才会触发。
     *
     * <p>与判题目录不同：这个缓存目录是<b>长期复用</b>的，Go 会在里面建
     * 两层哈希目录 + trim.txt，所以除了目录本身，已有内容也要一并放开。
     */
    private void makeCacheWritable(Path cacheDir) {
        if (cacheDir == null) {
            return;
        }
        // 宿主机侧仍然试一次（Linux 上这样是够的，能省掉一次 docker run）
        setPermissionsQuietly(cacheDir, "rwxrwxrwx");

        // 已经成功修正过一次就不再重复 —— 每次判题都起一个 docker run 太浪费。
        // 缓存目录是长期复用的，修正一次就一直有效（容器内 chmod 是持久的）。
        // 只有进程重启或目录被重建时才需要再做一次。
        if (cacheChmodDone) {
            return;
        }
        if (hostChmodReliable == null) {
            hostChmodReliable = isHostChmodTrustworthy(cacheDir);
        }
        // 宿主机 chmod 可信（Linux）且真的生效 → 到此为止
        if (Boolean.TRUE.equals(hostChmodReliable) && isWorldWritable(cacheDir)) {
            cacheChmodDone = true;
            return;
        }
        cacheChmodDone = chmodInContainer(cacheDir);
    }

    /**
     * 让缓存目录在<b>容器内</b>变成可写。
     *
     * <p>起一个一次性 root 容器（镜像用 alpine，最轻），
     * 把判题根目录挂进去，递归 chmod。完成后容器自动删除。
     *
     * <p>为什么用 root：挂进来的目录属主是 root，只有 root 能改它的权限位。
     * 这里不是执行用户代码，不存在安全风险 —— 用户代码仍然在
     * {@code --user nobody} 的沙箱里跑。
     *
     * @return true 表示修正成功（后续不必再试）
     */
    private boolean chmodInContainer(Path cacheDir) {
        return chmodPathInContainer(cacheDir, CACHE_MOUNT_POINT);
    }

    /**
     * 起一个一次性 root 容器，对某个挂载路径递归放开权限。
     *
     * <p>这是「宿主机 chmod 在 Windows 上无效」的通用解法。判题目录和
     * 工具链缓存目录都会用到它，所以抽成一个方法。
     *
     * <p>要点：
     * <ul>
     *   <li>挂载<b>目标目录本身</b>，不是父目录 —— 判题目录和缓存目录在
     *       判题时是两个独立的 {@code -v}，只挂父目录的话另一个看不到。</li>
     *   <li>用 {@code a+rwX}（大写 X）而不是 {@code a+rwx}：目录加执行位、
     *       普通文件不加。放开到"可执行"既没必要也容易让人误会。</li>
     *   <li>用 root：挂进来的目录属主是 root，只有 root 能改权限位。
     *       这里不执行用户代码，用户代码仍在 {@code --user nobody} 的沙箱里跑。</li>
     * </ul>
     *
     * @param hostDir     宿主机侧的目录
     * @param containerPath 该目录在容器内的挂载点
     * @return true 表示修正成功
     */
    private boolean chmodPathInContainer(Path hostDir, String containerPath) {
        return chmodPathInContainerStatic(hostDir, containerPath);
    }

    /**
     * 静态版本：供 {@link ContainerPool} 复用（它没有沙箱实例）。
     *
     * <p>实现与实例方法完全一致，只是抽成静态以便共用 ——
     * 两条创建路径必须用同一份逻辑，否则会悄悄分叉。
     */
    static boolean chmodPathInContainerStatic(Path hostDir, String containerPath) {
        final String image = "alpine";
        try {
            Process process = new ProcessBuilder(
                    "docker", "run", "--rm",
                    "--network=none",
                    "-v", mountArgStatic(hostDir, containerPath),
                    image,
                    "sh", "-c",
                    "chmod -R a+rwX " + containerPath)
                    .redirectErrorStream(true)
                    .start();
            if (!process.waitFor(60, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                log.warn("容器内修正权限超时：{}", containerPath);
                return false;
            }
            String output = new String(process.getInputStream().readAllBytes(),
                    StandardCharsets.UTF_8).trim();
            if (process.exitValue() != 0) {
                log.warn("容器内修正权限失败：{} → {}。"
                        + "如果持续出现，请先执行 docker pull alpine",
                        containerPath, output);
                return false;
            }
            log.debug("已在容器内放开权限：{}", containerPath);
            return true;
        } catch (Exception e) {
            log.warn("容器内修正权限失败：{}", containerPath, e);
            return false;
        }
    }

    /**
     * 静态版本的挂载路径转换（{@link #mountArg} 是实例方法）。
     */
    private static String mountArgStatic(Path hostPath, String target) {
        String path = hostPath.toString().replace('\\', '/');
        if (path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':') {
            return "/" + Character.toLowerCase(path.charAt(0)) + path.substring(2) + ":" + target;
        }
        return path + ":" + target;
    }

    /**
     * 宿主机侧这个目录是否已经是「所有人可写」。
     *
     * <p>注意：Windows 上这个判断可能返回 true 而容器里其实不是 777 ——
     * 所以它只能用来"省掉一次 docker run"，不能当作容器内权限的依据。
     * 真正的兜底是下面 {@link #chmodInContainer} 里那次 chmod，
     * 以及 Go 自己写失败时的重试（见 LanguageEnum.GO 的注释）。
     */
    private boolean isWorldWritable(Path dir) {
        try {
            var perms = Files.getPosixFilePermissions(dir);
            return perms.contains(java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE);
        } catch (Exception e) {
            // 拿不到 POSIX 权限（Windows）→ 当作"不确定"，返回 false 走容器内修正
            return false;
        }
    }

    /**
     * 尽力设置 POSIX 权限，失败只记 debug。
     *
     * <p>Windows 上这一步通常是空操作（会被忽略），但 Docker Desktop 的文件共享层
     * 会把挂载点统一映射成可写，所以两边行为都能跑通。
     */
    private void setPermissionsQuietly(Path path, String perms) {
        makeWritableByContainer(path, perms);
    }

    /**
     * 让某个目录可以被<b>容器内的非 root 用户</b>读写。
     *
     * <p>包级可见：{@link ContainerPool} 建池容器时也要用它（池容器挂的是同一个根目录）。
     * 两条创建路径必须保持同一口径，否则会出现"池容器能用、一次性容器不能用"
     * 这种极难排查的不一致。
     *
     * @param path  目录
     * @param perms POSIX 权限串，如 {@code rwxrwxrwx}
     */
    static void makeWritableByContainer(Path path, String perms) {
        try {
            Files.setPosixFilePermissions(path,
                    java.nio.file.attribute.PosixFilePermissions.fromString(perms));
        } catch (UnsupportedOperationException | IOException e) {
            log.debug("设置权限位被忽略（正常，Windows 上如此）：{}", path);
        }
    }

    /**
     * 把目录放开到容器内非 root 用户可读写（目录 rwxrwxrwx）。
     *
     * <p>为什么"所有人可写"可以接受：这些目录里只有用户自己的源码、本次用例、
     * 输出文件以及工具链缓存，判完就删或只是缓存。真正的隔离边界是容器
     * （只读根 + 无网络 + 无 capability），不是这几个目录的权限位。
     */
    static void makeDirWritableForContainer(Path path) {
        if (path == null) {
            return;
        }
        makeWritableByContainer(path, "rwxrwxrwx");
    }

    /**
     * 确保某个目录能被容器内的非 root 用户读写（宿主机 + 容器内两层）。
     *
     * <p>包级可见：{@link ContainerPool} 建池容器时也要用 —— 池容器挂的是同一个根目录，
     * 两条创建路径必须保持同一口径，否则会出现"池容器能用、一次性容器不能用"
     * 这种极难排查的不一致。
     *
     * <p>为什么需要"两层"：宿主机侧 chmod 在 Linux 上够了，但在 Windows +
     * Docker Desktop 上是<b>假成功</b>（不报错、stat 显示 777，容器里仍是 root:755）。
     * 所以只要平台不可信，就再进容器用 root chmod 一次。
     *
     * @param hostDir       宿主机侧目录
     * @param containerPath 该目录在容器内的挂载点
     */
    static void ensureWritableForContainer(Path hostDir, String containerPath) {
        if (hostDir == null) {
            return;
        }
        makeWritableByContainer(hostDir, "rwxrwxrwx");

        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win") || os.contains("mac")) {
            // 平台不可信：直接在容器内修正
            chmodPathInContainerStatic(hostDir, containerPath);
        }
        // Linux 上宿主机 chmod 是真的生效，不必多起一个容器
    }

    /**
     * 判题根目录。配了 {@code judge.sandbox.work-dir} 就用它，
     * 否则用系统临时目录下的 {@code oj-judge} 子目录。
     *
     * <p>容器池在创建时把这个目录整体挂进容器，所以每次判题只需建子目录，
     * 不需要重新挂载。
     *
     * 为什么不能直接用系统临时目录当根：挂进去的东西用户代码全都看得见、
     * 也写得动。用临时目录本身当根等于把用户 Temp 下的其它文件一并暴露给提交的代码，
     * 而那本来是不该被看到的。专门开一层 {@code oj-judge} 子目录，
     * 暴露面就只剩下判题自己的文件。
     */
    private Path resolveRoot() throws IOException {
        Path root = StringUtils.hasText(workDirRoot)
                ? Paths.get(workDirRoot.trim())
                : Paths.get(System.getProperty("java.io.tmpdir"), "oj-judge");
        Files.createDirectories(root);
        return root;
    }

    /**
     * 工具链缓存目录（宿主机侧）。放在判题根目录下，跟着根目录一起已经在
     * Docker Desktop 的 File sharing 里，不需要再额外共享盘符。
     */
    private Path resolveCacheDir() throws IOException {
        Path cache = resolveRoot().resolve(CACHE_DIR_NAME);
        if (!Files.exists(cache)) {
            Files.createDirectories(cache);
        }
        return cache;
    }

    /**
     * 把宿主机路径转成 {@code docker -v} 认得的形式。
     *
     * <p>Windows 上是 {@code C:\...} 或 {@code E:\...}。Docker Desktop 虽然也接受
     * {@code C:\...}，但统一转成 POSIX 风格 {@code /c/...} 更稳
     * （反斜杠在各种 shell / 工具链里容易被吃掉一层转义）。
     *
     * <pre>
     *   E:\oj-judge-tmp  ->  /e/oj-judge-tmp:/oj
     *   /tmp             ->  /tmp:/oj              （Linux 原样）
     * </pre>
     */
    private String mountArg(Path hostPath, String target) {
        String path = hostPath.toString().replace('\\', '/');
        if (path.length() >= 2 && Character.isLetter(path.charAt(0)) && path.charAt(1) == ':') {
            return "/" + Character.toLowerCase(path.charAt(0)) + path.substring(2) + ":" + target;
        }
        return path + ":" + target;
    }

    /**
     * 在容器里删掉本次判题目录。
     *
     * <p>容器里是 root，删除一定成功；宿主机侧再删一遍作为兜底。
     * 复用容器必须清干净，否则上一次判题的残留会留给下一次。
     */
    private void removeInContainer(String containerName, String path) {
        try {
            Process process = new ProcessBuilder("docker", "exec", containerName, "rm", "-rf", path)
                    .redirectErrorStream(true)
                    .start();
            process.waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("清理容器内判题目录失败：{}", path);
        }
    }

    /**
     * 递归删除临时目录
     */
    private void deleteDirectory(Path dir) {
        if (dir == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    log.warn("删除临时文件失败：{}", path);
                }
            });
        } catch (IOException e) {
            log.warn("清理临时目录失败：{}", dir);
        }
    }

    // ------------------------------------------------------------------ 判定辅助

    /**
     * stderr 里出现这些字样，说明根本不是用户代码的问题，
     * 而是 <strong>Docker 守护进程本身不可用</strong>（Docker Desktop 没启动、被退出、正在重启）。
     *
     * <p>为什么必须识别：不识别的话，这种情况会被当成"编译失败"返回
     * {@code 编译错误} —— 用户看到的是"你的代码编译不过"，
     * 于是反复检查自己的代码，而真实原因是环境没起来。误导性极强。
     */
    private static final List<String> DAEMON_UNAVAILABLE_MARKERS = List.of(
            "Cannot connect to the Docker daemon",
            "failed to connect to the docker API",
            "dockerDesktopLinuxEngine",
            "docker_engine",
            "Is the docker daemon running",
            "error during connect"
    );

    /**
     * 池容器在判题过程中消失（被手动删除、Docker 重启）时 docker 报的错。
     */
    private static final List<String> CONTAINER_GONE_MARKERS = List.of(
            "No such container",
            "is not running",
            "container not found"
    );

    private boolean isDaemonUnavailable(String stderr) {
        return matches(stderr, DAEMON_UNAVAILABLE_MARKERS);
    }

    private boolean isContainerGone(String stderr) {
        return matches(stderr, CONTAINER_GONE_MARKERS);
    }

    private boolean matches(String stderr, List<String> markers) {
        if (stderr == null || stderr.isBlank()) {
            return false;
        }
        return markers.stream().anyMatch(stderr::contains);
    }

    /**
     * 单用例时限（毫秒）：取题目配置，夹在 [1s, 硬上限] 之间。
     *
     * <p>下限 1s 是刻意的：耗时口径把 JVM 启动（约 150ms）算进用户时间，
     * 若允许题目配成 300ms 这类值，Java 提交将永远不可能通过。
     * 宁可放宽，也不要产生"怎么都过不了"的题目。
     */
    private long perCaseMs(Long timeLimit) {
        if (timeLimit == null || timeLimit <= 0) {
            return JudgeConstant.DEFAULT_TIME_LIMIT;
        }
        return Math.min(Math.max(timeLimit, 1000L), maxTimePerCaseMs);
    }

    /**
     * 容器内存上限：题目配置（字节）换算成 MB，再夹在 [16MB, 硬上限] 之间。
     */
    private String memoryLimit(Long bytes) {
        if (bytes == null || bytes <= 0) {
            return maxMemoryMb + "m";
        }
        long mb = (long) Math.ceil(bytes / 1024.0 / 1024.0);
        return Math.max(16, Math.min(mb, maxMemoryMb)) + "m";
    }

    /**
     * 题目配置的内存上限（字节），用于实测峰值超限判定。
     */
    private long memoryLimitBytes(Long bytes) {
        if (bytes == null || bytes <= 0) {
            return JudgeConstant.DEFAULT_MEMORY_LIMIT;
        }
        return Math.min(bytes, maxMemoryMb * 1024 * 1024L);
    }

    /**
     * 源码里是否命中危险 API 黑名单
     */
    private boolean containsDangerousCode(String code) {
        if (code == null || code.isBlank()) {
            return false;
        }
        return DANGEROUS_PATTERNS.stream().anyMatch(code::contains);
    }

    /**
     * 兜底删容器：超时强杀时容器不一定跟着退出，必须显式清理，否则会残留。
     */
    private void forceRemove(String containerName) {
        try {
            Process process = new ProcessBuilder("docker", "rm", "-f", containerName)
                    .redirectErrorStream(true)
                    .start();
            process.waitFor(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("清理容器失败：{}", containerName);
        }
    }

    private String readIfExists(Path file) {
        try {
            if (Files.exists(file)) {
                return Files.readString(file, StandardCharsets.UTF_8);
            }
        } catch (IOException e) {
            log.warn("读取沙箱输出失败：{}", file.getFileName());
        }
        return "";
    }

    private long parseLong(String text, long fallback) {
        try {
            return Long.parseLong(text.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * 截断过长的错误输出。
     */
    private static String truncate(String text, int max) {
        if (text == null) {
            return "";
        }
        return text.length() <= max ? text : text.substring(0, max) + "...（已截断）";
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /**
     * 带上已经跑出来的部分数据再判失败，
     * 这样前端仍能看到耗时/内存，而不是一片空白。
     */
    private static ExecuteResult failed(JudgeStatus status, String message,
                                        List<String> outputs, List<Long> times, Long memory) {
        ExecuteResult result = ExecuteResult.success(outputs, times, memory, null);
        result.setStatus(status);
        result.setErrorMessage(message);
        return result;
    }

    /**
     * 容器执行结果。
     *
     * @param exitCode  退出码，null 表示超时被杀
     * @param stdout   容器内程序打印到 stdout 的内容
     * @param stderr   容器 stderr（docker 自身报错也在这里）
     * @param timedOut 是否超时
     */
    private record Outcome(Integer exitCode, String stdout, String stderr, boolean timedOut) {

        static Outcome timeout() {
            return new Outcome(null, "", "", true);
        }

        static Outcome done(Integer exitCode, String stdout, String stderr) {
            return new Outcome(exitCode, stdout, stderr, false);
        }
    }
}
