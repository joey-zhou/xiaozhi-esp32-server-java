package com.xiaozhi.ai.tts;

import org.springframework.util.Assert;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * 送 TTS 前的文本清洗与情绪识别：去掉表情、颜文字、Markdown 与元数据标签，表情映射为情绪词。
 */
public class SpeechText {

    private static final int[][] EMOJI_RANGES = {
            {0x1F600, 0x1F64F},
            {0x1F300, 0x1F5FF},
            {0x1F680, 0x1F6FF},
            {0x1F900, 0x1F9FF},
            {0x1FA70, 0x1FAFF},
            {0x2600, 0x26FF},
            {0x2700, 0x27BF},
            {0x1F1E6, 0x1F1FF},
            {0x1F700, 0x1F77F},
            {0x1F3FB, 0x1F3FF},
            {0x200D, 0x200D},
            {0xFE0F, 0xFE0F},
    };

    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern SPECIAL_CHARS_PATTERN = Pattern.compile("[@#№$%&*]");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("\\s+");

    /** Markdown 结构标记，念出来全是噪音；链接只保留可读文字，URL 丢掉 */
    private static final Pattern MD_DIVIDER_PATTERN = Pattern.compile("(?m)^\\s*([-*_])\\1{2,}\\s*$");
    private static final Pattern MD_CODE_FENCE_PATTERN = Pattern.compile("```[a-zA-Z0-9_+-]*");
    private static final Pattern MD_IMAGE_PATTERN = Pattern.compile("!\\[[^\\]]*\\]\\([^)]*\\)");
    private static final Pattern MD_LINK_PATTERN = Pattern.compile("\\[([^\\]]*)\\]\\([^)]*\\)");
    private static final Pattern MD_INLINE_CODE_PATTERN = Pattern.compile("`([^`]*)`");
    private static final Pattern MD_LINE_PREFIX_PATTERN = Pattern.compile("(?m)^\\s*([>*+-]|\\d+\\.)\\s+");
    private static final Pattern MD_EMPHASIS_PATTERN = Pattern.compile("[~_]");
    /** 括号整组去掉：舞台指示、颜文字、补充说明，只匹配已闭合且不嵌套的括号 */
    private static final Pattern PARENTHESES_PATTERN = Pattern.compile("[(（][^()（）]*[)）]");

    /** 情绪词到表情，也是已知情绪标签的唯一来源 */
    private static final Map<String, String[]> EMOTION_TO_EMOJIS = Map.ofEntries(
            Map.entry("neutral", new String[]{"😐", "😶"}),
            Map.entry("happy", new String[]{"🌈", "😊", "🎈", "🐱"}),
            Map.entry("laughing", new String[]{"😀", "😃", "😁", "😏", "😄", "🤪"}),
            Map.entry("funny", new String[]{"😂", "🤣", "😆"}),
            Map.entry("sad", new String[]{"😢", "😔", "😞", "😑"}),
            Map.entry("angry", new String[]{"😠", "😡", "😒", "😤", "🤬"}),
            Map.entry("crying", new String[]{"😭"}),
            Map.entry("loving", new String[]{"❤️", "💕", "😍", "🥰", "💖"}),
            Map.entry("embarrassed", new String[]{"😳", "😓", "😅"}),
            Map.entry("surprised", new String[]{"😮", "😲", "😯"}),
            Map.entry("shocked", new String[]{"😱", "😨", "😬"}),
            Map.entry("thinking", new String[]{"🤔", "💭", "💬", "🧐"}),
            Map.entry("winking", new String[]{"😉", "🤗", "👋", "🌟", "🐶"}),
            Map.entry("cool", new String[]{"😎"}),
            Map.entry("relaxed", new String[]{"😌"}),
            Map.entry("delicious", new String[]{"😋", "🤤", "🍽️"}),
            Map.entry("kissy", new String[]{"😘", "💋", "😚", "😗", "😙"}),
            Map.entry("confident", new String[]{"💪"}),
            Map.entry("sleepy", new String[]{"😴"}),
            Map.entry("silly", new String[]{"😛", "😜", "😝"}),
            Map.entry("confused", new String[]{"😕", "🙄"})
    );

    /** 表情到情绪词 */
    private static final Map<String, String> EMOJI_TO_EMOTION = buildEmojiMap();

    /** 只匹配日期及已知情绪标签，避免误删正文中的 [apple]、arr[index] */
    private static final Pattern META_TAG_PATTERN = Pattern.compile(
            "\\[(?:\\d{4}-\\d{2}-\\d{2}T[^\\]]{0,20}|"
                    + String.join("|", EMOTION_TO_EMOJIS.keySet()) + ")\\]\\s*");

    private static final Pattern KAOMOJI_PATTERN = Pattern.compile(
            "[<＜][^>＞]{1,10}[>＞]|"
                    + "[\\\\¯\\\\*][_-]{1,2}[\\\\¯\\\\*]|"
                    + "\\\\o/|"
                    + ":-?[)D(]|"
                    + ";-?[)]|"
                    + "=\\\\?[_/]"
    );

    private static final String[] EMOTIONS = {
            "neutral", "happy", "laughing", "funny", "sad", "angry", "crying",
            "loving", "embarrassed", "surprised", "shocked", "thinking", "winking",
            "cool", "relaxed", "delicious", "kissy", "confident", "sleepy", "silly", "confused"
    };

    private static Map<String, String> buildEmojiMap() {
        Map<String, String> map = new HashMap<>();
        EMOTION_TO_EMOJIS.forEach((emotion, emojis) -> {
            for (String emoji : emojis) {
                map.put(emoji, emotion);
            }
        });
        return Map.copyOf(map);
    }

    public static String cleanText(String text) {
        // 先于换行移除处理 Markdown 行首标记，先于括号清洗处理链接 (url)
        text = stripMarkdown(text);
        text = stripMetaTags(text);
        text = stripParentheses(text);
        // 换行转空格保留多行列表停顿
        text = text.replaceAll("[\\n\\r]", " ");
        text = text.replaceAll("[\\t\b\\f]", "");
        text = HTML_TAG_PATTERN.matcher(text).replaceAll("");
        text = SPECIAL_CHARS_PATTERN.matcher(text).replaceAll("");
        return WHITESPACE_PATTERN.matcher(text).replaceAll(" ").trim();
    }

    public static String stripMetaTags(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return META_TAG_PATTERN.matcher(text).replaceAll("");
    }

    public static String stripParentheses(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        return PARENTHESES_PATTERN.matcher(text).replaceAll("");
    }

    public static String stripLinks(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        text = MD_IMAGE_PATTERN.matcher(text).replaceAll("");
        return MD_LINK_PATTERN.matcher(text).replaceAll("$1");
    }

    private static String stripMarkdown(String text) {
        text = MD_DIVIDER_PATTERN.matcher(text).replaceAll("");
        text = MD_CODE_FENCE_PATTERN.matcher(text).replaceAll("");
        text = stripLinks(text);
        text = MD_INLINE_CODE_PATTERN.matcher(text).replaceAll("$1");
        text = MD_LINE_PREFIX_PATTERN.matcher(text).replaceAll("");
        return MD_EMPHASIS_PATTERN.matcher(text).replaceAll("");
    }

    public static boolean isEmoji(int codePoint) {
        for (int[] range : EMOJI_RANGES) {
            if (codePoint >= range[0] && codePoint <= range[1]) {
                return true;
            }
        }
        return false;
    }

    public static boolean containsKaomoji(String text) {
        return text != null && !text.isEmpty()
                && (PARENTHESES_PATTERN.matcher(text).find() || KAOMOJI_PATTERN.matcher(text).find());
    }

    public static String filterKaomoji(String text) {
        return text == null ? null : KAOMOJI_PATTERN.matcher(stripParentheses(text)).replaceAll("");
    }

    public static String getEmotionByEmoji(String emoji) {
        return EMOJI_TO_EMOTION.getOrDefault(emoji, "happy");
    }

    public static String getRandomEmotion() {
        return EMOTIONS[ThreadLocalRandom.current().nextInt(EMOTIONS.length)];
    }

    /** 清洗句子并提取其中表情对应的情绪词 */
    public static String processSentence(String text, List<String> moods) {
        Assert.notNull(moods, "moods cannot be null");
        Assert.hasText(text, "text cannot be empty");
        text = cleanText(text);
        StringBuilder cleaned = new StringBuilder(text.length());
        for (int i = 0; i < text.length();) {
            int cp = text.codePointAt(i);
            if (isEmoji(cp)) {
                moods.add(getEmotionByEmoji(new String(Character.toChars(cp))));
            } else {
                cleaned.appendCodePoint(cp);
            }
            i += Character.charCount(cp);
        }
        return filterKaomoji(cleaned.toString().trim());
    }
}
