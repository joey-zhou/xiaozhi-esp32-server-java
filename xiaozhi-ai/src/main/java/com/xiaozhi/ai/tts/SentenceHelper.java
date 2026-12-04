package com.xiaozhi.ai.tts;

import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 将模型的 token 流切分为送合成的句子；有状态，一段回复用一个实例。
 */
public class SentenceHelper {

    /** 紧跟句末标点的右引号/右括号，应并入当前句避免甩到下一句开头 */
    private static final Pattern CLOSING_MARK_PATTERN = Pattern.compile("[”’\"'）)】」』》〉〕｝\\]]");
    /** 数字模式（用于检测小数点是否在数字中） */
    private static final Pattern NUMBER_PATTERN = Pattern.compile("\\d+\\.\\d+");
    /** 最小句子长度（字符数） */
    private static final int MIN_SENTENCE_LENGTH = 8;
    private static final int CONTEXT_BUFFER_MAX = 20;

    private final StringBuilder currentSentence = new StringBuilder();
    private final StringBuilder contextBuffer = new StringBuilder();

    /** 句末前等待下一字符判断右引号/右括号或英文句点 */
    private boolean awaitingClosing;
    /** 英文句点触发的切句，仅后接空白或收尾符号时切出 */
    private boolean awaitingPeriodConfirm;

    public SentenceHelper() {
    }

    /** 逐 token 输入，返回本次切出的完整句子 */
    public List<SentenceResult> take(String token) {
        List<SentenceResult> sentences = new ArrayList<>();
        if (token == null || token.isEmpty()) {
            return sentences;
        }

        for (int i = 0; i < token.length();) {
            int codePoint = token.codePointAt(i);
            String charStr = new String(Character.toChars(codePoint));
            int step = Character.charCount(codePoint);

            if (awaitingClosing && handleAwaitingClosing(sentences, codePoint, charStr)) {
                i += step;
                continue;
            }

            appendToBuffers(charStr);

            boolean isEndMark = isSentenceEndChar(codePoint);
            boolean isPauseMark = isPauseChar(codePoint);
            boolean isSpecialMark = isSpecialChar(codePoint);
            boolean isNewline = isNewlineChar(codePoint);

            if (isEndMark && ".".equals(charStr)) {
                String context = contextBuffer.toString();
                Matcher m = NUMBER_PATTERN.matcher(context);
                if (m.find() && m.end() >= context.length() - 3) {
                    isEndMark = false;
                }
            }

            boolean shouldSend = isEndMark || isNewline;
            if (!shouldSend && currentSentence.length() >= MIN_SENTENCE_LENGTH) {
                shouldSend = isPauseMark || isSpecialMark || SpeechText.isEmoji(codePoint)
                        || SpeechText.containsKaomoji(currentSentence.toString());
            }

            if (shouldSend && currentSentence.length() >= MIN_SENTENCE_LENGTH) {
                if (isEndMark) {
                    awaitingClosing = true;
                    awaitingPeriodConfirm = ".".equals(charStr) || "．".equals(charStr);
                } else {
                    flushSentence(sentences);
                }
            }

            i += step;
        }

        return sentences;
    }

    /** 处理挂起的切句确认；返回 true 表示当前字符已被吞并，外层应跳过常规处理 */
    private boolean handleAwaitingClosing(List<SentenceResult> sentences, int codePoint, String charStr) {
        boolean needsConfirm = awaitingPeriodConfirm;
        awaitingClosing = false;
        awaitingPeriodConfirm = false;

        if (CLOSING_MARK_PATTERN.matcher(charStr).find()) {
            appendToBuffers(charStr);
            flushSentence(sentences);
            return true;
        }
        if (needsConfirm && !Character.isWhitespace(codePoint)) {
            return false;
        }
        flushSentence(sentences);
        return false;
    }

    private static boolean isSentenceEndChar(int cp) {
        switch (cp) {
            case '。': case '．': case '.': case '！': case '？': case '!': case '?':
                return true;
            default:
                return false;
        }
    }

    private static boolean isPauseChar(int cp) {
        switch (cp) {
            case '，': case '、': case '；': case ',': case ';':
                return true;
            default:
                return false;
        }
    }

    private static boolean isSpecialChar(int cp) {
        switch (cp) {
            case '：': case ':': case '"':
                return true;
            default:
                return false;
        }
    }

    private static boolean isNewlineChar(int cp) {
        switch (cp) {
            case '\n': case '\r':
                return true;
            default:
                return false;
        }
    }

    private void appendToBuffers(String charStr) {
        contextBuffer.append(charStr);
        if (contextBuffer.length() > CONTEXT_BUFFER_MAX) {
            contextBuffer.delete(0, contextBuffer.length() - CONTEXT_BUFFER_MAX);
        }
        currentSentence.append(charStr);
    }

    private void flushSentence(List<SentenceResult> sentences) {
        if (currentSentence.isEmpty()) {
            return;
        }
        String raw = currentSentence.toString().trim();
        if (raw.isEmpty()) {
            currentSentence.setLength(0);
            return;
        }
        List<String> moods = new ArrayList<>();
        String clean = SpeechText.processSentence(raw, moods);
        if (!containsSubstantialContent(clean)) {
            return;
        }
        sentences.add(new SentenceResult(clean, moods.isEmpty() ? null : moods.get(0)));
        currentSentence.setLength(0);
    }

    /** 文本流结束时刷出缓冲区剩余内容 */
    public SentenceResult take() {
        String raw = currentSentence.toString().trim();
        if (raw.isEmpty()) {
            return new SentenceResult("", null);
        }
        List<String> moods = new ArrayList<>();
        String clean = SpeechText.processSentence(raw, moods);
        return new SentenceResult(clean, moods.isEmpty() ? null : moods.get(0));
    }

    public void onToken(String token, FluxSink<SentenceResult> sink) {
        for (SentenceResult result : take(token)) {
            sink.next(result);
        }
    }

    public void onComplete(FluxSink<SentenceResult> sink) {
        SentenceResult result = take();
        if (StringUtils.hasText(result.text())) {
            sink.next(result);
        }
        sink.complete();
    }

    public Flux<SentenceResult> convert(Flux<String> stringFlux) {
        return Flux.create(sink -> {
            // 内部订阅挂到 sink 上，下游 dispose 时一并取消 LLM 流
            Disposable upstream = stringFlux.subscribe(
                    token -> this.onToken(token, sink),
                    sink::error,
                    () -> this.onComplete(sink));
            sink.onDispose(upstream);
        });
    }

    private boolean containsSubstantialContent(String text) {
        if (text == null || text.trim().length() < MIN_SENTENCE_LENGTH) {
            return false;
        }
        return text.replaceAll("[\\p{P}\\s]", "").length() >= 2;
    }
}
