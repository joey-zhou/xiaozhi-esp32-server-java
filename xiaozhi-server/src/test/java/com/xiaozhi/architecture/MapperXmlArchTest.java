package com.xiaozhi.architecture;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 扫 classpath 上全部 Mapper XML，钉住 resultType 不指向 Req/Resp、时间列按墙上时间读取、SQL 不读数据库时钟。
 */
class MapperXmlArchTest {

    private static final Pattern RESULT_TYPE = Pattern.compile("resultType\\s*=\\s*([\"'])([^\"']+)\\1");
    private static final Pattern DTO_PACKAGE = Pattern.compile("\\.model\\.(req|resp)\\.");
    private static final Pattern DATABASE_CLOCK = Pattern.compile(
        "\\b(NOW|CURRENT_TIMESTAMP|CURDATE|CURTIME|SYSDATE|LOCALTIME|LOCALTIMESTAMP|UTC_TIMESTAMP|UNIX_TIMESTAMP)\\b",
        Pattern.CASE_INSENSITIVE);

    private static Map<String, String> mapperXml;

    @BeforeAll
    static void loadMapperXml() throws IOException {
        mapperXml = new LinkedHashMap<>();
        for (Resource resource : new PathMatchingResourcePatternResolver().getResources("classpath*:mapper/**/*.xml")) {
            try (InputStream in = resource.getInputStream()) {
                mapperXml.put(resource.getURI().toString(), new String(in.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    @Test
    void mapperXmlIsActuallyScanned() {
        assertThat(mapperXml).as("classpath*:mapper/**/*.xml 扫描下限哨兵").hasSizeGreaterThanOrEqualTo(5);
    }

    @Test
    void resultTypeDoesNotPointToReqOrResp() {
        Map<String, Set<String>> offending = mapperXml.entrySet().stream()
            .filter(e -> !dtoResultTypes(e.getValue()).isEmpty())
            .collect(Collectors.toMap(Map.Entry::getKey, e -> dtoResultTypes(e.getValue())));

        assertThat(offending).as("Mapper XML resultType 不得指向 Req/Resp").isEmpty();
    }

    @Test
    void resultTypeReadsTimeColumnsAsWallClock() throws ClassNotFoundException {
        Map<String, Set<String>> offending = new LinkedHashMap<>();
        for (String xml : mapperXml.values()) {
            Matcher matcher = RESULT_TYPE.matcher(xml);
            while (matcher.find()) {
                String type = matcher.group(2);
                if (!type.startsWith("com.xiaozhi.")) {
                    continue;
                }
                Set<String> fields = instantFields(Class.forName(type));
                if (!fields.isEmpty()) {
                    offending.put(type, fields);
                }
            }
        }
        assertThat(offending).as("时间列结果类须使用 LocalDateTime，禁用 Instant/Date/OffsetDateTime/ZonedDateTime").isEmpty();
    }

    @Test
    void sqlDoesNotReadTheDatabaseClock() {
        Map<String, Set<String>> offending = new LinkedHashMap<>();
        mapperXml.forEach((uri, xml) -> {
            Set<String> hits = new TreeSet<>();
            Matcher matcher = DATABASE_CLOCK.matcher(xml);
            while (matcher.find()) {
                hits.add(matcher.group(1).toUpperCase());
            }
            if (!hits.isEmpty()) {
                offending.put(uri, hits);
            }
        });
        assertThat(offending).as("SQL 不得读数据库时钟，应由 Java 经 DateUtils 传入").isEmpty();
    }

    private static Set<String> instantFields(Class<?> type) {
        Set<String> fields = new TreeSet<>();
        for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                Class<?> fieldType = field.getType();
                if (Instant.class == fieldType || Date.class.isAssignableFrom(fieldType)
                    || OffsetDateTime.class == fieldType || ZonedDateTime.class == fieldType) {
                    fields.add(field.getName() + ":" + fieldType.getSimpleName());
                }
            }
        }
        return fields;
    }

    private static Set<String> dtoResultTypes(String xml) {
        Set<String> types = new TreeSet<>();
        Matcher matcher = RESULT_TYPE.matcher(xml);
        while (matcher.find()) {
            String type = matcher.group(2);
            if (DTO_PACKAGE.matcher(type).find()) {
                types.add(type);
            }
        }
        return types;
    }
}
