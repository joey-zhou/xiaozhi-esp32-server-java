package com.xiaozhi.ai.stt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 语音识别热词：每行「词」或「词 权重」，与具体 provider 无关。
 */
public record Hotword(String text, int weight) {

    /** 默认权重（腾讯通用热词 1-10 上限） */
    public static final int DEFAULT_WEIGHT = 10;
    /** 权重下限与上限，按最严的 provider（腾讯：1-11 为普通与超级热词）收口 */
    public static final int MIN_WEIGHT = 1;
    public static final int MAX_WEIGHT = 11;
    /** 单个热词的最大字符数 */
    public static final int MAX_TEXT_LENGTH = 30;
    /** 解析后保留的最大条数，超出部分丢弃 */
    public static final int MAX_COUNT = 100;

    /** 解析多行热词文本：跳过空行与超长词，重复词保留首次出现，最多取 MAX_COUNT 条 */
    public static List<Hotword> parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Map<String, Hotword> byText = new LinkedHashMap<>();
        for (String line : raw.split("\\R")) {
            Hotword hotword = parseLine(line);
            if (hotword != null && byText.size() < MAX_COUNT) {
                byText.putIfAbsent(hotword.text(), hotword);
            }
        }
        return List.copyOf(byText.values());
    }

    /** 最后一个空格后若是合法权重则拆出，允许词内含空格 */
    private static Hotword parseLine(String line) {
        String trimmed = line == null ? "" : line.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int split = trimmed.lastIndexOf(' ');
        if (split > 0) {
            Integer weight = parseWeight(trimmed.substring(split + 1));
            if (weight != null) {
                String text = trimmed.substring(0, split).trim();
                return text.isEmpty() || text.length() > MAX_TEXT_LENGTH ? null : new Hotword(text, weight);
            }
        }
        return trimmed.length() > MAX_TEXT_LENGTH ? null : new Hotword(trimmed, DEFAULT_WEIGHT);
    }

    private static Integer parseWeight(String token) {
        try {
            int weight = Integer.parseInt(token);
            return weight < MIN_WEIGHT || weight > MAX_WEIGHT ? null : weight;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** 按各 provider 上限截断 */
    public static List<Hotword> limit(List<Hotword> hotwords, int max) {
        if (hotwords == null || hotwords.isEmpty()) {
            return List.of();
        }
        return hotwords.size() <= max ? hotwords : new ArrayList<>(hotwords.subList(0, max));
    }
}
