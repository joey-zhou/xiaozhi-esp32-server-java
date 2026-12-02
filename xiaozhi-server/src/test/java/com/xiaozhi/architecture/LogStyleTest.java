package com.xiaozhi.architecture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 日志模板用中文、不带表情；catch 里的 warn/error 把异常对象作为最后一个参数，
 * 已知良性异常降到 debug/info 时才可以只打 message。
 */
class LogStyleTest {

    private static final List<String> MODULES = List.of(
        "xiaozhi-common", "xiaozhi-service", "xiaozhi-ai", "xiaozhi-dialogue", "xiaozhi-server");

    private static final Pattern LOG_TEMPLATE =
        Pattern.compile("\\blog\\.(?:trace|debug|info|warn|error)\\(\\s*\"((?:[^\"\\\\]|\\\\.)*)\"");
    private static final Pattern HAN = Pattern.compile("\\p{IsHan}");
    private static final Pattern EMOJI = Pattern.compile("[\\x{2600}-\\x{27BF}\\x{1F300}-\\x{1FAFF}]");
    private static final Pattern CATCH = Pattern.compile("catch\\s*\\(\\s*(?:final\\s+)?[\\w.|\\s]+?\\s(\\w+)\\s*\\)\\s*\\{");
    private static final Pattern WARN_OR_ERROR = Pattern.compile("\\blog\\.(?:warn|error)\\(");

    private static Map<String, String> sources;

    @BeforeAll
    static void readSources() throws IOException {
        sources = new LinkedHashMap<>();
        for (String module : MODULES) {
            Path root = moduleRoot(module).resolve("src/main/java");
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                    sources.put(module + "/" + root.relativize(file), Files.readString(file));
                }
            }
        }
    }

    @Test
    void logTemplatesAreChineseWithoutEmoji() {
        int templates = 0;
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            Matcher matcher = LOG_TEMPLATE.matcher(source.getValue());
            while (matcher.find()) {
                templates++;
                if (!isChineseWithoutEmoji(matcher.group(1))) {
                    offenders.add(source.getKey() + ": " + matcher.group(1));
                }
            }
        }
        assertThat(templates).as("扫到的日志模板").isGreaterThan(400);
        assertThat(offenders).isEmpty();
    }

    @Test
    void warnAndErrorInCatchKeepTheException() {
        List<String> offenders = new ArrayList<>();
        for (Map.Entry<String, String> source : sources.entrySet()) {
            offenders.addAll(messageOnlyLogs(source.getValue()).stream().map(call -> source.getKey() + ": " + call).toList());
        }
        assertThat(sources).as("扫到的源文件").hasSizeGreaterThan(400);
        assertThat(offenders).isEmpty();
    }

    @Test
    void theChecksCatchKnownViolations() {
        assertThat(isChineseWithoutEmoji("Created model: {}")).isFalse();
        assertThat(isChineseWithoutEmoji("❌ 解析失败")).isFalse();
        assertThat(isChineseWithoutEmoji("解析失败: {}")).isTrue();

        String code = """
            try { run(); } catch (IOException e) {
                log.warn("读取失败: {}", e.getMessage());
            }
            try { run(); } catch (IllegalStateException | IOException ex) {
                log.error("读取失败", ex);
                log.info("已知情况: {}", ex.getMessage());
            }
            """;
        assertThat(messageOnlyLogs(code)).hasSize(1);
    }

    private static boolean isChineseWithoutEmoji(String template) {
        return HAN.matcher(template).find() && !EMOJI.matcher(template).find();
    }

    /** catch 块里用了异常的 getMessage()、却没把异常对象放在最后一个参数的 warn/error */
    private static List<String> messageOnlyLogs(String code) {
        List<String> found = new ArrayList<>();
        Matcher catchBlock = CATCH.matcher(code);
        while (catchBlock.find()) {
            String variable = catchBlock.group(1);
            String body = code.substring(catchBlock.end(), blockEnd(code, catchBlock.end()));
            Matcher call = WARN_OR_ERROR.matcher(body);
            while (call.find()) {
                String arguments = arguments(body, call.end());
                if (arguments.contains(variable + ".getMessage()") && !lastArgument(arguments).equals(variable)) {
                    found.add(arguments.replaceAll("\\s+", " "));
                }
            }
        }
        return found;
    }

    /** 从左花括号之后找到与之配对的右花括号 */
    private static int blockEnd(String code, int from) {
        int depth = 1;
        for (int i = from; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return i;
            }
        }
        return code.length();
    }

    private static String arguments(String code, int from) {
        int depth = 1;
        for (int i = from; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return code.substring(from, i);
            }
        }
        return code.substring(from);
    }

    private static String lastArgument(String arguments) {
        int depth = 0;
        boolean quoted = false;
        int start = 0;
        for (int i = 0; i < arguments.length(); i++) {
            char c = arguments.charAt(i);
            if (c == '"' && (i == 0 || arguments.charAt(i - 1) != '\\')) {
                quoted = !quoted;
            } else if (!quoted && (c == '(' || c == '[' || c == '{')) {
                depth++;
            } else if (!quoted && (c == ')' || c == ']' || c == '}')) {
                depth--;
            } else if (!quoted && c == ',' && depth == 0) {
                start = i + 1;
            }
        }
        return arguments.substring(start).strip();
    }

    /** surefire 的工作目录是模块根；从仓库根跑时就在当前目录 */
    private static Path moduleRoot(String module) {
        Path sibling = Paths.get("..", module);
        return Files.isDirectory(sibling) ? sibling : Paths.get(module);
    }
}
