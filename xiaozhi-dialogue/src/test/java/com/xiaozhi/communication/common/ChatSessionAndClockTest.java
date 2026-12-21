package com.xiaozhi.communication.common;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.communication.server.websocket.WebSocketChatSession;
import com.xiaozhi.dialogue.runtime.Persona;
import com.xiaozhi.dialogue.runtime.TimeoutMessageSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ChatSession 并发音频流收句、空闲关闭 CAS、InactiveSessionChecker 角色超时及心跳刷新，以及 SessionSerialExecutor 异常隔离 */
class ChatSessionAndClockTest {

    private SessionSerialExecutor serialExecutor;

    @AfterEach
    void tearDown() {
        if (serialExecutor != null) {
            serialExecutor.shutdown();
        }
    }

    @Test
    void concurrentAudioStreamCompleteSurvivesParallelFrames() throws InterruptedException {
        for (int round = 0; round < 60; round++) {
            ChatSession session = new WebSocketChatSession("session-" + round);
            session.createAudioStream();
            Flux<byte[]> audio = session.getAudioSinks().asFlux();

            CountDownLatch feeding = new CountDownLatch(1);
            Thread feeder = Thread.startVirtualThread(() -> {
                feeding.countDown();
                for (int i = 0; i < 40; i++) {
                    session.sendAudioData(new byte[]{1, 2, 3});
                }
            });
            feeding.await();
            session.completeAudioStream();
            feeder.join();

            assertThatCode(() -> audio.blockLast(Duration.ofSeconds(2))).doesNotThrowAnyException();
        }
    }

    @Test
    void inactiveCloseCasAllowsOnlyOneWinnerUntilReset() throws Exception {
        ChatSession session = minimalSession("s-cas");
        assertThat(session.tryBeginInactiveClose()).isTrue();
        assertThat(session.tryBeginInactiveClose()).isFalse();
        session.resetInactiveClosing();
        assertThat(session.tryBeginInactiveClose()).isTrue();

        ChatSession concurrent = minimalSession("s-concurrent");
        int threads = 32;
        CountDownLatch start = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(threads);
        AtomicInteger winners = new AtomicInteger();
        IntStream.range(0, threads).forEach(i -> Thread.startVirtualThread(() -> {
            try {
                start.await();
                if (concurrent.tryBeginInactiveClose()) {
                    winners.incrementAndGet();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                done.countDown();
            }
        }));
        start.countDown();
        assertThat(done.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(winners).hasValue(1);
    }

    @Test
    void inactiveCheckerHonorsRoleTimeoutZeroDisablesFarewellOnceAndRegistryRefresh() {
        SessionManager sessionManager = mock(SessionManager.class);
        DeviceRegistry deviceRegistry = mock(DeviceRegistry.class);
        TimeoutMessageSupplier timeoutMessages = new TimeoutMessageSupplier() {
            @Override
            public String get() {
                return "你有一会儿没说话了，我先去充电啦~";
            }
        };
        InactiveSessionChecker checker = new InactiveSessionChecker();
        ReflectionTestUtils.setField(checker, "sessionManager", sessionManager);
        ReflectionTestUtils.setField(checker, "deviceRegistry", deviceRegistry);
        ReflectionTestUtils.setField(checker, "timeoutMessages", timeoutMessages);

        ChatSession expiredNoPersona = mockInactiveSession("expired", 10, 20);
        when(expiredNoPersona.tryBeginInactiveClose()).thenReturn(true, false);
        ChatSession active = mockInactiveSession("active", 60, 20);
        ChatSession disabled = mockInactiveSession("disabled", 0, 3600);
        ChatSession farewellSession = mockInactiveSession("farewell", 10, 20);
        Persona persona = mock(Persona.class);
        when(farewellSession.getPersona()).thenReturn(persona);
        when(farewellSession.tryBeginInactiveClose()).thenReturn(true, false);

        when(sessionManager.getAllSessions()).thenReturn(List.of(expiredNoPersona, active, disabled, farewellSession));
        checker.checkInactiveSessions();
        checker.checkInactiveSessions();

        verify(sessionManager, timeout(2000)).closeSession(expiredNoPersona);
        verify(persona, timeout(2000)).sendFarewell("你有一会儿没说话了，我先去充电啦~");
        verify(sessionManager, never()).closeSession(active);
        verify(sessionManager, never()).closeSession(disabled);
        verify(sessionManager, never()).closeSession(farewellSession);
        verify(disabled, never()).tryBeginInactiveClose();

        DeviceBO dev = new DeviceBO();
        dev.setDeviceId("device-1");
        when(active.getDevice()).thenReturn(dev);
        when(sessionManager.getAllSessions()).thenReturn(List.of(active));
        checker.refreshDeviceRegistry();
        verify(deviceRegistry).refreshAll(List.of("device-1"));
    }

    @Test
    void serialExecutorSurvivesErrorAndDropsOldestWhenOverflowing() throws Exception {
        serialExecutor = new SessionSerialExecutor("test-serial", 2);
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch afterError = new CountDownLatch(1);

        serialExecutor.execute("k1", () -> {
            order.add("err");
            throw new AssertionError("boom");
        });
        serialExecutor.execute("k1", () -> {
            order.add("after");
            afterError.countDown();
        });

        assertThat(afterError.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(order).containsExactly("err", "after");

        CountDownLatch gate = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        List<Integer> ran = new CopyOnWriteArrayList<>();

        serialExecutor.execute("k2", () -> {
            started.countDown();
            await(gate);
        });
        assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
        serialExecutor.execute("k2", () -> ran.add(1));
        serialExecutor.execute("k2", () -> ran.add(2));
        serialExecutor.execute("k2", () -> {
            ran.add(3);
            done.countDown();
        });
        gate.countDown();

        assertThat(done.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(serialExecutor.droppedCount()).isEqualTo(1);
        assertThat(ran).containsExactly(2, 3);
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await(2, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static ChatSession mockInactiveSession(String id, int timeoutSec, long inactiveSec) {
        ChatSession s = mock(ChatSession.class);
        lenient().when(s.getSessionId()).thenReturn(id);
        lenient().when(s.isAudioChannelOpen()).thenReturn(true);
        lenient().when(s.getInactiveTimeoutSeconds()).thenReturn(timeoutSec);
        lenient().when(s.getLastActivityTime()).thenReturn(Instant.now().minusSeconds(inactiveSec));
        return s;
    }

    private static ChatSession minimalSession(String id) {
        return new ChatSession(id) {
            @Override public boolean isOpen() { return true; }
            @Override public boolean isAudioChannelOpen() { return true; }
            @Override public void close() {}
            @Override public void sendTextMessage(String message) {}
            @Override public void sendBinaryMessage(byte[] message, long timestamp) {}
            @Override public String deviceStateOnConnect() { return DeviceBO.DEVICE_STATE_ONLINE; }
            @Override public String deviceStateOnClose() { return DeviceBO.DEVICE_STATE_OFFLINE; }
        };
    }
}
