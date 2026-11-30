package com.xiaozhi.device;

import com.xiaozhi.common.exception.ResourceNotFoundException;
import com.xiaozhi.common.model.bo.DeviceBO;
import com.xiaozhi.common.model.bo.RoleBO;
import com.xiaozhi.common.model.bo.VerifyCodeBO;
import com.xiaozhi.common.model.req.DeviceBatchUpdateReq;
import com.xiaozhi.common.model.req.DeviceCreateReq;
import com.xiaozhi.common.model.req.DevicePageReq;
import com.xiaozhi.common.model.req.DeviceScanBindReq;
import com.xiaozhi.common.model.req.DeviceUpdateReq;
import com.xiaozhi.common.model.req.OtaReq;
import com.xiaozhi.common.model.resp.DeviceBatchUpdateResp;
import com.xiaozhi.common.model.resp.DeviceResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.communication.ServerAddressProvider;
import com.xiaozhi.communication.auth.DeviceAuthService;
import com.xiaozhi.communication.registry.DialogueServerInfo;
import com.xiaozhi.communication.registry.DialogueServerRegistry;
import com.xiaozhi.device.convert.DeviceConvert;
import com.xiaozhi.device.domain.Device;
import com.xiaozhi.device.domain.repository.DeviceRepository;
import com.xiaozhi.device.service.DeviceService;
import com.xiaozhi.message.service.MessageService;
import com.xiaozhi.role.service.RoleService;
import com.xiaozhi.summary.service.SummaryService;
import com.xiaozhi.utils.DateUtils;
import com.xiaozhi.communication.IpLocationClient;
import com.xiaozhi.verifycode.service.VerifyCodeService;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import lombok.extern.slf4j.Slf4j;
/**
 * 设备领域应用服务。
 * <p>
 * 职责：编排 Controller → Domain Service 之间的流程，包括：
 * <ul>
 *   <li>Req/Resp ↔ BO 转换</li>
 *   <li>跨领域校验（角色归属验证）</li>
 *   <li>副作用协调（Redis 广播设备会话变更、角色切换）</li>
 * </ul>
 */
@Slf4j
@Service
public class DeviceAppService {

    @Resource
    private DeviceService deviceService;

    @Resource
    private DeviceRepository deviceRepository;

    @Resource
    private DeviceConvert deviceConvert;

    @Resource
    private RoleService roleService;

    @Resource
    private ServerAddressProvider serverAddressProvider;

    @Resource
    private IpLocationClient ipLocationClient;

    @Resource
    private DialogueServerRegistry dialogueServerRegistry;

    @Resource
    private DeviceAuthService deviceAuthService;

    @Resource
    private MessageService messageService;

    @Resource
    private VerifyCodeService verifyCodeService;

    @Resource
    private SummaryService summaryService;

    /**
     * 下发给设备的 WebSocket 二进制帧版本：v2 带时间戳，是服务端 AEC 回声对齐的前提
     */
    @Value("${xiaozhi.communication.websocket-protocol-version:2}")
    private int websocketProtocolVersion;


    public PageResult<DeviceResp> page(DevicePageReq req, Integer userId) {
        DevicePageReq r = req == null ? new DevicePageReq() : req;
        return deviceService.page(r.getPageNo(), r.getPageSize(),
                r.getDeviceId(), r.getDeviceName(), r.getRoleName(),
                r.getState(), r.getRoleId(), userId)
            .map(deviceConvert::toResp);
    }

    @Transactional
    public DeviceResp create(DeviceCreateReq req, Integer userId) {
        VerifyCodeBO verifyCode = verifyCodeService.findValidByCode(req.getCode());
        if (verifyCode == null || !StringUtils.hasText(verifyCode.getDeviceId())) {
            throw new IllegalArgumentException("无效验证码");
        }

        // 选了角色就一次绑上，不再让前端先建再改绑：验证码建完就作废，第二步失败只能停在默认角色上
        RoleBO chosenRole = null;
        if (req.getRoleId() != null) {
            chosenRole = requireRole(req.getRoleId());
            requireOwnedBy(chosenRole, userId);
        }

        // 设备已存在：幂等返回（同一用户，选了角色就照选的改绑）或抛出冲突
        Optional<Device> existingDevice = deviceRepository.findById(verifyCode.getDeviceId());
        if (existingDevice.isPresent()) {
            Device d = existingDevice.get();
            if (userId != null && userId.equals(d.getUserId())) {
                if (chosenRole == null) {
                    return deviceConvert.toResp(d, roleNameOf(d.getRoleId()));
                }
                d.bindRole(chosenRole.getRoleId());
                deviceRepository.save(d);
                return deviceConvert.toResp(d, chosenRole.getRoleName());
            }
            throw new IllegalStateException("设备已被其他用户绑定");
        }

        RoleBO selectedRole = chosenRole != null ? chosenRole : roleService.getDefaultOrFirstBO(userId);
        if (selectedRole == null) {
            throw new IllegalStateException("没有配置角色");
        }

        String name = StringUtils.hasText(verifyCode.getType()) ? verifyCode.getType() : "小智";
        Device device = Device.newDevice(verifyCode.getDeviceId(), name, verifyCode.getType(),
                userId, selectedRole.getRoleId());
        deviceRepository.save(device);
        // 绑定成功后作废该设备的验证码，避免同一个码在有效期内被继续试探
        verifyCodeService.deleteByDeviceId(verifyCode.getDeviceId());

        return deviceConvert.toResp(device, selectedRole.getRoleName());
    }

    /**
     * 扫码绑定：通过设备二维码中的设备ID（MAC 地址）直接绑定到当前用户。
     * <p>
     * 防抢绑：贴纸二维码是静态的，任何拿到码的人都能发起绑定，因此要求设备
     * "近期在线"——未绑定设备开机联网（OTA 上报或建立会话）时会生成验证码，
     * 10 分钟内存在有效验证码即视为设备在用户手上。
     */
    @Transactional
    public DeviceResp scanBind(DeviceScanBindReq req, Integer userId) {
        String deviceId = normalizeDeviceId(req.getDeviceId());
        if (!DeviceBO.isMacAddress(deviceId)) {
            throw new IllegalArgumentException("设备ID不正确");
        }

        // 设备已存在：幂等返回（同一用户）或抛出冲突
        Optional<Device> existingDevice = deviceRepository.findById(deviceId);
        if (existingDevice.isPresent()) {
            Device d = existingDevice.get();
            if (userId != null && userId.equals(d.getUserId())) {
                return deviceConvert.toResp(d, roleNameOf(d.getRoleId()));
            }
            throw new IllegalStateException("设备已被其他用户绑定");
        }

        VerifyCodeBO verifyCode = verifyCodeService.findValid(null, deviceId, null);
        if (verifyCode == null) {
            throw new IllegalStateException("设备不在线，请先将设备开机联网后再扫码");
        }

        RoleBO selectedRole = roleService.getDefaultOrFirstBO(userId);
        if (selectedRole == null) {
            throw new IllegalStateException("没有配置角色");
        }

        String name = StringUtils.hasText(verifyCode.getType()) ? verifyCode.getType() : "小智";
        Device device = Device.newDevice(deviceId, name, verifyCode.getType(),
                userId, selectedRole.getRoleId());
        deviceRepository.save(device);
        verifyCodeService.deleteByDeviceId(deviceId);

        return deviceConvert.toResp(device, selectedRole.getRoleName());
    }

    /** 归一化 MAC：二维码贴纸与设备上报都可能是大写或 '-' 分隔，统一成小写冒号格式，避免缓存键与查询键分叉 */
    private String normalizeDeviceId(String raw) {
        return raw == null ? "" : raw.trim().replace('-', ':').toLowerCase();
    }

    @Transactional
    public DeviceResp update(String deviceId, DeviceUpdateReq req) {
        Device device = deviceRepository.findById(deviceId)
                .orElseThrow(() -> new ResourceNotFoundException("设备不存在或无权访问"));

        RoleBO role = null;
        if (req.getRoleId() != null) {
            role = requireRole(req.getRoleId());
            requireSameOwner(role, device);
        }

        device.update(req.getDeviceName(), req.getRoleId(), req.getLocation());
        deviceRepository.save(device);

        // 改了角色的话校验时已经把角色查出来了，没改才按设备当前 roleId 取一次角色名
        return deviceConvert.toResp(device,
                role != null ? role.getRoleName() : roleNameOf(device.getRoleId()));
    }

    /** 角色名只为出参而取，按主键读一次角色（走角色缓存），不为它多跑一次设备与角色的关联查询 */
    private String roleNameOf(Integer roleId) {
        if (roleId == null) {
            return null;
        }
        RoleBO role = roleService.getBO(roleId);
        return role == null ? null : role.getRoleName();
    }

    @Transactional
    public DeviceBatchUpdateResp batchUpdate(DeviceBatchUpdateReq req) {
        if (!StringUtils.hasText(req.getDeviceIds()) || req.getRoleId() == null) {
            throw new IllegalArgumentException("更新失败，请检查设备ID是否正确");
        }
        RoleBO role = requireRole(req.getRoleId());

        int totalCount = 0;
        // 设备不存在时不能算进成功数，否则前端提示的成功条数比实际改动的多
        List<Device> devices = new ArrayList<>();
        for (String rawDeviceId : req.getDeviceIds().split(",")) {
            String deviceId = rawDeviceId.trim();
            if (!StringUtils.hasText(deviceId)) {
                continue;
            }
            totalCount++;
            deviceRepository.findById(deviceId).ifPresent(devices::add);
        }
        if (devices.isEmpty()) {
            throw new IllegalArgumentException("更新失败，请检查设备ID是否正确");
        }
        // 先全部校验再落库，有一台不合规整批不改
        devices.forEach(device -> requireSameOwner(role, device));
        for (Device device : devices) {
            device.bindRole(role.getRoleId());
            deviceRepository.save(device);
        }
        return new DeviceBatchUpdateResp(devices.size(), totalCount);
    }

    private RoleBO requireRole(Integer roleId) {
        RoleBO role = roleService.getBO(roleId);
        if (role == null) {
            throw new IllegalArgumentException("角色不存在或无权访问");
        }
        return role;
    }

    /** 设备只能绑它所属用户的角色：管理员越得过接口上的归属校验，这条不能跟着放开 */
    private static void requireSameOwner(RoleBO role, Device device) {
        requireOwnedBy(role, device.getUserId());
    }

    private static void requireOwnedBy(RoleBO role, Integer deviceOwnerId) {
        if (!Objects.equals(role.getUserId(), deviceOwnerId)) {
            throw new IllegalArgumentException("角色不属于设备所属用户");
        }
    }

    public DeviceResp generateCode(String deviceId, String sessionId, String type) {
        VerifyCodeBO codeBO = deviceService.generateCode(deviceId, sessionId, type);
        return codeBO == null ? null : deviceConvert.toResp(codeBO);
    }

    public int sync(DeviceBO syncData) {
        if (syncData == null || !StringUtils.hasText(syncData.getDeviceId())) {
            return 0;
        }
        return deviceRepository.findById(syncData.getDeviceId()).map(device -> {
            device.sync(syncData.getDeviceName(), syncData.getWifiName(),
                    syncData.getChipModelName(), syncData.getType(),
                    syncData.getVersion(), syncData.getIp(), syncData.getLocation());
            deviceRepository.save(device);
            return 1;
        }).orElse(0);
    }

    @Transactional
    public void delete(String deviceId) {
        if (deviceRepository.findById(deviceId).isEmpty()) {
            throw new ResourceNotFoundException("设备不存在或无权访问");
        }
        deviceRepository.delete(deviceId);
        // 设备本身删完后，其他聚合根挂在这个 deviceId 下的数据不会被自动清理，
        // 不主动清的话历史消息、验证码、记忆摘要都会变成永久孤儿
        verifyCodeService.deleteByDeviceId(deviceId);
        messageService.deleteByDeviceId(deviceId);
        summaryService.deleteByDeviceId(deviceId);
    }

    /**
     * 处理 OTA 请求的核心业务逻辑。
     *
     * @param req 由 Controller 从 HTTP 请求解析出的设备信息
     * @return OTA 响应数据（firmware / activation / websocket 等）
     * @throws IllegalArgumentException 设备ID不正确
     * @throws IllegalStateException    生成验证码失败等内部错误
     */
    public Map<String, Object> handleOta(OtaReq req) {
        if (!StringUtils.hasText(req.getDeviceId()) || !DeviceBO.isMacAddress(req.getDeviceId())) {
            throw new IllegalArgumentException("设备ID不正确");
        }

        // IP 归属只读本地缓存：未命中时由 IpLocationClient 后台补查，本次不落地址，下一次 OTA 再写
        if (StringUtils.hasText(req.getIp())) {
            var ipInfo = ipLocationClient.getIPInfoFromCache(req.getIp());
            if (ipInfo != null && StringUtils.hasText(ipInfo.getLocation())) {
                req.setLocation(ipInfo.getLocation());
            }
        }

        String deviceId = normalizeDeviceId(req.getDeviceId());
        DeviceBO boundDevice = deviceService.getBO(deviceId);
        Map<String, Object> otaResponse = new HashMap<>();

        // --- 固件信息 ---
        Map<String, Object> firmwareInfo = new HashMap<>();
        firmwareInfo.put("url", serverAddressProvider.getOtaAddress());
        firmwareInfo.put("version", "1.0.0");
        otaResponse.put("firmware", firmwareInfo);
        otaResponse.put("server_time", Map.of(
            "timestamp", DateUtils.millis(),
            // 分钟数。设备拿它把时间戳换算成本地时间，跟随应用所在时区
            "timezone_offset", DateUtils.offset().getTotalSeconds() / 60
        ));

        // selectServer 返回 null 只表示注册表里没有对话实例（还没有按容量准入），此时按配置的对话端口下发
        DialogueServerInfo selectedServer = null;
        try {
            selectedServer = dialogueServerRegistry.selectServer();
        } catch (RuntimeException e) {
            log.warn("选择对话服务器失败，回退默认地址, deviceId={}", deviceId, e);
        }
        String websocketAddress = selectedServer != null ? selectedServer.getWebsocketAddress() : serverAddressProvider.getWebsocketAddress();

        if (boundDevice == null) {
            // --- 未绑定设备：生成验证码 ---
            DeviceResp codeResult = generateCode(deviceId, null, req.getType());
            if (codeResult == null || !StringUtils.hasText(codeResult.getCode())) {
                throw new IllegalStateException("生成验证码失败");
            }
            otaResponse.put("activation", Map.of(
                "code", codeResult.getCode(),
                "message", codeResult.getCode(),
                "challenge", deviceId
            ));
            // 语音验证码绑定需要未绑定设备也能接入 WS
            Map<String, Object> websocketData = new HashMap<>();
            websocketData.put("url", websocketAddress);
            websocketData.put("token", deviceAuthService.generateDeviceToken(deviceId));
            websocketData.put("version", websocketProtocolVersion);
            otaResponse.put("websocket", websocketData);
        } else {
            // --- 已绑定设备：返回通信地址 ---
            Map<String, Object> websocketData = new HashMap<>();
            websocketData.put("url", websocketAddress);
            websocketData.put("token", deviceAuthService.generateDeviceToken(deviceId));
            websocketData.put("version", websocketProtocolVersion);
            otaResponse.put("websocket", websocketData);

            // --- 同步设备信息 ---
            DeviceBO syncData = new DeviceBO();
            syncData.setDeviceId(boundDevice.getDeviceId());
            syncData.setDeviceName(boundDevice.getDeviceName());
            syncData.setIp(req.getIp());
            syncData.setLocation(req.getLocation());
            syncData.setWifiName(req.getWifiName());
            syncData.setChipModelName(req.getChipModelName());
            syncData.setType(req.getType());
            syncData.setVersion(req.getVersion());
            try {
                sync(syncData);
            } catch (RuntimeException e) {
                log.warn("同步设备信息失败，不影响OTA返回, deviceId={}", deviceId, e);
            }
        }

        return otaResponse;
    }

    /**
     * 检查 OTA 激活状态。
     *
     * @return true 表示设备已激活，false 表示未激活或设备ID无效
     */
    public boolean checkOtaActivation(String rawDeviceId) {
        if (!StringUtils.hasText(rawDeviceId) || !DeviceBO.isMacAddress(rawDeviceId)) {
            return false;
        }
        String deviceId = normalizeDeviceId(rawDeviceId);
        DeviceBO device = deviceService.getBO(deviceId);
        if (device == null) {
            return false;
        }
        log.info("OTA激活结果查询成功, deviceId: {} 激活时间: {}", deviceId, device.getCreateTime());
        return true;
    }
}
