package com.xiaozhi.ai.stt;

import com.xiaozhi.common.annotation.MonitoredOperation;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.function.Consumer;

/**
 * 语音识别服务接口。
 */
public interface SttService {

  String getProviderName();

  SttResult stream(Flux<byte[]> audioSink);

  /** 流式识别音频，支持中间结果回调 */
  default SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText) {
    return stream(audioSink);
  }

  /** 带热词的流式识别，不支持热词的 provider 忽略 */
  @MonitoredOperation(name = "xiaozhi.stt.stream")
  default SttResult stream(Flux<byte[]> audioSink, Consumer<String> onPartialText, List<Hotword> hotwords) {
    return stream(audioSink, onPartialText);
  }

}
