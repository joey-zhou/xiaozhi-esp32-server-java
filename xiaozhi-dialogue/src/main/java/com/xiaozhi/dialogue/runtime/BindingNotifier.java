package com.xiaozhi.dialogue.runtime;

import com.xiaozhi.ai.tts.TtsServiceFactory;
import com.xiaozhi.common.config.RuntimePathConfig;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.VerifyCodeBO;
import com.xiaozhi.communication.common.ChatSession;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.dialogue.llm.factory.PersonaFactory;
import com.xiaozhi.dialogue.playback.PlaybackResult;
import com.xiaozhi.dialogue.playback.Player;
import com.xiaozhi.storage.service.StorageServiceFactory;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;

/**
 * 告诉还没绑好的设备怎么绑：已添加但没配角色的说一句去配角色，没添加过的播验证码。
 * 一次播报没说完之前，设备再发来的报文不再触发下一次。
 */
@Slf4j
@Component
public class BindingNotifier {

    private static final String ROLE_MISSING = "设备未配置角色，请到角色配置页面完成配置后开始对话";

    /** 验证码语音的存储目录，落在音频目录下单独一层，便于与对话录音区分 */
    private static final String VERIFY_CODE_AUDIO_DIR = "verifycode/";

    @Resource
    private DeviceService deviceService;

    @Resource
    private TtsServiceFactory ttsFactory;

    @Resource
    private StorageServiceFactory storageServiceFactory;

    @Resource
    private RuntimePathConfig runtimePathConfig;

    @Resource
    private PersonaFactory personaFactory;

    public void notifyUnbound(ChatSession session, DeviceBO device) {
        DialogueContext context = session.getDialogueContext();
        if (!context.claimBindingNotice()) {
            return;
        }
        Thread.startVirtualThread(() -> {
            CompletableFuture<PlaybackResult> played = null;
            try {
                played = speak(session, device);
            } catch (Exception e) {
                log.error("处理未绑定设备失败 - DeviceId: {}", device.getDeviceId(), e);
            } finally {
                if (played == null) {
                    context.releaseBindingNotice();
                } else {
                    played.whenComplete((result, error) -> context.releaseBindingNotice());
                }
            }
        });
    }

    /** @return 这次播放的结果，没开播为 null */
    private CompletableFuture<PlaybackResult> speak(ChatSession session, DeviceBO device) throws Exception {
        // 用会话自己的播放器，会话关闭时随会话停掉
        Player player = personaFactory.playerOf(session);
        if (device.getDeviceName() != null && device.getRoleId() == null) {
            // 合成失败抛出，放开标记，设备下一条消息还能再试一次
            Path audio = ttsFactory.getDefaultTtsService().textToSpeech(ROLE_MISSING);
            return player.play(ROLE_MISSING, audio);
        }

        String deviceId = device.getDeviceId();
        String sessionId = session.getSessionId();
        VerifyCodeBO code = deviceService.generateCode(deviceId, sessionId, device.getType());
        // 判断音频格式用，本次合成的取文件名，命中记录的取入库的存储路径
        String audioName = code.getAudioPath();
        byte[] audioData;
        if (!StringUtils.hasText(audioName)) {
            // 合成失败抛出，不会把空路径写进验证码记录
            Path audioFile = ttsFactory.getDefaultTtsService()
                    .textToSpeech("请到设备管理页面添加设备，输入验证码" + code.getCode());
            audioName = audioFile.getFileName().toString();
            // 上传会接管本地文件（云端上传后即删），音频字节先读出来，本次播报不依赖上传结果
            audioData = Files.readAllBytes(audioFile);
            try {
                // 这条记录由 server 进程读来下发前端、由本进程读来重播，
                // 两边工作目录未必相同，必须交给存储服务，入库的是存储返回的路径
                String storedPath = storageServiceFactory.getStorageService()
                        .upload(audioFile, runtimePathConfig.getAudioDir() + VERIFY_CODE_AUDIO_DIR + audioName);
                deviceService.updateCodeAudioPath(deviceId, sessionId, code.getCode(), storedPath);
            } catch (Exception e) {
                // 存不进共享存储就不落库，留空让下次重新合成，好过记下一个别处读不到的路径
                log.warn("验证码语音上传失败，本次仍向设备播报 - DeviceId: {}, Code: {}", deviceId, code.getCode(), e);
            }
        } else {
            audioData = storageServiceFactory.downloadFrom(audioName);
            if (audioData == null || audioData.length == 0) {
                log.error("验证码语音读取失败，设备收不到验证码 - DeviceId: {}, AudioPath: {}", deviceId, audioName);
                return null;
            }
        }
        return player.play(code.getCode(), audioData, audioName);
    }
}
