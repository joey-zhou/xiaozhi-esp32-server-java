package com.xiaozhi.communication.server.websocket;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.common.DeviceState;
import com.xiaozhi.communication.common.MessageHandler;
import com.xiaozhi.communication.common.SessionManager;
import com.xiaozhi.communication.domain.AudioParams;
import com.xiaozhi.communication.domain.HelloMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketMessage;
import org.springframework.web.socket.WebSocketSession;

import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** WebSocket 传输层不变量：二进制协议 v1/v2/v3 编解码与降级、AudioParams 校验、音频流终结与唤醒词缓冲上限 */
@ExtendWith(MockitoExtension.class)
class WebSocketTransportTest {

    private static final String SESSION_ID = "ws-session-1";
    private static final byte[] OPUS = {0x0A, 0x0B, 0x0C};

    @Mock
    private SessionManager sessionManager;
    @Mock
    private MessageHandler messageHandler;
    @Mock
    private WebSocketSession springSession;

    @InjectMocks
    private WebSocketHandler handler;

    private WebSocketChatSession chatSession;

    @BeforeEach
    void setUp() {
        lenient().when(springSession.getId()).thenReturn(SESSION_ID);
        chatSession = new WebSocketChatSession(springSession);
        chatSession.setDevice(new DeviceBO());
        lenient().when(sessionManager.getSession(SESSION_ID)).thenReturn(chatSession);
    }

    @Test
    void binaryCodecRoundTripsVersionsAndRejectsMalformedFrames() {
        BinaryProtocolCodec.Frame v1 = BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V1,
                BinaryProtocolCodec.encode(BinaryProtocolCodec.VERSION_V1, OPUS, 123L));
        assertThat(v1.payload()).isEqualTo(OPUS);
        assertThat(v1.timestamp()).isZero();

        long highBitTs = 0x8000_0055L;
        BinaryProtocolCodec.Frame v2 = BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V2,
                BinaryProtocolCodec.encode(BinaryProtocolCodec.VERSION_V2, OPUS, highBitTs));
        assertThat(v2).isNotNull();
        assertThat(v2.payload()).isEqualTo(OPUS);
        assertThat(v2.timestamp()).isEqualTo(highBitTs);
        assertThat(BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V2, new byte[10])).isNull();

        BinaryProtocolCodec.Frame v3 = BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V3,
                BinaryProtocolCodec.encode(BinaryProtocolCodec.VERSION_V3, OPUS, 999L));
        assertThat(v3).isNotNull();
        assertThat(v3.payload()).isEqualTo(OPUS);
        assertThat(v3.timestamp()).isZero();
        assertThat(BinaryProtocolCodec.decode(BinaryProtocolCodec.VERSION_V3, new byte[2])).isNull();
    }

    @Test
    void handlerNegotiatesProtocolVersionAndDowngradesMalformedV2Frames() throws Exception {
        handler.handleTextMessage(springSession, new TextMessage("{\"type\":\"hello\",\"version\":2}"));
        assertThat(chatSession.getProtocolVersion()).isEqualTo(2);

        handler.handleTextMessage(springSession, new TextMessage("{\"type\":\"hello\"}"));
        assertThat(chatSession.getProtocolVersion()).isEqualTo(2);

        handler.handleTextMessage(springSession, new TextMessage("{\"type\":\"hello\",\"version\":9}"));
        assertThat(chatSession.getProtocolVersion()).isEqualTo(1);

        ArgumentCaptor<WebSocketMessage<?>> sent = ArgumentCaptor.forClass(WebSocketMessage.class);
        verify(springSession, times(3)).sendMessage(sent.capture());
        assertThat((String) sent.getAllValues().get(0).getPayload()).contains("\"version\":2");
        assertThat((String) sent.getAllValues().get(1).getPayload()).contains("\"version\":2");
        assertThat((String) sent.getAllValues().get(2).getPayload()).contains("\"version\":1");
        verify(messageHandler, times(3)).afterHello(eq(chatSession), any(HelloMessage.class));

        chatSession.setProtocolVersion(2);
        handler.handleBinaryMessage(springSession, new BinaryMessage(ByteBuffer.wrap(
                BinaryProtocolCodec.encode(2, OPUS, 0x12345678L))));
        verify(messageHandler).handleBinaryMessage(SESSION_ID, OPUS, 0x12345678L);

        byte[] rawOpus = new byte[40];
        rawOpus[15] = (byte) 250;
        handler.handleBinaryMessage(springSession, new BinaryMessage(ByteBuffer.wrap(rawOpus)));
        assertThat(chatSession.getProtocolVersion()).isEqualTo(1);
        verify(messageHandler).handleBinaryMessage(SESSION_ID, rawOpus, 0L);
    }

    @Test
    void audioStreamClosureWakeWordCapAndAudioParamsMismatchWork() {
        assertThatCode(() -> chatSession.closeAudioStream()).doesNotThrowAnyException();

        chatSession.createAudioStream();
        AtomicBoolean completed = new AtomicBoolean();
        chatSession.getAudioSinks().asFlux().subscribe(d -> {}, e -> {}, () -> completed.set(true));
        chatSession.closeAudioStream();
        assertThat(completed).isTrue();
        assertThat(chatSession.getAudioSinks()).isNull();

        chatSession.createAudioStream();
        chatSession.transitionTo(DeviceState.LISTENING);
        AtomicBoolean cleared = new AtomicBoolean();
        chatSession.getAudioSinks().asFlux().subscribe(d -> {}, e -> {}, () -> cleared.set(true));
        chatSession.clearAudioSinks();
        assertThat(cleared).isTrue();
        assertThat(chatSession.getDeviceState()).isEqualTo(DeviceState.IDLE);

        assertThat(chatSession.drainWakeWordAudio()).isEmpty();
        for (int i = 0; i < 150; i++) {
            chatSession.addWakeWordAudio(new byte[]{(byte) i});
        }
        List<byte[]> drained = chatSession.drainWakeWordAudio();
        assertThat(drained).hasSize(100);
        assertThat(chatSession.drainWakeWordAudio()).isEmpty();

        AudioParams first = AudioParams.serverCapability();
        AudioParams second = AudioParams.serverCapability();
        assertThat(first).isNotSameAs(second).isEqualTo(second);
        first.setSampleRate(24000);
        assertThat(AudioParams.serverCapability().getSampleRate()).isEqualTo(16000);
        assertThat(new AudioParams().mismatchAgainstServer()).isNull();
        assertThat(new AudioParams().setFormat("OPUS").setSampleRate(16000).setChannels(1).setFrameDuration(60)
                .mismatchAgainstServer()).isNull();
        assertThat(new AudioParams().setFormat("pcm").setSampleRate(8000).setChannels(2).setFrameDuration(20)
                .mismatchAgainstServer()).contains("格式=pcm", "采样率=8000", "声道=2", "帧时长=20ms");
    }
}
