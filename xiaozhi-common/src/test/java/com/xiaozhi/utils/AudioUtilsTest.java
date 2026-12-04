package com.xiaozhi.utils;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

/** PCM/WAV/Opus 编解码与重采样核心不变量。 */
class AudioUtilsTest {

    private static final List<byte[]> OPUS_FRAMES = List.of(
            new byte[]{(byte) 0xF8, 1, 2, 3}, new byte[]{(byte) 0xF8, 4, 5}, new byte[]{(byte) 0xF8, 6});

    @Test
    void joinHandlesEmptyAndNull() {
        assertThat(AudioUtils.joinPcmFrames(List.of())).isEmpty();
        assertThat(AudioUtils.joinPcmFrames(null)).isEmpty();
        assertThat(AudioUtils.joinPcmFrames(List.of(new byte[]{1, 2}, new byte[]{3, 4}))).containsExactly(1, 2, 3, 4);
    }

    @Test
    void pcm16ToFloatsDecodesLittleEndianSignedRange() {
        byte[] pcm = {0x00, 0x00, 0x00, (byte) 0x80, (byte) 0xFF, 0x7F, 0x00, 0x01};
        float[] floats = AudioUtils.pcm16ToFloats(pcm);

        assertThat(floats).hasSize(4);
        assertThat(floats[0]).isEqualTo(0.0f);
        assertThat(floats[1]).isCloseTo(-1.0f, within(0.000015f));
        assertThat(floats[2]).isCloseTo(32767.0f / 32768.0f, within(0.000001f));
        assertThat(floats[3]).isCloseTo(256.0f / 32768.0f, within(0.000001f));
    }

    @Test
    void wavToPcmResamplesToServerRate() throws IOException {
        byte[] mono16k = sinePcm(16000, 1600);
        assertThat(AudioUtils.wavToPcm(wav(16000, mono16k))).isEqualTo(mono16k);
        assertThat(AudioUtils.resamplePcm(mono16k, 16000, 16000)).isSameAs(mono16k);
        assertThat(AudioUtils.wavToPcm(wav(24000, sinePcm(24000, 2400)))).hasSize(3200);
        assertThat(AudioUtils.wavToPcm(wav(8000, sinePcm(8000, 800)))).hasSize(3200);
        assertThat(AudioUtils.wavToPcm(wav(22050, sinePcm(22050, 22050))).length / 2).isBetween(15999, 16001);
    }

    @Test
    void wavToPcmRejectsMalformedHeaders() throws IOException {
        assertThatThrownBy(() -> AudioUtils.wavToPcm("short".getBytes(StandardCharsets.UTF_8)))
                .isInstanceOf(IOException.class)
                .hasMessage("无效的WAV数据");

        byte[] wrongMagic = wav(16000, sinePcm(16000, 160));
        wrongMagic[0] = 'X';
        assertThatThrownBy(() -> AudioUtils.wavToPcm(wrongMagic))
                .isInstanceOf(IOException.class)
                .hasMessage("不是有效的WAV文件格式");

        byte[] noData = Arrays.copyOf(wav(16000, sinePcm(16000, 160)), 44);
        System.arraycopy("LIST".getBytes(StandardCharsets.US_ASCII), 0, noData, 36, 4);
        assertThatThrownBy(() -> AudioUtils.wavToPcm(noData))
                .isInstanceOf(IOException.class)
                .hasMessage("在WAV文件中找不到data子块");
    }

    @Test
    void opusSaveAndReadRoundTripFromFileAndStream(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("a.opus");
        AudioUtils.saveAsOpus(OPUS_FRAMES, file.toString());

        assertThat(AudioUtils.readOpus(file.toFile())).containsExactlyElementsOf(OPUS_FRAMES);
        try (InputStream in = Files.newInputStream(file)) {
            assertThat(AudioUtils.readOpus(in)).containsExactlyElementsOf(OPUS_FRAMES);
        }

        Path empty = Files.createFile(dir.resolve("empty.opus"));
        Path broken = Files.write(dir.resolve("broken.opus"), new byte[]{1, 2, 3, 4});
        assertThat(AudioUtils.readOpus(empty.toFile())).isEmpty();
        assertThat(AudioUtils.readOpus(broken.toFile())).isEmpty();
    }

    private static byte[] sinePcm(int sampleRate, int sampleCount) {
        byte[] pcm = new byte[sampleCount * 2];
        for (int i = 0; i < sampleCount; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440 * i / sampleRate) * 8000);
            pcm[i * 2] = (byte) (v & 0xFF);
            pcm[i * 2 + 1] = (byte) ((v >> 8) & 0xFF);
        }
        return pcm;
    }

    private static byte[] wav(int sampleRate, byte[] pcm) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeBytes("RIFF");
            out.writeInt(Integer.reverseBytes(36 + pcm.length));
            out.writeBytes("WAVE");
            out.writeBytes("fmt ");
            out.writeInt(Integer.reverseBytes(16));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeShort(Short.reverseBytes((short) 1));
            out.writeInt(Integer.reverseBytes(sampleRate));
            out.writeInt(Integer.reverseBytes(sampleRate * 2));
            out.writeShort(Short.reverseBytes((short) 2));
            out.writeShort(Short.reverseBytes((short) 16));
            out.writeBytes("data");
            out.writeInt(Integer.reverseBytes(pcm.length));
            out.write(pcm);
        }
        return bytes.toByteArray();
    }
}
