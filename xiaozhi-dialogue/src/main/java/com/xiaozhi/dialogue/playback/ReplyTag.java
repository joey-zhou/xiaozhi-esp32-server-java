package com.xiaozhi.dialogue.playback;

import java.time.Instant;

/**
 * 下行音频所属轮次的只读标签：区分回复与非回复，并提供录音落盘与写库身份。
 * 没有标签的音频（问候、告别、提示、音乐等）不进录音；录音器开文件时取消息创建时刻，写库不回查会话。
 */
public interface ReplyTag {

    /** 这条助手消息的创建时刻，还没出首 token 时为 null */
    Instant assistantMessageCreatedAt();

    /** 这一轮不会再有音频了：已完整播出或已被打断 */
    boolean finished();

    String ownerId();

    Integer roleId();

    /** 与这一轮落库同一条串行队列，录音路径才能写到已落库的消息上 */
    String serialKey();
}
