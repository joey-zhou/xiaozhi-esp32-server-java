package com.xiaozhi.dialogue.playback;

import com.xiaozhi.ai.tts.SentenceHelper;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.utils.AudioUtils;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 语音合成器基类：统一编排「分句 -> 角色音色 -> 首帧前失败切兜底」。
 * 整轮状态封装在 {@link SynthesisRound} 中；单句入口各自新建轮次，不污染当前回复轮。
 */
@Slf4j
public abstract class Synthesizer {

    protected final ChatSession chatSession;
    protected final TtsService ttsService;
    protected final Player player;
    /** 角色音色首帧前失败时切换的兜底音色，可为 null */
    protected final TtsService fallbackTts;

    /** 当前这一轮回复，打断时 cancel 的就是它 */
    private volatile SynthesisRound currentRound;

    public Synthesizer(ChatSession chatSession, TtsService ttsService, Player player, TtsService fallbackTts) {
        this.chatSession = chatSession;
        this.ttsService = ttsService;
        this.player = player;
        this.fallbackTts = fallbackTts;
    }

    /** 单轮合成状态：隔离整轮回复与中途插播的单句 */
    protected static final class SynthesisRound {
        /** 角色音色已失败切到兜底，后续句子直走兜底免于逐句等失败 */
        final AtomicBoolean fallbackEngaged = new AtomicBoolean();
        /** 本轮对上游文本流的订阅，打断时断开它，就不会再有新句子进来 */
        volatile Disposable upstream;
    }

    /** 一轮回复：按标点分句后逐句合成并携带本轮录音标签交付播放器 */
    public void synthesize(Flux<String> stringFlux, ReplyTag tag) {
        SynthesisRound round = new SynthesisRound();
        currentRound = round;
        round.upstream = new SentenceHelper().convert(stringFlux).subscribe(
                result -> player.play(sentence(result.text(), result.mood(), round), tag),
                error -> log.warn("分句流异常，本轮TTS合成中止 - SessionId: {}", chatSession.getSessionId(), error));
    }

    /** 单句（问候、告别、故障提示），用独立轮次避免污染当前回复 */
    public void synthesize(String text) {
        player.play(sentence(text, null, new SynthesisRound()), null);
    }

    /** 断开当前回复轮次的上游文本订阅，已入队音频由播放器负责停止 */
    public void cancel() {
        SynthesisRound round = currentRound;
        if (round != null && round.upstream != null) {
            round.upstream.dispose();
        }
    }

    /** 判断本轮回复上游文本流是否仍活跃，用于打断时连同未停的生成流一并取消 */
    public boolean isActive() {
        SynthesisRound round = currentRound;
        return round != null && round.upstream != null && !round.upstream.isDisposed();
    }

    /** 用角色音色说一句，失败时抛错或返回空流由基类切换兜底；首帧文本与表情由基类挂上 */
    protected abstract Flux<Speech> roleSentence(String text, String mood);

    /** 选音色延迟到播放器订阅时执行，以便感知前一句刚触发的兜底切换 */
    protected Flux<Speech> sentence(String text, String mood, SynthesisRound round) {
        return Flux.defer(() -> round.fallbackEngaged.get()
                ? fallback(text, mood)
                : roleThenFallback(text, mood, round));
    }

    /** 角色音色一帧未出即失败时切换本轮兜底音色；已出半句或被取消不再重说 */
    private Flux<Speech> roleThenFallback(String text, String mood, SynthesisRound round) {
        AtomicBoolean emitted = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        Flux<Speech> role = roleSentence(text, mood)
                .doOnNext(speech -> {
                    if (emitted.compareAndSet(false, true)) {
                        speech.withText(text).withMood(mood);
                    }
                })
                .onErrorResume(error -> {
                    if (error instanceof CancellationException) {
                        cancelled.set(true);
                    } else if (emitted.get()) {
                        log.warn("TTS合成中途出错，这句只说了一半 - SessionId: {}", chatSession.getSessionId(), error);
                    } else {
                        log.warn("角色音色没能说出这句，改用兜底音色 - SessionId: {}", chatSession.getSessionId(), error);
                    }
                    return Flux.empty();
                });
        return role.concatWith(Flux.defer(() -> {
            if (emitted.get() || cancelled.get()) {
                return Flux.empty();
            }
            round.fallbackEngaged.set(true);
            return fallback(text, mood);
        }));
    }

    /** 切到弹性线程池执行阻塞式兜底合成，避免堵死上游回调 */
    private Flux<Speech> fallback(String text, String mood) {
        return Flux.defer(() -> {
            List<Speech> speech = fallbackSpeech(text, mood);
            if (speech.isEmpty()) {
                log.error("这句话没能说出来 - SessionId: {}", chatSession.getSessionId());
                return Flux.<Speech>empty();
            }
            speech.getFirst().withMood(mood);
            return Flux.fromIterable(speech);
        }).subscribeOn(Schedulers.boundedElastic());
    }

    private List<Speech> fallbackSpeech(String text, String mood) {
        if (fallbackTts == null || !StringUtils.hasText(text)) {
            return List.of();
        }
        try {
            Path audioPath = fallbackTts.textToSpeech(text, mood);
            List<byte[]> chunks = AudioUtils.readAsPcmChunks(audioPath.toString());
            List<Speech> speech = new ArrayList<>(chunks.size());
            for (byte[] chunk : chunks) {
                speech.add(speech.isEmpty() ? new Speech(chunk, text) : new Speech(chunk));
            }
            return speech;
        } catch (Exception e) {
            log.warn("兜底音色也没能合成 - SessionId: {}", chatSession.getSessionId(), e);
            return List.of();
        }
    }
}
