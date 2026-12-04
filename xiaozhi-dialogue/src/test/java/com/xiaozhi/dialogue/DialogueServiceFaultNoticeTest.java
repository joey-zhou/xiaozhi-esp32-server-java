package com.xiaozhi.dialogue;

import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.dialogue.runtime.IntentService;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.server.websocket.WebSocketSession;
import com.xiaozhi.dialogue.runtime.UserSpeechAudio;
import com.xiaozhi.dialogue.audio.VadService;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.dialogue.runtime.FaultNotifier;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.domain.ListenMode;
import com.xiaozhi.storage.service.StorageServiceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import reactor.core.publisher.Flux;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户说了话却没能变成对话时，要分清「没说话」和「出了故障」：
 * 没说话就安静地丢掉；出了故障必须上报给 FaultNotifier（说什么、说不说由它定），否则设备一声不吭，用户只会以为设备坏了。
 */
@ExtendWith(MockitoExtension.class)
class DialogueServiceFaultNoticeTest {

    private static final String SESSION_ID = "fault-session";
    private static final Duration AWAIT_TIMEOUT = Duration.ofSeconds(3);

    @Mock
    private VadService vadService;
    @Mock
    private SessionManager sessionManager;
    @Mock
    private IntentService intentService;
    @Mock
    private ApplicationEventPublisher eventPublisher;
    @Mock
    private StorageServiceFactory storageServiceFactory;
    @Mock
    private FaultNotifier faultNotifier;
    @Mock
    private PersonaFactory personaFactory;
    @Mock
    private Persona persona;
    @Mock
    private SttService sttService;
    @Mock
    private Player player;
    @Mock
    private org.springframework.web.socket.WebSocketSession springSession;

    @Spy
    private RuntimePathConfig runtimePathConfig = new RuntimePathConfig();

    @InjectMocks
    private DialogueService dialogueService;

    @TempDir
    private Path tempDir;

    private WebSocketSession session;

    @BeforeEach
    void setUp() {
        runtimePathConfig.setDataDir(tempDir.toString());
        lenient().when(springSession.getId()).thenReturn(SESSION_ID);
        session = new WebSocketSession(springSession);
        // 照工厂的快路径：会话上已有 Persona 就用它
        lenient().when(personaFactory.buildPersona(session)).thenAnswer(invocation -> session.getPersona());
        session.setDevice(boundDevice());
        session.setMode(ListenMode.AUTO);
        session.getDialogueContext().ensurePersona(() -> persona);
        session.getDialogueContext().ensurePlayer(() -> player);
        lenient().when(persona.getSttService()).thenReturn(sttService);
        lenient().when(persona.getPlayer()).thenReturn(player);
        lenient().when(sttService.getProviderName()).thenReturn("fake-stt");
        lenient().when(vadService.getPcmData(SESSION_ID)).thenReturn(List.of(frame()));
    }

    /** 用户音频异步落盘，等它写完再让 @TempDir 删目录 */
    @AfterEach
    void awaitUserAudio() {
        UserSpeechAudio audio = session.getUserSpeechAudio();
        if (audio != null) {
            audio.awaitStoredPath(AWAIT_TIMEOUT);
        }
    }

    /** 服务商报错、重放后仍然失败 */
    @Test
    void failedRecognitionIsReported() {
        runTurn(SttResult.failure(SttResult.FAILURE_UPSTREAM_ERROR));

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSttFailed(session);
    }

    /** 识别成功一次，之前的失败就不算「接连」了 */
    @Test
    void successfulRecognitionIsReported() {
        runTurn(SttResult.textOnly("你好"));

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSttSucceeded(session);
        verify(faultNotifier, after(500).never()).onSttFailed(any());
    }

    /** 用户本来就没说话（或只是噪声），安静地丢掉，不能对着空气道歉 */
    @Test
    void silenceIsDiscardedWithoutANotice() {
        runTurn(SttResult.textOnly(""));

        verify(faultNotifier, after(500).never()).onSttFailed(any());
        assertThat(session.getDeviceState()).isEqualTo(DeviceState.IDLE);
    }

    /** 识别服务没配好或本地模型没就位：每一句都会落到这里，是本地部署最常见的事故 */
    @Test
    void missingRecognitionServiceTellsTheUserItCannotHear() {
        when(persona.getSttService()).thenReturn(null);

        runTurn(null);

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSttUnavailable(session);
    }

    /** 会话没建起来（比如没有可用的对话模型），说什么都不会有回应 */
    @Test
    void sessionWithoutAPersonaTellsTheUserItIsUnavailable() {
        session.getDialogueContext().takePersona();

        runTurn(null);

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSessionUnavailable(session);
    }

    /** 设备正在说话时插不插这句由 FaultNotifier 看播放器决定，这里照常上报本轮的事实 */
    @Test
    void failureWhileTheDeviceIsSpeakingIsStillReported() {
        when(sttService.stream(any(), any(), any())).thenAnswer(invocation -> {
            invocation.<Flux<byte[]>>getArgument(0).blockLast(AWAIT_TIMEOUT);
            session.transitionTo(DeviceState.SPEAKING);
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        });

        speak();

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSttFailed(session);
    }

    /** 用户叫了设备，会话却建不起来：一声不吭只会让人以为设备坏了 */
    @Test
    void wakeWordWithoutAWorkingSessionTellsTheUserItIsUnavailable() {
        when(personaFactory.buildPersona(session)).thenThrow(new IllegalStateException("没有可用的对话模型"));

        when(faultNotifier.onSessionUnavailable(session)).thenReturn(true);

        dialogueService.handleWakeWord(session, "你好小智");

        verify(faultNotifier, timeout(AWAIT_TIMEOUT.toMillis())).onSessionUnavailable(session);
    }

    /** 唤醒时预占了 SPEAKING，这次又不说的话没有播放来收尾，不活跃检查会永远跳过这个会话 */
    @Test
    void failedWakeWithoutANoticeLeavesTheClaimedSpeakingState() {
        when(personaFactory.buildPersona(session)).thenThrow(new IllegalStateException("没有可用的对话模型"));
        when(faultNotifier.onSessionUnavailable(session)).thenReturn(false);

        dialogueService.handleWakeWord(session, "你好小智");

        assertThat(session.getDeviceState()).isNotEqualTo(DeviceState.SPEAKING);
    }

    /** 起流 → 收句 → 每次识别都返回同一个结果（重放也一样）；result 为 null 表示不会走到识别 */
    private void runTurn(SttResult result) {
        if (result != null) {
            when(sttService.stream(any(), any(), any())).thenAnswer(invocation -> {
                invocation.<Flux<byte[]>>getArgument(0).collectList().block(AWAIT_TIMEOUT);
                return result;
            });
        }
        speak();
    }

    private void speak() {
        when(vadService.processAudio(eq(SESSION_ID), any(), anyLong()))
                .thenReturn(new VadService.VadResult(VadService.VadStatus.SPEECH_START, frame()),
                        new VadService.VadResult(VadService.VadStatus.SPEECH_END, frame()));

        dialogueService.processAudioData(session, frame());
        dialogueService.processAudioData(session, frame());
    }

    private static byte[] frame() {
        byte[] payload = new byte[60];
        ThreadLocalRandom.current().nextBytes(payload);
        return payload;
    }

    private static DeviceBO boundDevice() {
        DeviceBO device = new DeviceBO();
        device.setDeviceId("94:a9:90:2b:dd:18");
        device.setRoleId(1);
        device.setUserId(1);
        return device;
    }
}
