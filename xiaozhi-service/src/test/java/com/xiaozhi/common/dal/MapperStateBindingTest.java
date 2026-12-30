package com.xiaozhi.common.dal;

import com.xiaozhi.common.model.bo.ConfigBO;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.MessageBO;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;

/** Mapper XML 里的状态值经 bind 取自 BO 常量，不写字面量 */
class MapperStateBindingTest {

    @Test
    void messageQueryTakesTheEnabledStateFromMessageBO() throws IOException {
        BoundSql sql = boundSql("mapper/message/MessageMapper.xml",
            "com.xiaozhi.message.dal.mysql.mapper.MessageMapper.selectPage");

        assertThat(sql.getSql()).contains("m.state = ?");
        assertThat(sql.getAdditionalParameter("messageEnabled")).isEqualTo(MessageBO.STATE_ENABLED);
    }

    @Test
    void userCountsTakeMessageAndDeviceStatesFromTheirBOs() throws IOException {
        BoundSql sql = boundSql("mapper/user/UserMapper.xml",
            "com.xiaozhi.user.dal.mysql.mapper.UserMapper.selectPage");

        assertThat(sql.getSql()).contains("m.state = ?").contains("d.state = ?");
        assertThat(sql.getAdditionalParameter("messageEnabled")).isEqualTo(MessageBO.STATE_ENABLED);
        assertThat(sql.getAdditionalParameter("deviceOnline")).isEqualTo(DeviceBO.DEVICE_STATE_ONLINE);
    }

    @Test
    void rolePageJoinsOnlyLiveConfigs() throws IOException {
        BoundSql sql = boundSql("mapper/role/RoleMapper.xml",
            "com.xiaozhi.role.dal.mysql.mapper.RoleMapper.selectPage");

        assertThat(sql.getSql()).contains("tts_config.state = ?").contains("model_config.state = ?");
        assertThat(sql.getAdditionalParameter("configEnabled")).isEqualTo(ConfigBO.STATE_ENABLED);
    }

    private static BoundSql boundSql(String resource, String statementId) throws IOException {
        Configuration configuration = new Configuration();
        try (InputStream in = Resources.getResourceAsStream(resource)) {
            new XMLMapperBuilder(in, configuration, resource, configuration.getSqlFragments()).parse();
        }
        return configuration.getMappedStatement(statementId).getBoundSql(new HashMap<>());
    }
}
