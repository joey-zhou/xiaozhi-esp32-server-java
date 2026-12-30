package com.xiaozhi.device.infrastructure;

import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.device.dal.mysql.dataobject.DeviceDO;
import com.xiaozhi.device.dal.mysql.mapper.DeviceMapper;
import com.xiaozhi.device.domain.Device;
import com.xiaozhi.device.infrastructure.convert.DeviceConverter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.cache.CacheManager;
import org.springframework.cache.concurrent.ConcurrentMapCacheManager;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * 在线状态只经单列更新改写：save() 更新时不带 state，
 * 否则改角色、改工具列表时会把读出之后才发生的上下线状态盖回旧值；新设备插入时照常写入。
 */
@ExtendWith(MockitoExtension.class)
class DeviceRepositoryHotColumnTest {

    private static final String DEVICE_ID = "aa:bb:cc:dd:ee:ff";

    @Mock
    private DeviceMapper deviceMapper;

    /** 生产的 RedisCacheManager 对任何缓存名都给缓存实例，这里用内存的 */
    private final CacheManager cacheManager = new ConcurrentMapCacheManager();

    @Mock
    private ApplicationEventPublisher eventPublisher;

    private DeviceRepositoryImpl repository;

    @BeforeEach
    void setUp() {
        repository = new DeviceRepositoryImpl();
        ReflectionTestUtils.setField(repository, "deviceMapper", deviceMapper);
        ReflectionTestUtils.setField(repository, "deviceConverter", new DeviceConverter());
        ReflectionTestUtils.setField(repository, "cacheManager", cacheManager);
        ReflectionTestUtils.setField(repository, "eventPublisher", eventPublisher);
    }

    @Test
    void updateLeavesStateToItsOwnWriters() {
        List<DeviceDO> updates = recordUpdates(1);
        Device device = new Device(DEVICE_ID, "客厅音箱", 7, 3, null, "10.0.0.8", "北京",
                "home", "esp32s3", "dual-board", "2.4.0", DeviceBO.DEVICE_STATE_OFFLINE,
                LocalDateTime.of(2026, 1, 1, 8, 0), LocalDateTime.of(2026, 2, 1, 8, 0));
        device.bindRole(9);

        repository.save(device);

        assertThat(updates).singleElement().satisfies(update -> {
            assertThat(update.getRoleId()).isEqualTo(9);
            assertThat(update.getState()).isNull();
        });
    }

    @Test
    void newDeviceIsInsertedWithItsState() {
        when(deviceMapper.updateById(any(DeviceDO.class))).thenReturn(0);
        List<DeviceDO> inserts = new ArrayList<>();
        when(deviceMapper.insert(any(DeviceDO.class))).thenAnswer(invocation -> {
            inserts.add(snapshot(invocation.getArgument(0)));
            return 1;
        });

        repository.save(Device.newDevice(DEVICE_ID, "客厅音箱", "dual-board", 7, 3));

        assertThat(inserts).singleElement().satisfies(insert ->
                assertThat(insert.getState()).isEqualTo(DeviceBO.DEVICE_STATE_OFFLINE));
    }

    @Test
    void concurrentFirstRegistrationFallsBackToUpdateWithoutState() {
        List<DeviceDO> updates = new ArrayList<>();
        when(deviceMapper.updateById(any(DeviceDO.class))).thenAnswer(invocation -> {
            updates.add(snapshot(invocation.getArgument(0)));
            return updates.size() == 1 ? 0 : 1;
        });
        when(deviceMapper.insert(any(DeviceDO.class))).thenThrow(new DuplicateKeyException("duplicate"));

        repository.save(Device.newDevice(DEVICE_ID, "客厅音箱", "dual-board", 7, 3));

        // 另一条注册已经把设备插进去并可能已上线，退回的这次更新同样不能把状态写成离线
        assertThat(updates).hasSize(2).allSatisfy(update -> assertThat(update.getState()).isNull());
    }

    private List<DeviceDO> recordUpdates(int matchedRows) {
        List<DeviceDO> updates = new ArrayList<>();
        when(deviceMapper.updateById(any(DeviceDO.class))).thenAnswer(invocation -> {
            updates.add(snapshot(invocation.getArgument(0)));
            return matchedRows;
        });
        return updates;
    }

    /** 仓储会在各次写之间改同一个 DO，按调用当时的样子记下来 */
    private static DeviceDO snapshot(DeviceDO source) {
        DeviceDO copy = new DeviceDO();
        copy.setDeviceId(source.getDeviceId());
        copy.setRoleId(source.getRoleId());
        copy.setState(source.getState());
        return copy;
    }
}
