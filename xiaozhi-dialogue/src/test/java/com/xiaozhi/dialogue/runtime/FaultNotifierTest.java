package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.VerifyCodeBO;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.PlaybackResult;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.storage.service.StorageService;
import com.xiaozhi.storage.service.StorageServiceFactory;
import com.xiaozhi.utils.DateUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.socket.WebSocketSession;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 故障提示的几条规矩：同一会话 30 秒内只播一次（识别坏掉时噪声也会被当成说话，不限流设备会一直道歉）；
 * 连续识别失败要升级说法；有角色就用角色的声音，没有角色时用默认音色；
 * 连接已断、没有播放器、设备正在说别的话时不播。设备状态交给播放器在真正开播时切。
 */
@ExtendWith(MockitoExtension.class)
class FaultNotifierTest {

    private static final Instant START = Instant.parse("2026-09-22T10:00:00Z");

    @Mock
    private TtsServiceFactory ttsFactory;
    @Mock
    private TtsService defaultTts;
    @Mock
    private Persona persona;
    @Mock
    private Player player;
    @Mock
    private WebSocketSession springSession;

    private FaultNotifier notifier;
    private WebSocketChatSession session;

    @BeforeEach
    void setUp() {
        clockAt(START);
        notifier = new FaultNotifier();
        ReflectionTestUtils.setField(notifier, "ttsFactory", ttsFactory);
        lenient().when(springSession.getId()).thenReturn("s-1");
        lenient().when(springSession.isOpen()).thenReturn(true);
        session = new WebSocketChatSession(springSession);
        session.getDialogueContext().ensurePlayer(() -> player);
        session.getDialogueContext().ensurePersona(() -> persona);
    }

    @AfterEach
    void resetClock() {
        DateUtils.reset();
    }

    @Test
    void speaksOneOfTheNoticesPhrasesInTheRolesVoice() {
        assertThat(notifier.onSessionUnavailable(session)).isTrue();

        verify(persona).say(argThat(text -> FaultNotice.UNAVAILABLE.phrases().contains(text)));
        verify(ttsFactory, never()).getDefaultTtsService();
        // 状态由播放器开播时切，这里预占了就可能留下没有出口的 SPEAKING
        assertThat(session.getDeviceState()).isNotEqualTo(DeviceState.SPEAKING);
    }

    @Test
    void repeatedSttFailuresEscalateAndSuccessResetsTheCount() {
        notifier.onSttFailed(session);
        verify(persona).say(argThat(text -> FaultNotice.MISHEARD.phrases().contains(text)));

        clockAt(START.plus(FaultNotifier.NOTICE_INTERVAL).plusSeconds(1));
        notifier.onSttFailed(session);
        verify(persona).say(argThat(text -> FaultNotice.CANNOT_HEAR.phrases().contains(text)));

        notifier.onSttSucceeded(session);
        assertThat(session.getDialogueContext().recordSttFailure()).isEqualTo(1);
    }

    @Test
    void noticesAreThrottledPerSession() {
        notifier.onSttUnavailable(session);
        clockAt(START.plus(FaultNotifier.NOTICE_INTERVAL).minusSeconds(1));
        assertThat(notifier.onDialogueFailed(session)).isFalse();
        verify(persona, times(1)).say(anyString());

        clockAt(START.plus(FaultNotifier.NOTICE_INTERVAL).plusSeconds(1));
        assertThat(notifier.onDialogueFailed(session)).isTrue();
        verify(persona, times(2)).say(anyString());
    }

    /** 会话没建起来就没有角色，只能用默认音色说 */
    @Test
    void sessionWithoutAPersonaUsesTheDefaultVoice() {
        session.getDialogueContext().takePersona();
        when(ttsFactory.getDefaultTtsService()).thenReturn(defaultTts);

        assertThat(notifier.onSessionUnavailable(session)).isTrue();

        verify(ttsFactory).getDefaultTtsService();
    }

    /** 设备正在说别的话（如上一轮回复）时不插一句道歉 */
    @Test
    void deviceSpeakingSomethingElseIsLeftAlone() {
        when(player.hasContent()).thenReturn(true);

        assertThat(notifier.onSttFailed(session)).isFalse();

        verify(persona, never()).say(anyString());
    }

    @Test
    void failedReplyIsHandedBackForThePersonaToSay() {
        assertThat(notifier.replyFailed(session))
                .hasValueSatisfying(text -> assertThat(FaultNotice.DISTRACTED.phrases()).contains(text));
        // 同样受限流：刚说过一句就不再给
        assertThat(notifier.replyFailed(session)).isEmpty();
        verify(persona, never()).say(anyString());
    }

    @Test
    void closedConnectionIsLeftAlone() {
        when(springSession.isOpen()).thenReturn(false);

        assertThat(notifier.onSttFailed(session)).isFalse();

        verify(persona, never()).say(anyString());
    }

    @Test
    void sessionWithoutAPlayerIsLeftAlone() {
        session = new WebSocketChatSession(springSession);
        session.getDialogueContext().ensurePersona(() -> persona);

        assertThat(notifier.onSttFailed(session)).isFalse();

        verify(persona, never()).say(anyString());
    }

    @Test
    void bindingNotifierUploadsFirstCodeReusesExistingDegradesAndThrottles(@TempDir Path tempDir) throws Exception {
        BindingNotifier binding = new BindingNotifier();
        DeviceService deviceService = mock(DeviceService.class);
        TtsServiceFactory bindingTtsFactory = mock(TtsServiceFactory.class);
        StorageServiceFactory storageFactory = mock(StorageServiceFactory.class);
        StorageService storage = mock(StorageService.class);
        PersonaFactory personaFactory = mock(PersonaFactory.class);
        TtsService tts = mock(TtsService.class);
        ReflectionTestUtils.setField(binding, "deviceService", deviceService);
        ReflectionTestUtils.setField(binding, "ttsFactory", bindingTtsFactory);
        ReflectionTestUtils.setField(binding, "storageServiceFactory", storageFactory);
        ReflectionTestUtils.setField(binding, "runtimePathConfig", new RuntimePathConfig());
        ReflectionTestUtils.setField(binding, "personaFactory", personaFactory);

        DeviceBO unbound = new DeviceBO();
        unbound.setDeviceId("dev-new");
        unbound.setType("esp32");
        VerifyCodeBO code = new VerifyCodeBO();
        code.setCode("123456");
        Path wav = tempDir.resolve("code.wav");
        Files.write(wav, new byte[]{1, 2, 3});
        CompletableFuture<PlaybackResult> firstPlay = new CompletableFuture<>();
        when(personaFactory.playerOf(session)).thenReturn(player);
        when(deviceService.generateCode("dev-new", "s-1", "esp32")).thenReturn(code);
        when(bindingTtsFactory.getDefaultTtsService()).thenReturn(tts);
        when(tts.textToSpeech(anyString())).thenReturn(wav);
        when(storageFactory.getStorageService()).thenReturn(storage);
        when(storage.upload(eq(wav), eq("audio/verifycode/code.wav"))).thenReturn("audio/verifycode/code.wav");
        when(player.play(eq("123456"), any(byte[].class), eq("code.wav"))).thenReturn(firstPlay);

        binding.notifyUnbound(session, unbound);
        // 播完前再次触发被去重拦下
        binding.notifyUnbound(session, unbound);
        verify(player, timeout(2000).times(1)).play(eq("123456"), any(byte[].class), eq("code.wav"));
        verify(deviceService, timeout(2000)).updateCodeAudioPath("dev-new", "s-1", "123456", "audio/verifycode/code.wav");

        // 播完释放后再触发：命中已有 audioPath 直接下载
        firstPlay.complete(PlaybackResult.COMPLETED);
        VerifyCodeBO cachedCode = new VerifyCodeBO();
        cachedCode.setCode("654321");
        cachedCode.setAudioPath("audio/verifycode/old.wav");
        when(deviceService.generateCode("dev-new", "s-1", "esp32")).thenReturn(cachedCode);
        when(storageFactory.downloadFrom("audio/verifycode/old.wav")).thenReturn(new byte[]{9, 8});
        when(player.play(eq("654321"), eq(new byte[]{9, 8}), eq("audio/verifycode/old.wav")))
                .thenReturn(CompletableFuture.completedFuture(PlaybackResult.COMPLETED));

        binding.notifyUnbound(session, unbound);
        verify(player, timeout(2000)).play(eq("654321"), eq(new byte[]{9, 8}), eq("audio/verifycode/old.wav"));

        // 上传失败仍播报但不写库
        VerifyCodeBO failUpload = new VerifyCodeBO();
        failUpload.setCode("777888");
        when(deviceService.generateCode("dev-new", "s-1", "esp32")).thenReturn(failUpload);
        when(storage.upload(eq(wav), eq("audio/verifycode/code.wav"))).thenThrow(new IOException("存储不可用"));
        when(player.play(eq("777888"), any(byte[].class), eq("code.wav")))
                .thenReturn(CompletableFuture.completedFuture(PlaybackResult.COMPLETED));

        binding.notifyUnbound(session, unbound);
        verify(player, timeout(2000)).play(eq("777888"), any(byte[].class), eq("code.wav"));
        verify(deviceService, times(1)).updateCodeAudioPath(anyString(), anyString(), anyString(), anyString());

        // 已有路径下载为空时不播报且立即释放防抖标记
        VerifyCodeBO missingAudio = new VerifyCodeBO();
        missingAudio.setCode("999000");
        missingAudio.setAudioPath("audio/verifycode/missing.wav");
        when(deviceService.generateCode("dev-new", "s-1", "esp32")).thenReturn(missingAudio);
        when(storageFactory.downloadFrom("audio/verifycode/missing.wav")).thenReturn(null);

        binding.notifyUnbound(session, unbound);
        verify(storageFactory, timeout(2000)).downloadFrom("audio/verifycode/missing.wav");
        verify(player, never()).play(eq("999000"), any(byte[].class), anyString());
    }

    private static void clockAt(Instant instant) {
        DateUtils.use(Clock.fixed(instant, ZoneOffset.UTC));
    }
}
