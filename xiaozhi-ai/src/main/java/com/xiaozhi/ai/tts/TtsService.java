package com.xiaozhi.ai.tts;

import java.nio.file.Path;
import java.util.UUID;

/**
 * TTS服务接口：整句合成出文件。
 */
public interface TtsService {

  /**
   * 获取服务提供商名称
   */
  String getProviderName();

  /**
   * 获取 TTS 参数配置
   */
  XiaozhiTtsOptions getOptions();

  /**
   * 获取音色名称
   */
  default String getVoiceName() {
    return getOptions().getVoiceName();
  }

  /**
   * 获取语速
   */
  default Double getSpeed() {
    return getOptions().getSpeed();
  }

  /**
   * 获取音调
   */
  default Double getPitch() {
    return getOptions().getPitch();
  }

  /**
   * 音频格式
   */
  default String audioFormat() {
    return "wav";
  }

  /**
   * 生成文件名称
   * 
   * @return 文件名称
   */
  default String getAudioFileName() {
    return UUID.randomUUID().toString().replace("-", "") + "." + audioFormat();
  }


  /**
   * 将文本转换为语音，厂商内重试走 {@link TtsRetryPolicy}
   *
   * @return 已写好的音频文件，不返回 null
   * @throws TtsFailedException 没有产出音频；本地合成排队被拒抛 {@link TtsOverloadException}
   */
  Path textToSpeech(String text) throws Exception;

  /**
   * 带情绪合成一句话；mood 是 {@link SpeechText} 从这句里解析出的情绪词，可为 null。
   * 不支持按句带情感的厂商照常合成
   */
  default Path textToSpeech(String text, String mood) throws Exception {
    return textToSpeech(text);
  }

  /**
   * 这句话的情绪换成本厂商的情感参数；不支持按句带情感、或这种情绪不必特意指定时返回 null
   */
  default String emotionFor(String mood) {
    return null;
  }

}
