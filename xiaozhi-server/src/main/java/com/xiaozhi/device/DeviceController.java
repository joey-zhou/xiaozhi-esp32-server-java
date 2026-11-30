package com.xiaozhi.device;

import com.xiaozhi.server.web.BaseController;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.util.List;
import java.util.Map;

import cn.dev33.satoken.annotation.SaCheckPermission;
import cn.dev33.satoken.annotation.SaIgnore;
import org.apache.commons.lang3.StringUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import com.xiaozhi.common.annotation.AuditLog;
import com.xiaozhi.common.annotation.CheckOwner;
import com.xiaozhi.common.model.req.DeviceBatchUpdateReq;
import com.xiaozhi.common.model.req.DeviceCreateReq;
import com.xiaozhi.common.model.req.DevicePageReq;
import com.xiaozhi.common.model.req.DeviceScanBindReq;
import com.xiaozhi.common.model.req.DeviceUpdateReq;
import com.xiaozhi.common.model.req.OtaReq;
import com.xiaozhi.common.model.resp.DeviceBatchUpdateResp;
import com.xiaozhi.common.model.resp.DeviceResp;
import com.xiaozhi.common.model.PageResult;
import com.xiaozhi.common.web.ApiResponse;
import com.xiaozhi.common.web.TrustedProxyPolicy;
import com.xiaozhi.utils.JsonUtil;
import com.xiaozhi.common.web.CurrentUser;

import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.enums.ParameterIn;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.Resource;
import lombok.extern.slf4j.Slf4j;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;

/**
 * 设备管理
 * 
 * @author Joey
 * 
 */

@Slf4j
@RestController
@RequestMapping("/api/device")
@Tag(name = "设备管理", description = "设备相关操作")
public class DeviceController extends BaseController {

    private static final ObjectMapper OTA_JSON = JsonUtil.copy();

    @Resource
    private DeviceAppService deviceAppService;

    @Resource
    private TrustedProxyPolicy trustedProxyPolicy;

    /**
     * 设备查询
     */
    @GetMapping("")
    @ResponseBody
    @SaCheckPermission("system:device:api:list")
    @Operation(summary = "根据条件查询设备", description = "返回设备信息列表")
    public ApiResponse<PageResult<DeviceResp>> list(@Valid DevicePageReq req) {
        return ApiResponse.success(deviceAppService.page(req, CurrentUser.id()));
    }

    /**
     * 批量更新设备
     */
    @PostMapping("/batchUpdate")
    @ResponseBody
    @SaCheckPermission("system:device:api:batch-update")
    @AuditLog(module = "设备管理", operation = "批量更新设备")
    @CheckOwner(resource = "device", id = "#param.deviceIds != null ? #param.deviceIds.split(',') : null")
    @CheckOwner(resource = "role", id = "#param.roleId")
    @Operation(summary = "批量更新设备", description = "批量更新多个设备的角色")
    public ApiResponse<DeviceBatchUpdateResp> batchUpdate(@Valid @RequestBody DeviceBatchUpdateReq param) {
        DeviceBatchUpdateResp data = deviceAppService.batchUpdate(param);
        return ApiResponse.success("成功更新" + data.getSuccessCount() + "个设备", data);
    }

    /**
     * 添加设备
     */
    @PostMapping("")
    @ResponseBody
    @SaCheckPermission("system:device:api:create")
    @CheckOwner(resource = "role", id = "#param.roleId")
    @AuditLog(module = "设备管理", operation = "创建设备")
    @Operation(summary = "添加设备", description = "使用设备验证码添加设备到当前用户账户")
    public ApiResponse<DeviceResp> create(@Valid @RequestBody DeviceCreateReq param) {
        return ApiResponse.success(deviceAppService.create(param, CurrentUser.id()));
    }

    /**
     * 扫码绑定设备
     */
    @PostMapping("/scan-bind")
    @ResponseBody
    @SaCheckPermission("system:device:api:create")
    @AuditLog(module = "设备管理", operation = "扫码绑定设备")
    @Operation(summary = "扫码绑定设备", description = "使用设备二维码中的设备ID（MAC地址）绑定设备到当前用户账户，要求设备近期在线")
    public ApiResponse<DeviceResp> scanBind(@Valid @RequestBody DeviceScanBindReq param) {
        return ApiResponse.success(deviceAppService.scanBind(param, CurrentUser.id()));
    }

    /**
     * 设备信息更新
     */
    @PutMapping("/{deviceId}")
    @ResponseBody
    @SaCheckPermission("system:device:api:update")
    @CheckOwner(resource = "device", id = "#deviceId")
    @CheckOwner(resource = "role", id = "#param.roleId")
    @AuditLog(module = "设备管理", operation = "更新设备")
    @Operation(summary = "更新设备信息", description = "更新设备名称、角色、功能列表等信息")
    public ApiResponse<DeviceResp> update(@PathVariable String deviceId, @Valid @RequestBody DeviceUpdateReq param) {
        return ApiResponse.success(deviceAppService.update(deviceId, param));
    }

    /**
     * 删除设备
     */
    @DeleteMapping("/{deviceId}")
    @ResponseBody
    @SaCheckPermission("system:device:api:delete")
    @CheckOwner(resource = "device", id = "#deviceId")
    @AuditLog(module = "设备管理", operation = "删除设备")
    @Operation(summary = "删除设备", description = "从当前用户账户中删除指定设备")
    public ApiResponse<Void> delete(@PathVariable String deviceId) {
        deviceAppService.delete(deviceId);
        return ApiResponse.success("删除成功");
    }

    @SaIgnore
    @RequestMapping(value = "/ota", method = {RequestMethod.GET, RequestMethod.POST})
    @ResponseBody
    @Operation(summary = "处理OTA请求", description = "返回OTA结果")
    public ResponseEntity<byte[]> ota(
        @Parameter(description = "设备ID") @RequestHeader(value = "Device-Id", required = false) String deviceIdHeader,
        @RequestBody(required = false) String requestBody,
        HttpServletRequest request) {
        try {
            OtaReq otaReq = parseOtaRequest(deviceIdHeader, requestBody, request);
            Map<String, Object> otaResponse = deviceAppService.handleOta(otaReq);
            return buildJsonResponse(HttpStatus.OK, otaResponse);
        } catch (IllegalArgumentException e) {
            return buildJsonResponse(HttpStatus.BAD_REQUEST, Map.of("error", e.getMessage()));
        } catch (RuntimeException e) {
            log.error("处理OTA请求失败", e);
            return buildJsonResponse(HttpStatus.INTERNAL_SERVER_ERROR, Map.of("error", "处理请求失败"));
        }
    }

    @SaIgnore
    @PostMapping("/ota/activate")
    @ResponseBody
    @Operation(summary = "查询OTA激活状态", description = "返回OTA激活状态")
    public ResponseEntity<String> otaActivate(
        @Parameter(name = "Device-Id", description = "设备唯一标识", in = ParameterIn.HEADER)
        @RequestHeader(value = "Device-Id", required = false) String deviceId) {
        try {
            return deviceAppService.checkOtaActivation(deviceId)
                    ? ResponseEntity.ok("success")
                    : ResponseEntity.status(202).build();
        } catch (RuntimeException e) {
            log.error("OTA激活失败", e);
            return ResponseEntity.status(202).build();
        }
    }

    /**
     * 从 HTTP 请求中解析出 OTA 所需的设备信息。
     */
    private OtaReq parseOtaRequest(String deviceIdHeader, String requestBody, HttpServletRequest request) {
        OtaReq req = new OtaReq();
        Map<String, Object> jsonData = Map.of();
        if (StringUtils.isNotBlank(requestBody)) {
            try {
                jsonData = OTA_JSON.readValue(requestBody, new TypeReference<>() {});
            } catch (IOException e) {
                log.debug("JSON解析失败: {}", e.getMessage());
            }
        }

        // --- 设备ID：优先 Header，其次 Body ---
        if (StringUtils.isNotBlank(deviceIdHeader)) {
            req.setDeviceId(deviceIdHeader);
        } else {
            Object macAddress = jsonData.get("mac_address");
            if (macAddress instanceof String mac && StringUtils.isNotBlank(mac)) {
                req.setDeviceId(mac);
            } else if (jsonData.get("mac") instanceof String mac) {
                req.setDeviceId(mac);
            }
        }

        // --- 硬件 / 网络信息 ---
        if (jsonData.get("chip_model_name") instanceof String chipModel) {
            req.setChipModelName(chipModel);
        }
        if (jsonData.get("application") instanceof Map<?, ?> application
            && application.get("version") instanceof String version) {
            req.setVersion(version);
        }
        if (jsonData.get("board") instanceof Map<?, ?> board) {
            if (board.get("ssid") instanceof String wifiName) {
                req.setWifiName(wifiName);
            }
            if (board.get("type") instanceof String deviceType) {
                req.setType(deviceType);
            }
        }

        // /ota 匿名开放，落库与归属查询用的 IP 只能取可信来源，不采信代理头原文
        req.setIp(trustedProxyPolicy.resolveClientIp(request));
        return req;
    }

    private ResponseEntity<byte[]> buildJsonResponse(HttpStatus status, Object responseData) {
        try {
            byte[] responseBytes = OTA_JSON.writeValueAsBytes(responseData);
            HttpHeaders headers = new HttpHeaders();
            headers.setContentType(MediaType.APPLICATION_JSON);
            headers.setContentLength(responseBytes.length);
            return new ResponseEntity<>(responseBytes, headers, status);
        } catch (JsonProcessingException e) {
            log.error("序列化OTA响应失败", e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

}
