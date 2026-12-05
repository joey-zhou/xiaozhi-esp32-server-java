package com.xiaozhi.dialogue.playback;

import java.time.Instant;

/** 测试用的回复标签：消息创建时刻可给可不给，收尾由用例调 finish */
public final class TestReplyTag implements ReplyTag {

    private final Instant createdAt;
    private volatile boolean finished;

    public TestReplyTag() {
        this(null);
    }

    public TestReplyTag(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public TestReplyTag finish() {
        finished = true;
        return this;
    }

    @Override
    public Instant assistantMessageCreatedAt() {
        return createdAt;
    }

    @Override
    public boolean finished() {
        return finished;
    }

    @Override
    public String ownerId() {
        return "dev-1";
    }

    @Override
    public Integer roleId() {
        return 1;
    }

    @Override
    public String serialKey() {
        return "s-1";
    }
}
