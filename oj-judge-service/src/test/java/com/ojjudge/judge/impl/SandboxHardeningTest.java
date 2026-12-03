package com.ojjudge.judge.impl;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 容器安全参数的单元测试。
 *
 * <p>这些断言看起来很啰嗦（"参数里有没有这一项"），但它们防的是一类
 * <b>静默的安全退化</b>：
 * <ul>
 *   <li>有人重构时把 {@code --user} 挪走了，容器重新以 root 跑，而<b>功能完全正常</b>，
 *       测试、冒烟、压测全都发现不了</li>
 *   <li>新加一种语言、新加一条创建路径，只抄了资源限制忘了安全参数</li>
 * </ul>
 *
 * <p>这类问题只会在出事时暴露，所以必须由断言钉住。
 */
class SandboxHardeningTest {

    private static List<String> hardened() {
        return SandboxHardening.args(
                SandboxHardening.DEFAULT_RUN_AS_USER, true, SandboxHardening.DEFAULT_TMPFS, true);
    }

    private static boolean contains(List<String> args, String value) {
        return args.contains(value);
    }

    // ------------------------------------------------------------------ 默认加固

    @Test
    @DisplayName("默认参数包含全部四道防线")
    void defaultArgsCoverAllLayers() {
        List<String> args = hardened();

        // 1) 不以 root 运行
        assertThat(contains(args, "--user")).isTrue();
        assertThat(contains(args, "65534:65534")).isTrue();

        // 2) 根文件系统只读
        assertThat(contains(args, "--read-only")).isTrue();

        // 3) 丢掉全部 capability
        assertThat(contains(args, "--cap-drop=ALL")).isTrue();

        // 4) 禁止 setuid 提权
        assertThat(args).anyMatch(arg -> arg.startsWith("--security-opt=no-new-privileges"));

        // 5) 无网络
        assertThat(contains(args, "--network=none")).isTrue();
    }

    @Test
    @DisplayName("只读根文件系统必须配一个可写 tmpfs，否则编译器写不了临时文件")
    void readOnlyRootAlwaysShipsWritableTmpfs() {
        List<String> args = hardened();

        int tmpfsIndex = args.indexOf("--tmpfs");
        assertThat(tmpfsIndex).as("--tmpfs 必须存在").isGreaterThanOrEqualTo(0);
        assertThat(args.get(tmpfsIndex + 1)).startsWith("/tmp");
    }

    @Test
    @DisplayName("参数值是成对出现的，没有漏值 —— 漏值会让 docker 把下一个参数当成值吃掉")
    void valuesArePaired() {
        List<String> args = hardened();

        assertThat(args.indexOf("--user")).isNotEqualTo(-1);
        assertThat(args).doesNotContain("--user--read-only");
        // --user 后面必须紧跟一个非 -- 开头的值
        String userValue = args.get(args.indexOf("--user") + 1);
        assertThat(userValue).doesNotStartWith("--").contains(":");
    }

    // ------------------------------------------------------------------ 边界

    @Test
    @DisplayName("run-as-user 留空时不加 --user（宿主机权限不允许时的逃生阀）")
    void blankUserOmitsFlag() {
        List<String> args = SandboxHardening.args("", true,
                SandboxHardening.DEFAULT_TMPFS, true);

        assertThat(contains(args, "--user")).isFalse();
        // 但其它三层不能因此消失
        assertThat(contains(args, "--read-only")).isTrue();
        assertThat(contains(args, "--cap-drop=ALL")).isTrue();
    }

    @Test
    @DisplayName("关掉只读根文件系统时，capability 与提权防护仍然生效")
    void capabilitiesSurviveReadOnlyOff() {
        List<String> args = SandboxHardening.args(
                SandboxHardening.DEFAULT_RUN_AS_USER, false, null, true);

        assertThat(contains(args, "--read-only")).isFalse();
        assertThat(contains(args, "--tmpfs")).isFalse();
        // 这两条是独立的一层，不该跟着 --read-only 一起开关
        assertThat(contains(args, "--cap-drop=ALL")).isTrue();
        assertThat(contains(args, "--user")).isTrue();
    }

    @Test
    @DisplayName("网络开关可独立控制（预热镜像时需要临时放开）")
    void networkFlagIsIndependent() {
        assertThat(contains(SandboxHardening.args("nobody", true, "/tmp:rw", false),
                "--network=none")).isFalse();
        assertThat(contains(SandboxHardening.args("nobody", true, "/tmp:rw", true),
                "--network=none")).isTrue();
    }
}
