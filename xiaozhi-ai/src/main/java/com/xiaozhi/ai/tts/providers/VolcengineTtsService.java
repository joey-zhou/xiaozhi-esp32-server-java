package com.xiaozhi.ai.tts.providers;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.xiaozhi.ai.tts.TtsFailedException;
import com.xiaozhi.ai.tts.TtsRetryPolicy;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.XiaozhiTtsOptions;
import com.xiaozhi.ai.utils.HttpUtil;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.AudioUtils;
import lombok.extern.slf4j.Slf4j;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okio.BufferedSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Base64;
import java.util.UUID;

@Slf4j
public class VolcengineTtsService implements TtsService {

    private static final String PROVIDER_NAME = "volcengine";
    private static final String API_URL = "https://openspeech.bytedance.com/api/v3/tts/unidirectional";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");
    private static final String RESOURCE_ID_TTS_2_0 = "seed-tts-2.0";
    private static final int CODE_SUCCESS = 20000000;

    private final String outputPath;
    private final String accessToken;
    private final XiaozhiTtsOptions options;
    private final OkHttpClient client = HttpUtil.client;

    public VolcengineTtsService(ConfigBO config, String voiceName, Double pitch, Double speed, String outputPath) {
        this.options = XiaozhiTtsOptions.builder().voiceName(voiceName).pitch(pitch).speed(speed).build();
        this.outputPath = outputPath;
        this.accessToken = config.getApiKey();
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    @Override
    public XiaozhiTtsOptions getOptions() {
        return options;
    }

    String resolveResourceId() {
        return RESOURCE_ID_TTS_2_0;
    }

    /** 倍率（0.5~2.0，默认 1.0）换算为 v3 的 speech_rate（[-50, 100]） */
    static int toV3Rate(Double ratio) {
        if (ratio == null) {
            return 0;
        }
        long value = Math.round((ratio - 1.0d) * 100.0d);
        return (int) Math.max(-50, Math.min(100, value));
    }

    /** 音调倍率换算为 v3 的 post_process.pitch（半音数 [-12, 12]） */
    static int toV3Pitch(Double ratio) {
        if (ratio == null || ratio <= 0) {
            return 0;
        }
        long value = Math.round(12.0d * (Math.log(ratio) / Math.log(2)));
        return (int) Math.max(-12, Math.min(12, value));
    }

    private JsonObject buildAudioParams() {
        JsonObject audioParams = new JsonObject();
        audioParams.addProperty("format", "pcm");
        audioParams.addProperty("sample_rate", AudioUtils.SAMPLE_RATE);
        audioParams.addProperty("speech_rate", toV3Rate(getSpeed()));
        return audioParams;
    }

    private void appendPostProcess(JsonObject reqParams) {
        int pitch = toV3Pitch(getPitch());
        if (pitch != 0) {
            JsonObject postProcess = new JsonObject();
            postProcess.addProperty("pitch", pitch);
            reqParams.add("post_process", postProcess);
        }
    }

    @Override
    public Path textToSpeech(String text) throws Exception {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("文本内容为空");
        }
        return TtsRetryPolicy.synthesizeFile(() -> {
            Path audioFile = Path.of(outputPath, getAudioFileName());
            if (!sendRequest(text, audioFile)) {
                throw new TtsFailedException("火山语音合成失败");
            }
            return audioFile;
        });
    }

    /** 调用单向流式 HTTP Chunked 合成接口，按块累加 PCM 后落盘 WAV */
    private boolean sendRequest(String text, Path audioFile) throws Exception {
        try {
            JsonObject reqParams = new JsonObject();
            reqParams.addProperty("text", text);
            reqParams.addProperty("speaker", getVoiceName());
            reqParams.add("audio_params", buildAudioParams());
            appendPostProcess(reqParams);

            JsonObject requestJson = new JsonObject();
            requestJson.add("req_params", reqParams);

            Request request = new Request.Builder()
                    .url(API_URL)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("X-Api-Key", accessToken)
                    .addHeader("X-Api-Resource-Id", resolveResourceId())
                    .addHeader("X-Api-Request-Id", UUID.randomUUID().toString())
                    .post(RequestBody.create(JSON, requestJson.toString()))
                    .build();

            try (Response response = client.newCall(request).execute()) {
                if (!response.isSuccessful()) {
                    String errorBody = response.body() != null ? response.body().string() : "无响应体";
                    log.warn("火山TTS请求失败: {} {}, 错误信息: {}", response.code(), response.message(), errorBody);
                    log.debug("合成失败的文本: {}", text);
                    return false;
                }
                if (response.body() == null) {
                    log.warn("火山TTS响应体为空");
                    return false;
                }
                byte[] pcm = readChunkedPcm(response.body().source());
                if (pcm == null) {
                    return false;
                }
                if (pcm.length == 0) {
                    log.warn("火山TTS响应里没有音频数据，文本长度 {}", text.length());
                    log.debug("没合成出音频的文本: {}", text);
                    return false;
                }
                AudioUtils.saveAsWav(audioFile, pcm);
                return true;
            }
        } catch (Exception e) {
            throw new Exception("发送TTS请求失败", e);
        }
    }

    private byte[] readChunkedPcm(BufferedSource source) throws IOException {
        ByteArrayOutputStream pcmBuffer = new ByteArrayOutputStream();
        String line;
        while ((line = source.readUtf8Line()) != null) {
            if (line.isBlank()) {
                continue;
            }
            JsonObject chunk;
            try {
                chunk = JsonParser.parseString(line).getAsJsonObject();
            } catch (Exception e) {
                log.debug("跳过无法解析的响应分块: {}", line);
                continue;
            }
            if (chunk.has("code")) {
                int chunkCode = chunk.get("code").getAsInt();
                if (chunkCode != 0 && chunkCode != CODE_SUCCESS) {
                    log.warn("火山TTS返回错误: code={}, message={}", chunkCode,
                            chunk.has("message") ? chunk.get("message").getAsString() : "");
                    return null;
                }
            }
            if (chunk.has("data") && !chunk.get("data").isJsonNull()) {
                String base64Audio = chunk.get("data").getAsString();
                if (!base64Audio.isEmpty()) {
                    pcmBuffer.write(Base64.getDecoder().decode(base64Audio));
                }
            }
        }
        return pcmBuffer.toByteArray();
    }
}
