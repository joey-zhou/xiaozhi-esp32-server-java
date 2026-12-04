package com.xiaozhi.utils;

import io.github.jaredmdobson.concentus.OpusException;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Opus 流式/批量帧对齐、参考 PCM 与按需编解码器懒初始化。 */
class OpusProcessorTest {

    private static final int FRAME_SIZE = AudioUtils.FRAME_SIZE;

    private static byte[] pcm(int samples) {
        byte[] pcm = new byte[samples * 2];
        for (int i = 0; i < samples; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440 * i / AudioUtils.SAMPLE_RATE) * 12000);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    private static byte[] slice(byte[] pcm, int fromSample, int count) {
        return Arrays.copyOfRange(pcm, fromSample * 2, (fromSample + count) * 2);
    }

    private static OpusProcessor.LeftoverState stateOf(OpusProcessor processor) {
        return (OpusProcessor.LeftoverState) ReflectionTestUtils.getField(processor, "leftoverStates");
    }

    @Test
    void streamingCarriesLeftoverAndMatchesEncodedPcm() {
        OpusProcessor processor = new OpusProcessor();
        byte[] first = pcm(FRAME_SIZE + 40);
        byte[] second = pcm(FRAME_SIZE - 40);

        List<OpusProcessor.EncodedFrame> f1 = processor.pcmToOpus(first, true);
        assertThat(f1).hasSize(1);
        assertThat(f1.get(0).pcm()).isEqualTo(slice(first, 0, FRAME_SIZE));
        assertThat(stateOf(processor).leftoverCount).isEqualTo(40);

        List<OpusProcessor.EncodedFrame> f2 = processor.pcmToOpus(second, true);
        assertThat(f2).hasSize(1);
        byte[] expected = new byte[FRAME_SIZE * 2];
        System.arraycopy(slice(first, FRAME_SIZE, 40), 0, expected, 0, 40 * 2);
        System.arraycopy(slice(second, 0, FRAME_SIZE - 40), 0, expected, 40 * 2, (FRAME_SIZE - 40) * 2);
        assertThat(f2.get(0).pcm()).isEqualTo(expected);
        assertThat(stateOf(processor).leftoverCount).isZero();
    }

    @Test
    void flushPadsRemainderWithSilenceAndDiscardDropsIt() throws OpusException {
        OpusProcessor processor = new OpusProcessor();
        byte[] input = pcm(FRAME_SIZE + 40);
        processor.pcmToOpus(input, true);

        List<OpusProcessor.EncodedFrame> tail = processor.flushLeftover();
        assertThat(tail).hasSize(1);
        assertThat(new OpusProcessor().opusToPcm(tail.get(0).opus())).hasSize(FRAME_SIZE * 2);
        byte[] expectedPcm = new byte[FRAME_SIZE * 2];
        System.arraycopy(slice(input, FRAME_SIZE, 40), 0, expectedPcm, 0, 40 * 2);
        assertThat(tail.get(0).pcm()).isEqualTo(expectedPcm);
        assertThat(processor.flushLeftover()).isEmpty();

        processor.pcmToOpus(pcm(FRAME_SIZE + 40), true);
        processor.discardLeftover();
        assertThat(stateOf(processor).leftoverCount).isZero();
        assertThat(processor.flushLeftover()).isEmpty();
    }

    @Test
    void nonStreamingPadsRemainderAndMatchesStreamingOutput() {
        byte[] twoFrames = pcm(FRAME_SIZE * 2);
        List<OpusProcessor.EncodedFrame> streamed = new OpusProcessor().pcmToOpus(twoFrames, true);
        List<OpusProcessor.EncodedFrame> batched = new OpusProcessor().pcmToOpus(twoFrames, false);
        assertThat(streamed).hasSize(2);
        assertThat(streamed.get(0).opus()).isEqualTo(batched.get(0).opus());
        assertThat(streamed.get(1).opus()).isEqualTo(batched.get(1).opus());

        OpusProcessor p = new OpusProcessor();
        assertThat(p.pcmToOpus(pcm(FRAME_SIZE + 40), false)).hasSize(2);
        assertThat(p.flushLeftover()).isEmpty();
    }

    @Test
    void edgeInputsProduceExpectedFrames() {
        OpusProcessor processor = new OpusProcessor();
        assertThat(processor.pcmToOpus(null, true)).isEmpty();
        assertThat(processor.pcmToOpus(new byte[1], true)).isEmpty();

        byte[] odd = new byte[(FRAME_SIZE + 40) * 2 + 1];
        System.arraycopy(pcm(FRAME_SIZE + 40), 0, odd, 0, odd.length - 1);
        assertThat(processor.pcmToOpus(odd, true)).hasSize(1);
        assertThat(stateOf(processor).leftoverCount).isEqualTo(40);
    }

    @Test
    void silenceFrameIsCachedAndLazyCodecsInitByDirection() throws OpusException {
        byte[] silence = OpusProcessor.silenceFrame();
        assertThat(OpusProcessor.silenceFrame()).isSameAs(silence);
        assertThat(OpusProcessor.silencePcm()).hasSize(FRAME_SIZE * 2).containsOnly((byte) 0);
        assertThat(new OpusProcessor().opusToPcm(silence)).hasSize(FRAME_SIZE * 2);

        OpusProcessor encodeOnly = new OpusProcessor();
        encodeOnly.pcmToOpus(pcm(FRAME_SIZE), false);
        assertThat(ReflectionTestUtils.getField(encodeOnly, "encoder")).isNotNull();
        assertThat(ReflectionTestUtils.getField(encodeOnly, "decoder")).isNull();

        OpusProcessor decodeOnly = new OpusProcessor();
        decodeOnly.opusToPcm(silence);
        assertThat(ReflectionTestUtils.getField(decodeOnly, "decoder")).isNotNull();
        assertThat(ReflectionTestUtils.getField(decodeOnly, "encoder")).isNull();
    }
}
