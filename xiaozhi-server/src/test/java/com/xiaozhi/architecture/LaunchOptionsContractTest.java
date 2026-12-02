package com.xiaozhi.architecture;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 镜像与 bin 启动脚本的 JVM 参数只写在 bin/jvm 下的参数文件里，启动命令只引用它。
 */
class LaunchOptionsContractTest {

    private static final List<String> SERVICES = List.of("xiaozhi-server", "xiaozhi-dialogue");

    /** 启动命令里内联的 JVM 参数 */
    private static final Pattern INLINE_JVM_OPTION = Pattern.compile("\\bjava\\b[^\\n]*\\s-(X|D)\\w");

    @Test
    void everyServiceHasAnOptionsFile() throws IOException {
        for (String service : SERVICES) {
            Path options = root().resolve("bin/jvm/" + service + ".options");
            assertThat(options).as(service + " 的参数文件").exists();
            assertThat(Files.readString(options)).contains("-Xmx", "-Djava.library.path=lib");
        }
    }

    @Test
    void theImageLaunchesWithTheOptionsFile() throws IOException {
        String dockerfile = Files.readString(root().resolve("Dockerfile-server"));
        for (String service : SERVICES) {
            assertThat(dockerfile)
                .contains("COPY bin/jvm/" + service + ".options /app/" + service + ".options")
                .contains("java @/app/" + service + ".options -jar /app/" + service + ".jar");
        }
        assertThat(INLINE_JVM_OPTION.matcher(dockerfile).find()).as("镜像启动命令里内联了 JVM 参数").isFalse();
    }

    @Test
    void theBinScriptsLaunchWithTheOptionsFile() throws IOException {
        String sh = Files.readString(root().resolve("bin/_common.sh"));
        String ps1 = Files.readString(root().resolve("bin/_common.ps1"));

        assertThat(sh).contains("@\"$ROOT_DIR/bin/jvm/$name.options\"").doesNotContain("-Djava.library.path");
        assertThat(ps1).contains("bin\\jvm\\$Name.options").doesNotContain("-Djava.library.path");
    }

    /** surefire 的工作目录是模块根；从仓库根跑时就在当前目录 */
    private static Path root() {
        Path parent = Paths.get("..");
        return Files.exists(parent.resolve("Dockerfile-server")) ? parent : Paths.get(".");
    }
}
