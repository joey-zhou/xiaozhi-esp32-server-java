package com.xiaozhi.dialogue.playback;

import com.xiaozhi.common.Speech;
import com.xiaozhi.communication.message.MessageSender;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;
import reactor.core.publisher.Flux;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

/** Player 基类不变量：已播回复句追踪、回声子序列匹配、停播回调与异常安全 abort */
class PlayerTest {

    @Test
    void recordsOnlyReplySentencesMatchesEchoesAndFiresStopCallback() {
        Player player = newPlayer();
        assertThat(player.spokenText()).isEmpty();
        player.sendSentenceStart("让我看看。", false);
        player.sendSentenceStart("第一句。", true);
        player.sendSentenceStart("第二句。", true);
        player.sendSentenceStart("你好，我在。", false);
        assertThat(player.spokenText()).isEqualTo("第一句。第二句。");

        player.resetSpokenSentences();
        player.sendSentenceStart("等我一下哈", false);
        player.sendSentenceStart("要不要再来一个？", true);
        assertThat(player.spokenText()).isEqualTo("要不要再来一个？");
        assertThat(player.recentlySpoke("等我一下哈。")).isTrue();
        assertThat(player.recentlySpoke("要不要再来一个")).isTrue();
        assertThat(player.recentlySpoke("再来一个")).isFalse();
        assertThat(player.recentlySpoke("")).isFalse();

        // 播放中启用子序列回声匹配，未播放时不启用
        Player sub = newPlayer();
        sub.sendSentenceStart("欸～听好啰，讲个冷到结冰的：", true);
        sub.sendSentenceStart("欸～刚才是不是有哪里不对？", true);
        assertThat(sub.recentlySpoke("讲个结冰的。")).isFalse();
        sub.setPlaying(true);
        assertThat(sub.recentlySpoke("讲个结冰的。")).isTrue();
        assertThat(sub.recentlySpoke("哎，刚才是")).isTrue();
        assertThat(sub.recentlySpoke("刚才")).isFalse();
        assertThat(sub.recentlySpoke("哪里不对，我没听懂")).isFalse();
        assertThat(Player.subsequenceLength("讲个结冰的", "欸听好啰讲个冷到结冰的")).isEqualTo(5);
        assertThat(Player.subsequenceLength("abc", "")).isZero();

        AtomicBoolean stopped = new AtomicBoolean();
        sub.setOnPlaybackStopped(() -> stopped.set(true));
        sub.sendStop();
        assertThat(stopped).isTrue();
        assertThat(sub.isPlaying()).isFalse();
    }

    @Test
    void abortStillSendsTtsStopClosesRecorderAndRunsAfterChatWhenStopThrows() {
        MessageSender sender = mock(MessageSender.class);
        WebSocketSession springSession =
                mock(WebSocketSession.class);
        lenient().when(springSession.getId()).thenReturn("s1");
        WebSocketChatSession session = new WebSocketChatSession(springSession);
        ScheduledPlayer player = spy(new ScheduledPlayer(session, sender));
        OpusRecorder recorder = mock(OpusRecorder.class);
        player.setOpusRecorder(recorder);
        doThrow(new IllegalStateException("录音收尾出错")).when(player).stop();
        AtomicBoolean afterGoodbye = new AtomicBoolean();
        player.setFunctionAfterChat(() -> afterGoodbye.set(true));

        player.abort();

        verify(sender).sendTtsMessage(session, null, "stop");
        verify(recorder).onSendStop();
        assertThat(afterGoodbye).isTrue();
    }

    private static Player newPlayer() {
        return new Player(new WebSocketChatSession("s1"), mock(MessageSender.class)) {
            @Override
            public CompletableFuture<PlaybackResult> play(Flux<Speech> speechFlux, ReplyTag tag) {
                return CompletableFuture.completedFuture(PlaybackResult.COMPLETED);
            }
        };
    }
}
