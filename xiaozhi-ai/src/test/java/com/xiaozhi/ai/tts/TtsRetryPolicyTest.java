package com.xiaozhi.ai.tts;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 整句合成的重试只在这一处：失败重来，不返回 null，参数错与排队被拒不重试 */
class TtsRetryPolicyTest {

    @TempDir
    Path dir;

    private final AtomicInteger attempts = new AtomicInteger();

    @Test
    void aTransientFailureIsRetried() throws Exception {
        Path audio = Files.writeString(dir.resolve("a.wav"), "x");

        Path result = TtsRetryPolicy.synthesizeFile(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new TtsFailedException("上游 503");
            }
            return audio;
        });

        assertThat(result).isEqualTo(audio);
        assertThat(attempts).hasValue(2);
    }

    @Test
    void aMissingFileCountsAsFailureAndTheLastErrorIsThrown() {
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            return dir.resolve("never-written.wav");
        })).isInstanceOf(TtsFailedException.class);

        assertThat(attempts).hasValue(TtsRetryPolicy.MAX_ATTEMPTS);
    }

    @Test
    void badInputAndOverloadAreNotRetried() {
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            throw new IllegalArgumentException("文本内容为空");
        })).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TtsRetryPolicy.synthesizeFile(() -> {
            attempts.incrementAndGet();
            throw new TtsOverloadException("排队已满");
        })).isInstanceOf(TtsOverloadException.class);

        assertThat(attempts).hasValue(2);
    }
}
