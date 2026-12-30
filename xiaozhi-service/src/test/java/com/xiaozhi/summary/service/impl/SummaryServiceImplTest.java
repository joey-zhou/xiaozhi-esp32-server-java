package com.xiaozhi.summary.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.xiaozhi.common.model.bo.SummaryBO;
import com.xiaozhi.event.MemoryDeletedEvent;
import com.xiaozhi.summary.convert.SummaryConvert;
import com.xiaozhi.summary.dal.mysql.dataobject.SummaryDO;
import com.xiaozhi.summary.dal.mysql.mapper.SummaryMapper;
import com.xiaozhi.summary.model.SummaryProjection;
import com.xiaozhi.support.MybatisPlusTestHelper;
import com.xiaozhi.utils.DateUtils;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DuplicateKeyException;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 钉住会话摘要的入参防御、默认值补齐与删除条件：
 * summaryId 是毫秒时间戳，删除时必须转成 createTime 等值条件，不传则不加该条件。
 */
@ExtendWith(MockitoExtension.class)
class SummaryServiceImplTest {

    @BeforeAll
    static void initTableInfo() {
        MybatisPlusTestHelper.initTableInfo(SummaryDO.class);
    }

    @Mock
    private SummaryMapper summaryMapper;

    @Mock
    private SummaryConvert summaryConvert;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @InjectMocks
    private SummaryServiceImpl summaryService;

    // 分页由 XML 的 JOIN 出结果集（含设备名、角色名），时间列按墙上时间读成 LocalDateTime 再经转换器出 BO：
    // 让驱动直接读成 Instant 会按连接串里的时区换算，应用不在那个时区时列表里的 id 整体偏移，删除按 id 反查就对不上
    @Test
    void pagePassesScopeThroughAndConvertsRowsThroughTheConverter() {
        SummaryProjection row = new SummaryProjection();
        SummaryBO summaryBO = new SummaryBO();
        Page<SummaryProjection> page = new Page<>(2, 5);
        page.setRecords(List.of(row));
        page.setTotal(7);
        when(summaryMapper.selectPage(any(Page.class), eq("device-1"), eq(9), eq(1))).thenReturn(page);
        when(summaryConvert.toBO(row)).thenReturn(summaryBO);

        var result = summaryService.page("device-1", 9, 1, 2, 5);

        assertThat(result.getList()).containsExactly(summaryBO);
        assertThat(result.getTotal()).isEqualTo(7);
        assertThat(result.getPageNo()).isEqualTo(2);
        assertThat(result.getPageSize()).isEqualTo(5);
    }

    @Test
    @SuppressWarnings("unchecked")
    void deleteBySessionIdsRemovesSummariesOfThoseSessions() {
        when(summaryMapper.delete(any(LambdaQueryWrapper.class))).thenReturn(2);

        assertThat(summaryService.deleteBySessionIds(List.of("s-1"))).isEqualTo(2);

        ArgumentCaptor<LambdaQueryWrapper<SummaryDO>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(summaryMapper).delete(captor.capture());
        assertThat(captor.getValue().getTargetSql()).contains("sessionId IN");
    }

    @Test
    void saveFillsDefaultsBeforeInsert() {
        SummaryBO summary = new SummaryBO();
        summary.setDeviceId("device-1");
        summary.setRoleId(1);
        summary.setLastMessageTimestamp(DateUtils.now());
        SummaryDO summaryDO = new SummaryDO();

        when(summaryConvert.toDO(summary)).thenReturn(summaryDO);

        summaryService.save(summary);

        ArgumentCaptor<SummaryDO> captor = ArgumentCaptor.forClass(SummaryDO.class);
        verify(summaryMapper).insert(captor.capture());
        assertThat(captor.getValue().getPromptTokens()).isZero();
        assertThat(captor.getValue().getCompletionTokens()).isZero();
        assertThat(captor.getValue().getCreateTime()).isNotNull();
    }

    // 主键是设备、角色加批次最后一条消息的时间：另一个对话实例已经存过同一批的摘要时不算失败，否则这批会反复重试到被丢弃
    @Test
    void saveTreatsADuplicateOfTheSameBatchAsAlreadySaved() {
        SummaryBO summary = new SummaryBO();
        summary.setDeviceId("device-1");
        summary.setRoleId(1);
        summary.setLastMessageTimestamp(DateUtils.now());
        when(summaryConvert.toDO(summary)).thenReturn(new SummaryDO());
        when(summaryMapper.insert(any(SummaryDO.class))).thenThrow(new DuplicateKeyException("dup"));

        assertThatCode(() -> summaryService.save(summary)).doesNotThrowAnyException();
    }

    @Test
    void saveSkipsInvalidSummary() {
        SummaryBO summary = new SummaryBO();
        summary.setDeviceId("device-1");

        summaryService.save(summary);

        verifyNoInteractions(summaryMapper, summaryConvert);
    }

    @Test
    void deleteReturnsZeroWhenInputInvalid() {
        assertThat(summaryService.delete(null, "device-1", null)).isZero();
        assertThat(summaryService.delete(1, " ", null)).isZero();
    }

    @Test
    void deleteUsesSummaryIdAsCreateTimeFilter() {
        long summaryId = 1710000000123L;

        when(summaryMapper.delete(any(LambdaQueryWrapper.class))).thenReturn(1);

        int result = summaryService.delete(1, "device-1", summaryId);

        assertThat(result).isEqualTo(1);

        ArgumentCaptor<LambdaQueryWrapper<SummaryDO>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(summaryMapper).delete(captor.capture());
        assertThat(captor.getValue().getTargetSql())
            .contains("roleId =")
            .contains("deviceId =")
            .contains("createTime =");
        // summaryId 是毫秒时间戳，转出的 createTime 必须能原样还原回该毫秒值
        LocalDateTime createTimeFilter = captor.getValue().getParamNameValuePairs().values().stream()
            .filter(LocalDateTime.class::isInstance)
            .map(LocalDateTime.class::cast)
            .findFirst()
            .orElseThrow();
        assertThat(createTimeFilter.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli())
            .isEqualTo(summaryId);
    }

    @Test
    void deleteOmitsCreateTimeFilterWhenSummaryIdMissing() {
        when(summaryMapper.delete(any(LambdaQueryWrapper.class))).thenReturn(3);

        assertThat(summaryService.delete(1, "device-1", null)).isEqualTo(3);

        ArgumentCaptor<LambdaQueryWrapper<SummaryDO>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
        verify(summaryMapper).delete(captor.capture());
        assertThat(captor.getValue().getTargetSql()).doesNotContain("createTime");
        assertThat(captor.getValue().getParamNameValuePairs().values()).containsExactlyInAnyOrder(1, "device-1");
    }

    /** 在线会话开会话时装进提示词的摘要是快照：删了要发事件，让对话侧丢掉重建 */
    @Test
    void deletingSummariesTellsTheLiveSessions() {
        when(summaryMapper.delete(any(LambdaQueryWrapper.class))).thenReturn(2);

        summaryService.delete(1, "device-1", null);

        ArgumentCaptor<MemoryDeletedEvent> event = ArgumentCaptor.forClass(MemoryDeletedEvent.class);
        verify(eventPublisher).publishEvent(event.capture());
        assertThat(event.getValue().getOwnerId()).isEqualTo("device-1");
        assertThat(event.getValue().getRoleId()).isEqualTo(1);
    }

    @Test
    void nothingDeletedNothingToTell() {
        when(summaryMapper.delete(any(LambdaQueryWrapper.class))).thenReturn(0);

        summaryService.delete(1, "device-1", null);

        verifyNoInteractions(eventPublisher);
    }

    @Test
    void findLastReturnsNullWhenInputInvalid() {
        assertThat(summaryService.findLast(" ", 1)).isNull();
        assertThat(summaryService.findLast("device-1", null)).isNull();
        verifyNoInteractions(summaryMapper, summaryConvert);
    }

    @Test
    void findLastReturnsConvertedSummary() {
        SummaryDO summaryDO = new SummaryDO();
        SummaryBO summaryBO = new SummaryBO();

        when(summaryMapper.selectOne(any(LambdaQueryWrapper.class))).thenReturn(summaryDO);
        when(summaryConvert.toBO(summaryDO)).thenReturn(summaryBO);

        SummaryBO result = summaryService.findLast("device-1", 1);

        assertThat(result).isSameAs(summaryBO);
    }
}
