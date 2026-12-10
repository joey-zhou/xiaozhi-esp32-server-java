package com.xiaozhi.dialogue;

import com.xiaozhi.ai.llm.memory.MessageTimeMetadata;
import com.xiaozhi.ai.llm.service.AddresseeClassifier;
import com.xiaozhi.ai.stt.Hotword;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.SerialTaskRegistry;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MessageBO;
import com.xiaozhi.common.model.bo.MessageMetadataBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.dialogue.audio.AecService;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.audio.VadService.VadStatus;
import com.xiaozhi.dialogue.event.AbortReason;
import com.xiaozhi.dialogue.event.ChatAbortedEvent;
import com.xiaozhi.dialogue.event.SpeechRecognizedEvent;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.GoodbyeMessageSupplier;
import com.xiaozhi.dialogue.runtime.IntentService;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.SpeechTurn;
import com.xiaozhi.dialogue.runtime.UserSpeechAudio;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.AudioUtils;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.OpusProcessor;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.util.ObjectUtils;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;
import reactor.core.scheduler.Schedulers;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * 对话编排服务：音频接收与 VAD 状态翻译、流式 STT 生命周期、插话衔接、唤醒词处理与中止收尾。
 */
@Slf4j
@Service
public class DialogueService {

    /** 用户开口后播放最多暂停这么久，识别终稿迟迟不来就自动续播 */
    private static final long BARGE_IN_PAUSE_MAX_MS = 5000;
    /** 唤醒词音频的文件名标记，与 user/assistant 区分开 */
    private static final String WAKE_WORD_AUDIO_TAG = "wakeword";
    /** 多段 STT 换流时等待前一段文本汇合的上限 */
    private static final Duration SEGMENT_MERGE_WAIT = Duration.ofSeconds(15);

    @Resource
    private FaultNotifier faultNotifier;
    @Resource
    private PersonaFactory personaFactory;
    @Resource
    private MessageSender messageService;
    @Resource
    private VadService vadService;
    @Resource
    private AecService aecService;
    @Resource
    private SessionManager sessionManager;
    @Resource
    private IntentService intentService;
    @Resource
    private AddresseeClassifier addresseeClassifier;
    @Resource
    private GoodbyeMessageSupplier goodbyeMessages;
    @Resource
    private ApplicationEventPublisher eventPublisher;
    @Resource
    private StorageServiceFactory storageServiceFactory;
    @Resource
    private RuntimePathConfig runtimePathConfig;

    public void processAudioData(ChatSession session, byte[] opusData) {
        processAudioData(session, opusData, 0);
    }

    /** 接收上行音频帧并交由 VAD 处理；未初始化 VAD 时视作 listen/start 前补发的唤醒词前置音频 */
    public void processAudioData(ChatSession session, byte[] opusData, long echoTimestamp) {
        if (opusData == null || opusData.length == 0 || !acceptsAudio(session)) {
            return;
        }
        String sessionId = session.getSessionId();
        try {
            VadService.VadResult vadResult = vadService.processAudio(sessionId, opusData, echoTimestamp);
            if (vadResult == null) {
                session.addWakeWordAudio(opusData);
                return;
            }
            handleVadResult(session, sessionId, vadResult);
        } catch (Exception e) {
            log.error("处理音频数据失败 - SessionId: {}", sessionId, e);
        }
    }

    private static boolean acceptsAudio(ChatSession session) {
        if (session == null || session.getDialogueContext().isInFarewell()) {
            return false;
        }
        DeviceBO device = session.getDevice();
        return device != null && !ObjectUtils.isEmpty(device.getRoleId());
    }

    private void handleVadResult(ChatSession session, String sessionId, VadService.VadResult vadResult) {
        if (vadResult.getStatus() == VadStatus.ERROR || vadResult.getProcessedData() == null) {
            return;
        }
        session.markActive();
        switch (vadResult.getStatus()) {
            case SPEECH_START -> startStt(session, vadResult.getProcessedData());
            case SPEECH_CONTINUE -> {
                // 放行 SPEAKING：Player.sendStart 可能与 SPEECH_START 竞态切回 SPEAKING，此时音频流已就绪
                if (session.getDeviceState() == DeviceState.LISTENING
                        || session.getDeviceState() == DeviceState.SPEAKING) {
                    session.sendAudioData(vadResult.getProcessedData());
                }
            }
            case SPEECH_ROTATE -> rotateSegment(session, vadResult);
            case SPEECH_END -> completeSpeechSegment(session);
            default -> {}
        }
    }

    /**
     * 已绑定的设备连上时做好对话准备：预建 Persona（hello 之后设备 MCP 初始化要往它装配时建的工具持有者里注册），
     * 起 AEC（任何 TTS 播放含唤醒响应的参考帧都不能丢）
     */
    public void prepareSession(ChatSession session, DeviceBO device, RoleBO role) {
        personaFactory.buildPersona(session, device, role);
        if (aecService != null) {
            aecService.initSession(session.getSessionId());
        }
    }

    /** 设备开始聆听：切到聆听，按模式起 VAD，AEC 跟着起 */
    public void startListening(ChatSession session) {
        String sessionId = session.getSessionId();
        session.transitionTo(DeviceState.LISTENING);
        // manual 由客户端松手断句，服务端不做自动收句
        vadService.initSession(sessionId, session.getMode() != ListenMode.MANUAL, session.getVadThresholds());
        if (aecService != null) {
            aecService.initSession(sessionId);
        }
    }

    /** 设备停止聆听：手动模式正在说就收句，否则取消这次聆听回到空闲 */
    public void stopListening(ChatSession session) {
        String sessionId = session.getSessionId();
        // audioSinks 在上一轮结束后仍非空，只有 VAD 本轮状态是准确信号
        if (session.getMode() == ListenMode.MANUAL
                && session.getDeviceState() == DeviceState.LISTENING
                && vadService.finishSegment(sessionId)) {
            // 手动松手收句不能关闭音频流或重置 VAD，识别虚拟线程稍后还需读取本段 PCM
            completeSpeechSegment(session);
            return;
        }
        session.closeAudioStream();
        session.transitionTo(DeviceState.IDLE);
        vadService.resetSession(sessionId);
        // 不重置 AEC 会话，保留已收敛的滤波器状态供后续对话复用
    }

    /** 受理文字输入：同步初始化 AEC、中止播报并回发 STT，将装配 Persona 与对话放到虚拟线程防阻塞读线程 */
    public void acceptText(ChatSession session, String text) {
        String sessionId = session.getSessionId();
        if (aecService != null) {
            aecService.initSession(sessionId);
        }
        if (session.getPlayer() != null) {
            abortDialogue(session, AbortReason.TEXT_INPUT);
        }
        session.markActive();
        messageService.sendSttMessage(session, text);
        log.info("收到文字输入: \"{}\" - SessionId: {}", text, sessionId);
        Thread.startVirtualThread(() -> {
            try {
                replyToText(session, text);
            } catch (Exception e) {
                log.error("处理聊天文字输入失败 - SessionId: {}", sessionId, e);
            }
        });
    }

    /** 收到唤醒词时同步初始化 AEC 并切 SPEAKING 屏蔽 VAD，问候放到虚拟线程 */
    public void detectWakeWord(ChatSession session, String wakeWord) {
        if (aecService != null) {
            aecService.initSession(session.getSessionId());
        }
        session.transitionTo(DeviceState.SPEAKING);
        Thread.startVirtualThread(() -> handleWakeWord(session, wakeWord));
    }

    /** 收句：交出本段 PCM、无条件终结音频流并在聆听态时进入 THINKING */
    public void completeSpeechSegment(ChatSession session) {
        SpeechTurn turn = session.getDialogueContext().getSpeechTurn();
        if (turn != null) {
            // 本段 PCM 在收句这一刻取走：识别出终稿前用户可能又开口，那时 VAD 缓冲已经是下一句的
            SpeechTurn.Segment segment = turn.currentSegment();
            if (segment != null && segment.sink() == session.getAudioSinks()) {
                segment.markEnded(vadService.getPcmData(session.getSessionId()));
            }
        }
        session.completeAudioStream();
        // 播放器此刻可能已开播切到 SPEAKING，不能覆盖
        session.transitionIf(DeviceState.LISTENING, DeviceState.THINKING);
    }

    /** ASR 首次识别出文本时暂停当前播放，真打断还是误打断由终稿决定 */
    private void onSttPartialText(ChatSession session, String partialText, AtomicBoolean bargeIn) {
        if (!StringUtils.hasText(partialText)) {
            return;
        }
        Player player = session.getPlayer();
        if (bargeIn.get()) {
            if (player != null) {
                player.pause(BARGE_IN_PAUSE_MAX_MS);
            }
            return;
        }
        Persona persona = session.getPersona();
        if (persona == null || !persona.isActive()) {
            return;
        }
        if (bargeIn.compareAndSet(false, true) && player != null) {
            log.info("用户开口，暂停播放，已识别: {} - SessionId: {}", partialText, session.getSessionId());
            player.pause(BARGE_IN_PAUSE_MAX_MS);
        }
    }

    /** 首字暂停期间出终稿后裁决是否确认为打断：回声、空、附和与非对机插话均续播，否则中止旧播报 */
    boolean resolveBargeIn(ChatSession session, Persona persona, String text) {
        Player player = session.getPlayer();
        if (isEcho(session, text)) {
            log.info("识别到的是设备自己的回声，续播: {} - SessionId: {}", text, session.getSessionId());
            if (player != null) {
                player.resume();
            }
            return false;
        }
        boolean answeringQuestion = player != null && endsWithQuestion(player.spokenSentences());
        if (!StringUtils.hasText(text) || (!answeringQuestion && intentService.isBackchannel(text))) {
            log.info("误打断，续播: {} - SessionId: {}", text, session.getSessionId());
            if (player != null) {
                player.resume();
            }
            return false;
        }
        AddresseeClassifier.Verdict verdict = addresseeClassifier.judge(persona.getChatModel(),
                persona.conversationMessages(), player != null ? player.spokenSentences() : List.of(), text);
        if (verdict == AddresseeClassifier.Verdict.NOT_DIRECTED) {
            log.info("插话不是在对设备说，续播: {} - SessionId: {}", text, session.getSessionId());
            if (player != null) {
                player.resume();
            }
            return false;
        }
        log.info("确认打断: {} - SessionId: {}", text, session.getSessionId());
        persona.markInterrupted();
        abortDialogue(session, AbortReason.BARGE_IN);
        return true;
    }

    private static boolean isEcho(ChatSession session, String text) {
        Player player = session.getPlayer();
        return player != null && StringUtils.hasText(text) && player.recentlySpoke(text);
    }

    private static boolean endsWithQuestion(List<String> spokenSentences) {
        if (spokenSentences.isEmpty()) {
            return false;
        }
        String last = spokenSentences.get(spokenSentences.size() - 1).trim();
        return last.endsWith("？") || last.endsWith("?");
    }

    /** 开口即同步建立本轮音频流防竞态，在虚拟线程启动首段识别 */
    private void startStt(ChatSession session, byte[] initialAudio) {
        session.closeAudioStream();
        session.createAudioStream();
        session.transitionTo(DeviceState.LISTENING);
        SpeechTurn turn = new SpeechTurn();
        session.getDialogueContext().setSpeechTurn(turn);
        runSegment(session, turn, turn.newSegment(session.getAudioSinks()), initialAudio);
    }

    /** 同步塞入段首帧进流缓冲，防换流或收句抢在识别线程订阅前终结流导致丢首帧 */
    private static void feedInitialAudio(ChatSession session, byte[] initialAudio) {
        if (initialAudio != null && initialAudio.length > 0) {
            session.sendAudioData(initialAudio);
        }
    }

    /** 达 STT 单段时长上限时先标记换流再关闭旧流、重建新流延续识别，本轮暂不收句 */
    private void rotateSegment(ChatSession session, VadService.VadResult vadResult) {
        SpeechTurn turn = session.getDialogueContext().getSpeechTurn();
        Sinks.Many<byte[]> current = session.getAudioSinks();
        SpeechTurn.Segment segment = turn != null ? turn.currentSegment() : null;
        if (segment == null || current == null || segment.sink() != current) {
            if (session.getDeviceState() == DeviceState.LISTENING
                    || session.getDeviceState() == DeviceState.SPEAKING) {
                session.sendAudioData(vadResult.getProcessedData());
            }
            return;
        }
        // 先标 rotated 再关流，确保识别线程从 stream 返回时已可见换流状态
        segment.markRotated(vadResult.getSegmentPcm());
        session.closeAudioStream();
        session.createAudioStream();
        runSegment(session, turn, turn.newSegment(session.getAudioSinks()), vadResult.getProcessedData());
    }

    private void runSegment(ChatSession session, SpeechTurn turn, SpeechTurn.Segment segment, byte[] initialAudio) {
        String sessionId = session.getSessionId();
        Sinks.Many<byte[]> turnSink = segment.sink();
        feedInitialAudio(session, initialAudio);

        Thread.startVirtualThread(() -> {
            try {
                if (turnSink == null) {
                    releaseDiscardedTurn(session, null);
                    return;
                }
                Persona persona = personaOf(session);
                if (persona == null) {
                    discardWithNotice(session, turnSink, faultNotifier::onSessionUnavailable);
                    return;
                }
                if (persona.getSttService() == null) {
                    discardWithNotice(session, turnSink, faultNotifier::onSttUnavailable);
                    return;
                }
                processRecognizedSegment(session, sessionId, persona, turn, segment, turnSink);
            } catch (Exception e) {
                log.error("流式识别出错 - SessionId: {}", sessionId, e);
                Player player = session.getPlayer();
                if (player != null && player.isPaused()) {
                    player.resume();
                    releaseDiscardedTurn(session, turnSink);
                } else {
                    discardWithNotice(session, turnSink, faultNotifier::onDialogueFailed);
                }
            } finally {
                // 中间段异常退出也交付空终稿，防末段拼接干等到超时
                segment.complete(SttResult.textOnly(""));
            }
        });
    }

    private void processRecognizedSegment(ChatSession session, String sessionId, Persona persona,
                                          SpeechTurn turn, SpeechTurn.Segment segment, Sinks.Many<byte[]> turnSink) {
        AtomicBoolean bargeIn = turn.bargeIn();
        Consumer<String> onPartialText = partialText -> onSttPartialText(session, partialText, bargeIn);
        SttService sttService = persona.getSttService();
        // 识别服务在自己的线程上消费音频：送帧的一方持着音频流的锁，识别服务在它上面同步调 SDK 发送，
        // 会卡住这条连接后面的所有帧
        SttResult sttResult = sttService.stream(turnSink.asFlux().publishOn(Schedulers.boundedElastic()),
                onPartialText, persona.getSttHotwords());
        if (sttResult != null && isRetryable(sttResult)
                && (segment.isRotated() || session.getAudioSinks() == turnSink)) {
            sttResult = retryWithReplay(session, segment, sttService, sttResult, onPartialText, persona.getSttHotwords());
        }

        if (segment.isRotated()) {
            Player progressPlayer = persona.getPlayer();
            turn.completeRotated(segment, sttResult, soFar -> {
                if (progressPlayer != null) {
                    progressPlayer.sendStt(soFar);
                }
            });
            return;
        }

        if (session.getAudioSinks() != turnSink) {
            if (bargeIn.get()) {
                resolveBargeIn(session, persona, sttResult != null ? sttResult.text() : null);
            }
            return;
        }

        sttResult = turn.merge(segment, sttResult, SEGMENT_MERGE_WAIT);
        String text = sttResult != null ? sttResult.text() : null;
        if (bargeIn.get() && !resolveBargeIn(session, persona, text)) {
            releaseDiscardedTurn(session, turnSink);
            return;
        }
        if (!StringUtils.hasText(text)) {
            if (sttResult != null && sttResult.operationFailed()) {
                discardWithNotice(session, turnSink, faultNotifier::onSttFailed);
            } else {
                releaseDiscardedTurn(session, turnSink);
            }
            return;
        }
        faultNotifier.onSttSucceeded(session);
        if (isEcho(session, text)) {
            log.info("识别到的是设备自己的回声，忽略: {} - SessionId: {}", text, sessionId);
            releaseDiscardedTurn(session, turnSink);
            return;
        }

        log.info("识别结果: {} - SessionId: {}", text, sessionId);
        turn.announceFinal(sttResult.text(), persona.getPlayer()::sendStt);

        long epoch = persona.prepareTurn();
        try {
            UserSpeechAudio userAudio = new UserSpeechAudio(recordingKey(session, MessageBO.SENDER_USER));
            List<byte[]> speechPcm = turn.collectPcm(() -> vadService.getPcmData(sessionId));
            turn.attachAudio(userAudio);
            saveUserAudio(session, userAudio, speechPcm);
            eventPublisher.publishEvent(new SpeechRecognizedEvent(this, sessionId, sttResult.text(),
                    sttResult.hasEmotion() ? sttResult.emotion() : null));
            handleText(session, persona, sttResult, turn, epoch);
        } finally {
            persona.releaseTurn();
        }
    }

    /** 仅对非超时识别错误重放；90s 超时未出字重放亦无从挽回，避免再晾用户一轮 */
    private static boolean isRetryable(SttResult result) {
        return result.operationFailed() && !SttResult.FAILURE_TIMEOUT.equals(result.failureReason());
    }

    /** 识别报错时整段重放重试（优先取已交出的本段 PCM），仍失败时保留失败前已识别出的部分文本 */
    private SttResult retryWithReplay(ChatSession session, SpeechTurn.Segment segment, SttService sttService,
                                      SttResult failed, Consumer<String> onPartialText, List<Hotword> hotwords) {
        String sessionId = session.getSessionId();
        List<byte[]> pcmFrames = segment.hasPcm() ? segment.pcm() : vadService.getPcmData(sessionId);
        if (pcmFrames.isEmpty()) {
            log.warn("识别失败({})且没有可重放的音频 - SessionId: {}", failed.failureReason(), sessionId);
            return failed;
        }
        log.warn("识别失败({})，重放整段 {} 帧音频重试 - SessionId: {}", failed.failureReason(), pcmFrames.size(), sessionId);
        SttResult retried = sttService.stream(Flux.fromIterable(pcmFrames), onPartialText, hotwords);
        if (retried != null && !retried.operationFailed()) {
            return retried;
        }
        log.warn("重放重试仍失败({}) - SessionId: {}", retried != null ? retried.failureReason() : failed.failureReason(), sessionId);
        return (StringUtils.hasText(failed.text()) || retried == null) ? failed : retried;
    }

    private void discardWithNotice(ChatSession session, Sinks.Many<byte[]> turnSink, Consumer<ChatSession> report) {
        boolean current = turnSink != null && session.getAudioSinks() == turnSink;
        releaseDiscardedTurn(session, turnSink);
        if (current) {
            report.accept(session);
        }
    }

    /** 释放空转/失败轮状态回 IDLE，避免会话卡死在 THINKING 导致空闲检查永久跳过 */
    private static void releaseDiscardedTurn(ChatSession session, Sinks.Many<byte[]> turnSink) {
        if (session.getAudioSinks() != turnSink) {
            return;
        }
        if (!session.transitionIf(DeviceState.LISTENING, DeviceState.IDLE)) {
            session.transitionIf(DeviceState.THINKING, DeviceState.IDLE);
        }
    }

    /** 唤醒词处理入口 */
    public void handleWakeWord(ChatSession session, String text) {
        log.info("检测到唤醒词: {} - SessionId: {}", text, session.getSessionId());
        try {
            session.transitionTo(DeviceState.SPEAKING);
            if (session.getDevice() == null) {
                return;
            }
            saveWakeWordAudio(session);
            personaFactory.buildPersona(session).chat(text, false);
        } catch (Exception e) {
            log.error("处理唤醒词失败 - SessionId: {}", session.getSessionId(), e);
            if (!faultNotifier.onSessionUnavailable(session)) {
                session.transitionIf(DeviceState.SPEAKING, DeviceState.IDLE);
            }
        }
    }

    /** 文字输入入口：装配 Persona 后交付对话 */
    private void replyToText(ChatSession session, String text) {
        Persona persona = personaOf(session);
        if (persona == null) {
            faultNotifier.onSessionUnavailable(session);
            return;
        }
        handleText(session, persona, SttResult.textOnly(text), null, null);
    }

    private Persona personaOf(ChatSession session) {
        DeviceBO device = session.getDevice();
        if (device == null || device.getRoleId() == null) {
            return session.getPersona();
        }
        try {
            return personaFactory.buildPersona(session);
        } catch (Exception e) {
            log.error("装配 Persona 失败 - SessionId: {}", session.getSessionId(), e);
            return null;
        }
    }

    /**
     * @param persona 发起本轮的 Persona：语音轮在识别前就取定，识别期间被摘下也在它上面说完
     * @param speech 引出本轮的那次说话，文字输入为 null
     * @param epoch {@link Persona#prepareTurn()} 返回的打断代次，为 null 表示不校验
     */
    private void handleText(ChatSession session, Persona persona, SttResult sttResult, SpeechTurn speech, Long epoch) {
        try {
            String text = sttResult.text();
            UserMessage userMessage = buildUserMessage(text, sttResult);
            if (intentService.detect(text) == IntentService.Intent.EXIT) {
                sendGoodbyeMessage(session);
                return;
            }
            try {
                if (epoch != null) {
                    persona.chat(userMessage, true, epoch, speech);
                } else {
                    persona.chat(userMessage, true);
                }
            } catch (Exception e) {
                log.error("LLM对话处理失败 - SessionId: {}", session.getSessionId(), e);
            }
        } catch (Exception e) {
            log.error("处理文本失败 - SessionId: {}", session.getSessionId(), e);
        }
    }

    private static UserMessage buildUserMessage(String text, SttResult sttResult) {
        MessageMetadataBO metadataBO = MessageMetadataBO.builder()
                .emotion(sttResult.hasEmotion() ? sttResult.emotion() : null)
                .emotionScore(sttResult.hasEmotion() ? sttResult.emotionScore() : null)
                .emotionDegree(sttResult.hasEmotion() ? sttResult.emotionDegree() : null)
                .build();
        Map<String, Object> msgMeta = new HashMap<>();
        if (StringUtils.hasText(metadataBO.getEmotion())) {
            msgMeta.put(MessageMetadataBO.METADATA_KEY, metadataBO);
        }
        UserMessage userMessage = UserMessage.builder().text(text).metadata(msgMeta).build();
        MessageTimeMetadata.setTimeMillis(userMessage, DateUtils.instant());
        return userMessage;
    }

    /** 用户主动告别（退出意图）时播报告别语并在播完后关闭会话 */
    public void sendGoodbyeMessage(ChatSession session) {
        if (session == null || !session.isAudioChannelOpen()) {
            return;
        }
        Persona persona = session.getPersona();
        if (persona != null) {
            persona.sendFarewell(goodbyeMessages.get());
        } else {
            session.close();
        }
    }

    /** 统一中止对话入口：除插话打断外关闭音频流、停掉上游合成并清空 AEC 参考后发事件 */
    public void abortDialogue(ChatSession session, AbortReason reason) {
        String sessionId = session.getSessionId();
        try {
            log.info("中止对话，原因: {} - SessionId: {}", reason, sessionId);
            if (reason != AbortReason.BARGE_IN) {
                session.closeAudioStream();
                session.transitionTo(DeviceState.LISTENING);
            }
            Persona persona = session.getPersona();
            if (persona != null) {
                if (reason != AbortReason.BARGE_IN) {
                    persona.markInterrupted();
                }
                persona.interrupt();
            }
            if (aecService != null) {
                aecService.clearReference(sessionId);
            }
            personaFactory.playerOf(session).abort();
        } catch (Exception e) {
            log.error("中止对话失败 - SessionId: {}", sessionId, e);
        }
        String deviceId = session.getDevice() != null ? session.getDevice().getDeviceId() : null;
        eventPublisher.publishEvent(new ChatAbortedEvent(this, sessionId, deviceId, reason));
    }

    /** 每次唤醒必须抽空唤醒词前置音频，防止缓冲攒满后新帧进不来 */
    private void saveWakeWordAudio(ChatSession session) {
        List<byte[]> opusFrames = session.drainWakeWordAudio();
        if (opusFrames.isEmpty()) {
            return;
        }
        // 排查误唤醒时可临时放开：persistWakeWordAudio(session, opusFrames);
    }

    @SuppressWarnings("unused")
    private void persistWakeWordAudio(ChatSession session, List<byte[]> opusFrames) {
        Thread.startVirtualThread(() -> {
            try {
                OpusProcessor decoder = new OpusProcessor();
                List<byte[]> pcmFrames = new ArrayList<>(opusFrames.size());
                for (byte[] frame : opusFrames) {
                    pcmFrames.add(decoder.opusToPcm(frame));
                }
                byte[] pcm = AudioUtils.joinPcmFrames(pcmFrames);
                if (pcm.length == 0) {
                    return;
                }
                String key = recordingKey(session, WAKE_WORD_AUDIO_TAG);
                Path path = runtimePathConfig.resolveStorageKey(key);
                AudioUtils.saveAsWav(path, pcm);
                storageServiceFactory.getStorageService().upload(path, key);
            } catch (Exception e) {
                log.warn("采集唤醒词音频失败 - SessionId: {}", session.getSessionId(), e);
            }
        });
    }

    private String recordingKey(ChatSession session, String who) {
        DeviceBO device = session.getDevice();
        return runtimePathConfig.recordingKey(device.getDeviceId(), device.getRoleId(), who, DateUtils.instant());
    }

    /** 排进会话串行队列异步写 WAV 并上传，结果回填 UserSpeechAudio 供后续落库读取 */
    void saveUserAudio(ChatSession session, UserSpeechAudio audio, List<byte[]> pcmFrames) {
        SerialTaskRegistry.submit(session.getSessionId(), () -> {
            Path path = runtimePathConfig.resolveStorageKey(audio.key());
            String storedPath = null;
            double duration = -1;
            try {
                byte[] fullPcmData = AudioUtils.joinPcmFrames(pcmFrames);
                if (fullPcmData.length > 0) {
                    AudioUtils.saveAsWav(path, fullPcmData);
                    duration = AudioUtils.getAudioDuration(path);
                    storedPath = audio.key();
                    try {
                        storedPath = storageServiceFactory.getStorageService().upload(path, audio.key());
                    } catch (Exception e) {
                        log.warn("上传用户音频失败，保留本地路径: {} - SessionId: {}", path, session.getSessionId(), e);
                    }
                }
            } catch (Exception e) {
                log.error("保存用户音频失败: {} - SessionId: {}", path, session.getSessionId(), e);
            } finally {
                audio.complete(storedPath, duration);
            }
        });
    }
}
