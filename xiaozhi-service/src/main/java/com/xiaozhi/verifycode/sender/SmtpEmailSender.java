package com.xiaozhi.verifycode.sender;

import io.github.biezhi.ome.OhMyEmail;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Properties;

import lombok.extern.slf4j.Slf4j;
/**
 * 邮件发送（SMTP，默认 QQ 邮箱）
 *
 * @author Joey
 */
@Slf4j
@Component
public class SmtpEmailSender {

    // 空默认值：xiaozhi-ai/xiaozhi-dialogue 进程整体组件扫描会扫到这个类，
    // 它们的配置里没有这两个键，不带默认值会导致这些进程启动失败
    @Value("${email.smtp.username:}")
    private String emailUsername;

    @Value("${email.smtp.password:}")
    private String emailPassword;

    @Value("${email.smtp.host:smtp.qq.com}")
    private String smtpHost;

    @Value("${email.smtp.port:465}")
    private int smtpPort;

    /** true 走 465 这类直接加密的端口，false 走 587 这类先明文再 STARTTLS 的端口 */
    @Value("${email.smtp.ssl:true}")
    private boolean smtpSsl;

    /**
     * 发送邮件
     *
     * @param to 收件人邮箱
     * @param subject 邮件主题
     * @param htmlContent 邮件正文（HTML）
     * @param fromName 发件人名称
     * @return 是否发送成功
     */
    public boolean send(String to, String subject, String htmlContent, String fromName) {
        try {
            // 验证邮箱格式
            if (!isValidEmail(to)) {
                log.warn("邮箱格式不正确: {}", maskEmail(to));
                return false;
            }

            // 检查邮箱配置
            if (!StringUtils.hasText(emailUsername) || !StringUtils.hasText(emailPassword)) {
                log.error("未配置第三方邮箱认证信息");
                return false;
            }

            // 配置邮件发送
            OhMyEmail.config(smtpProperties(), emailUsername, emailPassword);

            // 发送邮件
            OhMyEmail.subject(subject)
                    .from(fromName)
                    .to(to)
                    .html(htmlContent)
                    .send();

            return true;

        } catch (Exception e) {
            String errorMsg = getErrorMessage(e);
            log.warn("邮件发送失败: {} -> {}, 错误: {}", fromName, maskEmail(to), errorMsg, e);
            return false;
        }
    }

    Properties smtpProperties() {
        Properties properties = OhMyEmail.defaultConfig(false);
        properties.put("mail.smtp.host", smtpHost);
        properties.put("mail.smtp.port", String.valueOf(smtpPort));
        properties.put("mail.smtp.ssl.enable", String.valueOf(smtpSsl));
        properties.put("mail.smtp.starttls.enable", String.valueOf(!smtpSsl));
        return properties;
    }

    /**
     * 简单验证邮箱格式
     *
     * @param email 邮箱地址
     * @return 是否有效
     */
    private boolean isValidEmail(String email) {
        if (email == null || email.isEmpty()) {
            return false;
        }
        // 简单的邮箱格式验证，包含@符号且@后面有.
        return email.matches("^[^@]+@[^@]+\\.[^@]+$");
    }

    /**
     * 根据异常类型获取错误信息
     *
     * @param e 异常
     * @return 错误信息
     */
    private String getErrorMessage(Exception e) {
        if (e.getMessage() == null) {
            return "发送失败";
        }

        String message = e.getMessage();
        if (message.contains("non-existent account") ||
                message.contains("550") ||
                message.contains("recipient")) {
            return "邮箱地址不存在或无效";
        } else if (message.contains("Authentication failed")) {
            return "邮箱服务认证失败，请联系管理员";
        } else if (message.contains("timed out")) {
            return "邮件发送超时，请稍后重试";
        }

        return "发送失败: " + message;
    }

    /**
     * 日志脱敏：邮箱只保留 @ 前最多 2 位，其余用 *** 代替
     */
    static String maskEmail(String email) {
        if (email == null || email.isEmpty()) {
            return "***";
        }
        int at = email.indexOf('@');
        if (at <= 0) {
            return "***";
        }
        String local = email.substring(0, at);
        String visible = local.length() <= 2 ? local.substring(0, 1) : local.substring(0, 2);
        return visible + "***" + email.substring(at);
    }
}
