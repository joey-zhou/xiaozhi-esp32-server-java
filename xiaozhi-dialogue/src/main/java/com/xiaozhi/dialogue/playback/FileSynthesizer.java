package com.xiaozhi.dialogue.playback;

import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.utils.AudioUtils;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.util.List;

/**
 * 整句非流式语音合成器：在弹性线程上整句合成并切块，由基类负责兜底切换。
 */
public class FileSynthesizer extends Synthesizer {

    public FileSynthesizer(ChatSession session, TtsService ttsService, Player player, TtsService fallbackTts) {
        super(session, ttsService, player, fallbackTts);
    }

    /** 整句合成成文件再分块读出；合成是阻塞的，放到弹性线程上。本地合成排队满了也按失败处理，由基类换兜底音色 */
    @Override
    protected Flux<Speech> roleSentence(String text, String mood) {
        return Flux.defer(() -> {
            try {
                Path audioPath = ttsService.textToSpeech(text, mood);
                List<byte[]> chunks = AudioUtils.readAsPcmChunks(audioPath.toString());
                return Flux.fromIterable(chunks).map(Speech::new);
            } catch (Exception e) {
                return Flux.<Speech>error(e);
            }
        }).subscribeOn(Schedulers.boundedElastic());
    }
}
