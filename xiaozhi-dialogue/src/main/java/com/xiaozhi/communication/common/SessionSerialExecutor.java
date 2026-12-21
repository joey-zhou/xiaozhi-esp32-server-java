package com.xiaozhi.communication.common;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicLong;

import lombok.extern.slf4j.Slf4j;

/** 按 key 串行执行的有界任务队列：同 key 严格保序且互不重叠，积压超限时丢弃最旧任务 */
@Slf4j
public class SessionSerialExecutor {

    private final ExecutorService delegate;
    private final String name;
    private final int queueLimit;
    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    private final AtomicLong dropped = new AtomicLong();
    private volatile boolean stopped;

    public SessionSerialExecutor(String name, int queueLimit) {
        this.name = name;
        this.queueLimit = queueLimit;
        this.delegate = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name(name + "-", 0).factory());
    }

    /**
     * 提交一个任务，同一 key 的任务按提交顺序串行执行。
     */
    public void execute(String key, Runnable task) {
        if (stopped) {
            return;
        }
        while (true) {
            Lane lane = lanes.computeIfAbsent(key, Lane::new);
            if (lane.offer(task)) {
                return;
            }
        }
    }

    /** 被丢弃的任务总数 */
    public long droppedCount() {
        return dropped.get();
    }

    public void shutdown() {
        stopped = true;
        lanes.clear();
        delegate.shutdownNow();
    }

    private final class Lane {
        private final String key;
        private final Deque<Runnable> queue = new ArrayDeque<>();
        private boolean running;
        /** 队列已被摘出 lanes，后续提交必须换一条新队列，否则同 key 会出现两条并行队列 */
        private boolean retired;
        private boolean overflowing;

        private Lane(String key) {
            this.key = key;
        }

        private synchronized boolean offer(Runnable task) {
            if (retired) {
                return false;
            }
            while (queue.size() >= queueLimit) {
                queue.pollFirst();
                long total = dropped.incrementAndGet();
                if (!overflowing) {
                    overflowing = true;
                    log.warn("[{}] 会话任务积压超过{}，丢弃最旧任务 - Key: {}, 累计丢弃: {}",
                            name, queueLimit, key, total);
                }
            }
            queue.addLast(task);
            if (!running) {
                running = true;
                try {
                    delegate.execute(this::drain);
                } catch (RejectedExecutionException e) {
                    // 关闭过程中还有报文进来，丢弃即可
                    running = false;
                    queue.clear();
                }
            }
            return true;
        }

        private void drain() {
            while (true) {
                Runnable next;
                synchronized (this) {
                    next = queue.pollFirst();
                    if (next == null) {
                        running = false;
                        retired = true;
                        overflowing = false;
                        lanes.remove(key, this);
                        return;
                    }
                    if (queue.isEmpty()) {
                        overflowing = false;
                    }
                }
                try {
                    next.run();
                } catch (Throwable t) {
                    // Error 也要兜住：drain 一退出 running 就一直为真，这条连接后面的报文再也没人执行
                    log.error("[{}] 会话任务执行失败 - Key: {}", name, key, t);
                }
            }
        }
    }
}
