package com.xiaozhi.ai.tts.providers;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import com.xiaozhi.ai.tts.TtsFailedException;
import com.xiaozhi.ai.tts.TtsRetryPolicy;
import com.xiaozhi.ai.tts.TtsService;
import com.xiaozhi.ai.tts.XiaozhiTtsOptions;
import com.xiaozhi.common.model.bo.ConfigBO;

import cn.xfyun.api.TtsClient;
import cn.xfyun.model.response.TtsResponse;
import cn.xfyun.service.tts.AbstractTtsWebSocketListener;
import okhttp3.Response;
import okhttp3.WebSocket;

import lombok.extern.slf4j.Slf4j;
/**
 * 讯飞语音合成服务
 */
@Slf4j
public class XfyunTtsService implements TtsService {
    private static final String PROVIDER_NAME = "xfyun";
    private static final long RECOGNITION_TIMEOUT_MS = 60_000;

    private final XiaozhiTtsOptions options;
    private final String outputPath;
    private final String appId;
    private final String apiKey;
    private final String apiSecret;

    public XfyunTtsService(ConfigBO config, String voiceName, Double pitch, Double speed, String outputPath) {
        this.options = XiaozhiTtsOptions.builder().voiceName(voiceName).pitch(pitch).speed(speed).build();
        this.outputPath = outputPath;
        this.appId = config.getAppId();
        this.apiKey = config.getApiKey();
        this.apiSecret = config.getApiSecret();
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    @Override
    public XiaozhiTtsOptions getOptions() {
        return options;
    }

    @Override
    public String audioFormat() {
        return "mp3";
    }

    @Override
    public Path textToSpeech(String text) throws Exception {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("文本内容为空");
        }
        return TtsRetryPolicy.synthesizeFile(() -> {
            Path audioFile = Path.of(outputPath, getAudioFileName());
            if (!sendRequest(text, audioFile.toFile())) {
                throw new TtsFailedException("讯飞语音合成失败");
            }
            return audioFile;
        });
    }

    private TtsClient buildClient(String aue) throws Exception {
        return new TtsClient.Builder()
                .signature(appId, apiKey, apiSecret)
                .aue(aue)
                .vcn(getVoiceName())
                .speed(toXfyunScale(getSpeed()))
                .pitch(toXfyunScale(getPitch()))
                .build();
    }

    private boolean sendRequest(String text, File file) throws Exception {
        CountDownLatch recognitionLatch = new CountDownLatch(1);
        AtomicBoolean succeeded = new AtomicBoolean();
        try {
            buildClient("lame").send(text, new AbstractTtsWebSocketListener() {
                //返回格式为音频文件的二进制数组bytes
                @Override
                public void onSuccess(byte[] bytes) {
                    try {
                        try (FileOutputStream outputStream = new FileOutputStream(file)) {
                            outputStream.write(bytes);
                            outputStream.flush();
                        }

                        // 验证文件已成功写入
                        if (!file.exists() || file.length() == 0) {
                            throw new TtsFailedException("音频文件写入失败");
                        }
                        succeeded.set(true);

                    } catch (Exception e) {
                        log.warn("写入讯飞合成的音频文件失败", e);
                        throw new TtsFailedException("写入音频文件失败", e);
                    } finally {
                        // 最后确保countDown被调用
                        recognitionLatch.countDown();
                    }
                }

                //授权失败通过throwable.getMessage()获取对应错误信息
                @Override
                public void onFail(WebSocket webSocket, Throwable throwable, Response response) {
                    log.warn("讯飞语音合成失败", throwable);
                    recognitionLatch.countDown();
                }

                //业务失败通过ttsResponse获取错误码和错误信息
                @Override
                public void onBusinessFail(WebSocket webSocket, TtsResponse ttsResponse) {
                    log.warn("讯飞语音合成返回业务错误: {}", ttsResponse);
                    recognitionLatch.countDown();
                }
            });
        } catch (Exception e) {
            recognitionLatch.countDown();
            throw new Exception("发送TTS请求失败", e);
        }
        // 等待语音合成完成或超时
        boolean recognized = recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        if (!recognized) {
            log.warn("讯飞云语音合成超时");
            return false;
        }
        return succeeded.get();
    }


    /** 将语速/音调（0.5-2.0，1.0 常速）映射到讯飞 0-100 刻度（0.5→0、1.0→50、2.0→100） */
    static int toXfyunScale(Double rate) {
        double value = rate == null ? 1.0d : rate;
        int scaled = value <= 1.0d
                ? (int) Math.round((value - 0.5d) * 100d)
                : (int) Math.round(50d + (value - 1.0d) * 50d);
        return Math.max(0, Math.min(100, scaled));
    }
}