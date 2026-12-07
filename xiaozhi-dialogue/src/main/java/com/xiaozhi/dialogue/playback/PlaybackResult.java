package com.xiaozhi.dialogue.playback;

/**
 * 一次 play 的结果。播放器靠代次知道哪一次被 stop 了，调用方不必再从「播放器空了」去猜
 */
public enum PlaybackResult {

    /** 帧都发完了 */
    COMPLETED,

    /** 播到一半被 stop（打断、断开、发送出错）或还没轮到就被清掉 */
    STOPPED,

    /** 根本没播：音频文件不在、数据为空、合成一帧都没出 */
    FAILED
}
