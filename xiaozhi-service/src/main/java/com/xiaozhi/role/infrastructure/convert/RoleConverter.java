package com.xiaozhi.role.infrastructure.convert;

import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.role.dal.mysql.dataobject.RoleDO;
import com.xiaozhi.role.domain.Role;
import com.xiaozhi.role.domain.vo.AudioConfig;
import com.xiaozhi.role.domain.vo.LlmConfig;
import com.xiaozhi.role.domain.vo.VoiceConfig;
import org.springframework.stereotype.Component;

/**
 * Role 聚合根 ↔ DO 转换器。
 * <p>
 * 负责将扁平化的 {@link RoleDO} 重建为含值对象的 {@link Role} 聚合根，
 * 与 MapStruct {@code RoleConvert}（DO ↔ BO）职责不同，请勿混用。
 */
@Component
public class RoleConverter {

    /** RoleDO → Role 聚合根（从持久层重建） */
    public Role toDomain(RoleDO d) {
        LlmConfig llm = new LlmConfig(d.getModelId(), d.getTemperature(), d.getTopP());

        VoiceConfig voice = new VoiceConfig(d.getTtsId(), d.getSttId(), d.getVoiceName(),
                d.getTtsPitch(), d.getTtsSpeed(), d.getSttHotwords());

        AudioConfig audio = new AudioConfig(d.getVadEnergyTh(), d.getVadSpeechTh(),
                d.getVadSilenceTh(), d.getVadSilenceMs());

        return new Role(
                d.getRoleId(), d.getUserId(), d.getAvatar(),
                d.getRoleName(), d.getRoleDesc(), d.getState(),
                RoleBO.DEFAULT_YES.equals(d.getIsDefault()), d.getInactiveTimeoutSeconds(),
                llm, voice, audio,
                d.getCreateTime(), d.getUpdateTime()
        );
    }

    /** Role 聚合根 → RoleDO（写入持久层） */
    public RoleDO toDataObject(Role r) {
        RoleDO d = new RoleDO();
        d.setRoleId(r.getRoleId());
        d.setUserId(r.getUserId());
        d.setAvatar(r.getAvatar());
        d.setRoleName(r.getRoleName());
        d.setRoleDesc(r.getRoleDesc());
        d.setState(r.getState());
        d.setIsDefault(r.isDefault() ? RoleBO.DEFAULT_YES : RoleBO.DEFAULT_NO);
        d.setInactiveTimeoutSeconds(r.getInactiveTimeoutSeconds());

        LlmConfig llm = r.getLlmConfig();
        if (llm != null) {
            d.setModelId(llm.modelId());
            d.setTemperature(llm.temperature());
            d.setTopP(llm.topP());
        }

        VoiceConfig voice = r.getVoiceConfig();
        if (voice != null) {
            d.setTtsId(voice.ttsId());
            d.setSttId(voice.sttId());
            d.setVoiceName(voice.voiceName());
            d.setTtsPitch(voice.ttsPitch());
            d.setTtsSpeed(voice.ttsSpeed());
            d.setSttHotwords(voice.sttHotwords());
        }

        AudioConfig audio = r.getAudioConfig();
        if (audio != null) {
            d.setVadEnergyTh(audio.vadEnergyTh());
            d.setVadSpeechTh(audio.vadSpeechTh());
            d.setVadSilenceTh(audio.vadSilenceTh());
            d.setVadSilenceMs(audio.vadSilenceMs());
        }

        return d;
    }
}
