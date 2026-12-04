package com.xiaozhi.ai.token;

import com.xiaozhi.ai.token.provider.TokenProvider;
import com.xiaozhi.common.DistributedLocks;
import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.event.AiConfigChangedEvent;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.utils.JsonUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** TokenService 缓存读写、分布式锁续期与跨 provider 失效不变量 */
class TokenServiceTest {

    private static final String KEY = "xiaozhi:token:coze:7";

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final RedissonClient redissonClient = mock(RedissonClient.class);
    private final RLock lock = mock(RLock.class);
    private final TokenProvider coze = mock(TokenProvider.class);
    private final TokenProvider aliyun = mock(TokenProvider.class);
    private final ConfigBO config = new ConfigBO().setProvider("coze").setConfigId(7);
    private TokenService tokenService;

    @BeforeEach
    void setUp() {
        when(coze.getSupportedProviders()).thenReturn(Set.of("coze"));
        when(aliyun.getSupportedProviders()).thenReturn(Set.of("aliyun-nls"));
        tokenService = new TokenService(List.of(aliyun, coze));
        tokenService.init();
        ReflectionTestUtils.setField(tokenService, "stringRedisTemplate", redis);
        ReflectionTestUtils.setField(tokenService, "distributedLocks", new DistributedLocks(redissonClient));
        when(redis.opsForValue()).thenReturn(values);
        when(redissonClient.getLock("xiaozhi:lock:token:coze:7")).thenReturn(lock);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
    }

    @Test
    void getTokenCoversFreshHitLockFetchStaleGraceAndBusyFailure() throws InterruptedException {
        when(values.get(KEY)).thenReturn(cached(Duration.ofHours(5)));
        assertThat(tokenService.getToken(config)).isEqualTo("old");
        verify(redissonClient, never()).getLock(anyString());

        when(values.get(KEY)).thenReturn(cached(Duration.ofMinutes(10)));
        when(lock.tryLock(0, TimeUnit.MILLISECONDS)).thenReturn(false);
        assertThat(tokenService.getToken(config)).isEqualTo("old");
        verify(coze, never()).fetchToken(any());

        when(values.get(KEY)).thenReturn(null);
        when(lock.tryLock(4000, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(coze.fetchToken(config)).thenReturn(new TokenCache("new", DateUtils.millis() + Duration.ofHours(5).toMillis()));
        assertThat(tokenService.getToken(config)).isEqualTo("new");
        verify(values).set(eq(KEY), anyString(), any(Duration.class));
        verify(lock).unlock();

        when(lock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);
        assertThatThrownBy(() -> tokenService.getToken(config)).isInstanceOf(IllegalStateException.class);
    }

    @SuppressWarnings("unchecked")
    @Test
    void removeCacheAndConfigChangeEvictEveryProviderKey() {
        tokenService.removeCache(7);
        tokenService.onAiConfigChanged(new AiConfigChangedEvent(this, "agent", 9));

        ArgumentCaptor<Collection<String>> keys = ArgumentCaptor.forClass(Collection.class);
        verify(redis, times(2)).delete(keys.capture());
        assertThat(keys.getAllValues().get(0))
                .containsExactlyInAnyOrder("xiaozhi:token:aliyun-nls:7", "xiaozhi:token:coze:7");
        assertThat(keys.getAllValues().get(1)).contains("xiaozhi:token:coze:9");
    }

    private static String cached(Duration validFor) {
        return JsonUtil.toJson(new TokenCache("old", DateUtils.millis() + validFor.toMillis()));
    }
}
