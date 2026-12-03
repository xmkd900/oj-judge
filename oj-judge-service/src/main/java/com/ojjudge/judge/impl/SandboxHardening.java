package com.ojjudge.judge.impl;

import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * 容器安全参数。
 *
 * <h3>为什么单独一个类</h3>
 * <p>一次性容器（{@link DockerCodeSandbox}）和常驻池容器（{@link ContainerPool}）
 * 是两条不同的创建路径。安全参数如果各写一份，改了一边忘了另一边，
 * 就会留下一个"看起来加固过、其实有个口子"的容器 —— 这种不一致没有任何编译期提示，
 * 只能靠人眼，而人眼一定会漏。所以这里只有一份定义，两边都调它。
 *
 * <h3>这一组参数各自挡住什么</h3>
 * <table border="1">
 *   <tr><th>参数</th><th>挡住什么</th></tr>
 *   <tr><td>{@code --user 65534:65534}</td>
 *       <td>容器内不是 root。用户代码即使拿到 shell，也动不了任何属主为 root 的东西，
 *           更不能通过 {@code /proc} 或设备节点做提权的前提操作。</td></tr>
 *   <tr><td>{@code --read-only}</td>
 *       <td>根文件系统只读。改写 {@code /etc/passwd}、往 {@code /bin} 里塞东西、
 *           篡改镜像自带的工具链，全部失败。</td></tr>
 *   <tr><td>{@code --cap-drop=ALL}</td>
 *       <td>丢掉 Linux capabilities。没有 {@code CAP_SYS_ADMIN}（挂载）、
 *           没有 {@code CAP_NET_RAW}（原始套接字）、没有 {@code CAP_SETUID}（改身份）。
 *           注意：Docker 默认给的 14 个 capability 里就包含这几项，
 *           不显式丢弃它们就还在。</td></tr>
 *   <tr><td>{@code --security-opt=no-new-privileges}</td>
 *       <td>禁止通过 setuid / setgid 二进制提权。{@code su}、{@code sudo}、
 *           {@code ping} 这类带 s 位的程序都失效。</td></tr>
 *   <tr><td>{@code --tmpfs /tmp}</td>
 *       <td>配合只读根：给一个可写的临时区（编译器、解释器都要写临时文件），
 *           同时它是内存盘、容量受限，写满了也只影响本次判题。</td></tr>
 * </table>
 *
 * <p>网络、内存、进程数、CPU 这些由调用方各自传（因为池容器的取值口径不同），
 * 不在这个类里。
 *
 * <h3>⚠️ 用户代码的工作目录必须是可写的</h3>
 * <p>{@code --read-only} 只作用于镜像层，bind mount 进来的判题目录不受影响 ——
 * 这是必须的，因为用户的 {@code .class} / 可编译产物 / 输出文件都写在那里。
 * 这个目录的生命周期由沙箱管，判完即删。
 */
final class SandboxHardening {

    /**
     * 容器内使用的 uid/gid（65534 = nobody/nogroup）。
     *
     * <p>为什么是 nobody 而不是随便一个数：这个 uid 在所有主流发行版里都存在、
     * 且不持有任何资源，是"陌生人"的通用表达。
     */
    static final String DEFAULT_RUN_AS_USER = "65534:65534";

    /**
     * 容器内可写临时区的大小上限。
     *
     * <p>给 512MB 是因为 Go 的链接器、GCC 的汇编阶段都会往 {@code /tmp} 写中间产物，
     * 256MB 在稍大一点的程序上会顶到上限（表现为莫名其妙的 "No space left on device"）。
     * 它是 tmpfs，写多少占多少内存，不会预先占满。
     */
    static final String DEFAULT_TMPFS = "/tmp:rw,size=512m,noexec,nosuid";

    private SandboxHardening() {
    }

    /**
     * 生成一组加固参数。
     *
     * @param runAsUser         {@code --user} 的取值；空则不加（退回镜像默认用户，
     *                          通常是 root —— 只在宿主机文件权限不允许时作为逃生阀）
     * @param readOnlyRootfs    是否只读根文件系统
     * @param tmpfs             容器内可写临时区，格式 {@code /容器路径:选项}
     * @param networkDisabled   是否禁用网络
     * @return 可直接拼进 {@code docker run} / {@code docker create} 的参数列表
     */
    static List<String> args(String runAsUser, boolean readOnlyRootfs, String tmpfs,
                             boolean networkDisabled) {
        List<String> args = new ArrayList<>();

        if (StringUtils.hasText(runAsUser)) {
            args.add("--user");
            args.add(runAsUser.trim());
        }

        if (readOnlyRootfs) {
            args.add("--read-only");
            if (StringUtils.hasText(tmpfs)) {
                args.add("--tmpfs");
                args.add(tmpfs.trim());
            }
        }

        // 无论根文件系统是否只读，都丢掉 capability、禁止提权。
        // 这两条与 --read-only 是独立的两层，不该捆在一起开关。
        args.add("--cap-drop=ALL");
        args.add("--security-opt=no-new-privileges");

        if (networkDisabled) {
            args.add("--network=none");
        }
        return args;
    }
}
