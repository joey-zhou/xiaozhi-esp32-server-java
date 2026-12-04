package com.xiaozhi.ai.stt.providers;

import cn.xfyun.model.response.iat.IatResponse;
import cn.xfyun.model.response.iat.Text;
import com.google.gson.JsonObject;
import com.xiaozhi.ai.stt.SttResult;
import com.xiaozhi.ai.stt.SttService;
import com.xiaozhi.ai.utils.HttpUtil;
import com.xiaozhi.common.annotation.MonitoredOperation;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.utils.DateUtils;
import lombok.extern.slf4j.Slf4j;
import okhttp3.HttpUrl;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.URL;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static cn.xfyun.util.StringUtils.gson;

/**
 * 讯飞听写 WebSocket 流式语音识别服务（支持 wpgs 动态修正）。
 */
@Slf4j
public class XfyunSttService implements SttService {

    public static final int StatusFirstFrame = 0;
    public static final int StatusContinueFrame = 1;
    public static final int StatusLastFrame = 2;

    private static final String PROVIDER_NAME = "xfyun";
    private static final long RECOGNITION_TIMEOUT_MS = 90_000;
    private static final int QUEUE_TIMEOUT_MS = 100;
    private static final String HOST_URL = "https://iat-api.xfyun.cn/v2/iat";

    private final String secretId;
    private final String secretKey;
    private final String appId;

    public XfyunSttService(ConfigBO config) {
        this.secretId = config != null ? config.getApiKey() : null;
        this.secretKey = config != null ? config.getApiSecret() : null;
        this.appId = config != null ? config.getAppId() : null;
    }

    @Override
    public String getProviderName() {
        return PROVIDER_NAME;
    }

    private void handleResultText(Text textObject, List<Text> resultSegments) {
        synchronized (resultSegments) {
            if ("rpl".equals(textObject.getPgs()) && textObject.getRg() != null && textObject.getRg().length == 2) {
                int start = textObject.getRg()[0] - 1;
                int end = textObject.getRg()[1] - 1;
                for (int i = start; i <= end && i < resultSegments.size(); i++) {
                    resultSegments.get(i).setDeleted(true);
                }
            }
            resultSegments.add(textObject);
        }
    }

    private String getFinalResult(List<Text> resultSegments) {
        StringBuilder finalResult = new StringBuilder();
        synchronized (resultSegments) {
            for (Text text : resultSegments) {
                if (text != null && !text.isDeleted()) {
                    finalResult.append(text.getText());
                }
            }
        }
        return finalResult.toString();
    }

    private String getAuthUrl(String apiKey, String apiSecret) throws Exception {
        URL url = URI.create(HOST_URL).toURL();
        SimpleDateFormat format = new SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss z", Locale.US);
        format.setTimeZone(TimeZone.getTimeZone("GMT"));
        String date = format.format(Date.from(DateUtils.instant()));

        String signatureOrigin = "host: " + url.getHost() + "\n"
                + "date: " + date + "\n"
                + "GET " + url.getPath() + " HTTP/1.1";

        Charset charset = StandardCharsets.UTF_8;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(apiSecret.getBytes(charset), "HmacSHA256"));
        String sha = Base64.getEncoder().encodeToString(mac.doFinal(signatureOrigin.getBytes(charset)));
        String authorization = String.format("api_key=\"%s\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"%s\"",
                apiKey, sha);

        return Objects.requireNonNull(HttpUrl.parse("https://" + url.getHost() + url.getPath()))
                .newBuilder()
                .addQueryParameter("authorization", Base64.getEncoder().encodeToString(authorization.getBytes(charset)))
                .addQueryParameter("date", date)
                .addQueryParameter("host", url.getHost())
                .build()
                .toString();
    }

    @Override
    public SttResult stream(Flux<byte[]> audioSink) {
        return stream(audioSink, text -> {
        });
    }

    @MonitoredOperation(name = "xiaozhi.stt.stream")
    @Override
    public SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
        if (secretId == null || secretKey == null || appId == null) {
            log.error("讯飞云语音识别配置未设置，无法进行识别");
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        String authUrl;
        try {
            authUrl = getAuthUrl(secretId, secretKey);
        } catch (Exception e) {
            log.error("构建鉴权URL时发生错误！", e);
            return SttResult.failure(SttResult.FAILURE_LOCAL_ERROR);
        }

        String wsUrl = authUrl.replace("http://", "ws://").replace("https://", "wss://");
        Request request = new Request.Builder().url(wsUrl).build();
        AtomicInteger status = new AtomicInteger(StatusFirstFrame);
        AtomicReference<WebSocket> webSocketRef = new AtomicReference<>();
        BlockingQueue<JsonObject> frameQueue = new LinkedBlockingQueue<>();
        AtomicBoolean isClosed = new AtomicBoolean();
        AtomicBoolean latchReleased = new AtomicBoolean();
        AtomicReference<String> failureReason = new AtomicReference<>();
        CountDownLatch recognitionLatch = new CountDownLatch(1);
        List<Text> resultSegments = new ArrayList<>();

        HttpUtil.client.newWebSocket(request, new WebSocketListener() {
            @Override
            public void onOpen(WebSocket webSocket, Response response) {
                webSocketRef.set(webSocket);
                isClosed.set(false);
                audioSink.subscribeOn(Schedulers.boundedElastic()).subscribe(
                        chunk -> {
                            if (isClosed.get() || chunk == null || chunk.length == 0) {
                                return;
                            }
                            int frameStatus = status.compareAndSet(StatusFirstFrame, StatusContinueFrame)
                                    ? StatusFirstFrame : StatusContinueFrame;
                            frameQueue.offer(frame(frameStatus, chunk));
                        },
                        error -> log.warn("音频流错误", error),
                        () -> {
                            if (!isClosed.get()) {
                                frameQueue.offer(frame(StatusLastFrame, new byte[0]));
                            }
                        });
            }

            @Override
            public void onMessage(WebSocket webSocket, String text) {
                if (isClosed.get()) {
                    return;
                }
                IatResponse response = gson.fromJson(text, IatResponse.class);
                if (response.getCode() != 0) {
                    log.warn("讯飞识别返回错误 code:{}, error:{}, sid:{}",
                            response.getCode(), response.getMessage(), response.getSid());
                    fail(failureReason, SttResult.FAILURE_UPSTREAM_ERROR, latchReleased, recognitionLatch);
                    wsClose(webSocketRef, isClosed);
                    return;
                }
                if (response.getData() != null && response.getData().getResult() != null) {
                    handleResultText(response.getData().getResult().getText(), resultSegments);
                    notifyPartialText(onPartialText, getFinalResult(resultSegments));
                }
                if (response.getData() != null && response.getData().getStatus() == 2) {
                    if (latchReleased.compareAndSet(false, true)) {
                        recognitionLatch.countDown();
                    }
                    wsClose(webSocketRef, isClosed);
                }
            }

            @Override
            public void onFailure(WebSocket webSocket, Throwable t, Response response) {
                log.warn("流式识别失败", t);
                wsClose(webSocketRef, isClosed);
                webSocketRef.set(null);
                fail(failureReason, SttResult.FAILURE_UPSTREAM_ERROR, latchReleased, recognitionLatch);
            }

            @Override
            public void onClosed(WebSocket webSocket, int code, String reason) {
                wsClose(webSocketRef, isClosed);
                webSocketRef.set(null);
                super.onClosed(webSocket, code, reason);
            }
        });

        Thread.startVirtualThread(() -> runFrameSender(frameQueue, webSocketRef, isClosed));

        try {
            boolean recognized = recognitionLatch.await(RECOGNITION_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            String finalText = getFinalResult(resultSegments);
            if (!recognized) {
                if (!StringUtils.hasText(finalText)) {
                    finalText = "";
                }
                wsClose(webSocketRef, isClosed);
            }
            SttResult result = SttResult.textOnly(finalText).withFailure(failureReason.get());
            return recognized ? result : result.withFailureIfEmpty(SttResult.FAILURE_TIMEOUT);
        } catch (Exception e) {
            log.error("创建语音识别会话时发生错误", e);
            wsClose(webSocketRef, isClosed);
            return SttResult.textOnly(getFinalResult(resultSegments))
                    .withFailure(failureReason.get())
                    .withFailureIfEmpty(SttResult.FAILURE_LOCAL_ERROR);
        }
    }

    private static void runFrameSender(BlockingQueue<JsonObject> frameQueue, AtomicReference<WebSocket> webSocketRef,
                                       AtomicBoolean isClosed) {
        while (!isClosed.get()) {
            try {
                JsonObject frame = frameQueue.poll(QUEUE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    WebSocket ws = webSocketRef.get();
                    if (ws != null) {
                        ws.send(frame.toString());
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception e) {
                log.warn("发送音频帧失败", e);
            }
        }
    }

    /** 记录失败原因并释放识别等待，重复调用只释放一次 */
    static void fail(AtomicReference<String> failureReason, String reason,
                     AtomicBoolean latchReleased, CountDownLatch latch) {
        failureReason.set(reason);
        if (latchReleased.compareAndSet(false, true)) {
            latch.countDown();
        }
    }

    private void wsClose(AtomicReference<WebSocket> webSocketRef, AtomicBoolean isClosed) {
        if (!isClosed.compareAndSet(false, true)) {
            return;
        }
        WebSocket ws = webSocketRef.get();
        if (ws != null) {
            try {
                ws.close(1000, "程序关闭");
            } catch (Exception e) {
                log.warn("关闭 WebSocket 时发生异常", e);
            }
        }
    }

    private static void notifyPartialText(Consumer<String> onPartialText, String text) {
        if (onPartialText == null || !StringUtils.hasText(text)) {
            return;
        }
        try {
            onPartialText.accept(text);
        } catch (Exception e) {
            log.debug("中间识别结果回调异常，已忽略", e);
        }
    }

    /** 构造一帧听写请求：首帧带 common、business，末帧 audio 为空 */
    JsonObject frame(int status, byte[] audio) {
        JsonObject frame = new JsonObject();
        if (status == StatusFirstFrame) {
            JsonObject common = new JsonObject();
            common.addProperty("app_id", appId);
            frame.add("common", common);

            JsonObject business = new JsonObject();
            business.addProperty("language", "zh_cn");
            business.addProperty("domain", "iat");
            business.addProperty("accent", "mandarin");
            business.addProperty("dwa", "wpgs");
            frame.add("business", business);
        }
        JsonObject data = new JsonObject();
        data.addProperty("status", status);
        data.addProperty("format", "audio/L16;rate=16000");
        data.addProperty("encoding", "raw");
        data.addProperty("audio", audio.length == 0 ? "" : Base64.getEncoder().encodeToString(audio));
        frame.add("data", data);
        return frame;
    }
}
