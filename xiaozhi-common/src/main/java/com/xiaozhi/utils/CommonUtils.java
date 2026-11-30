package com.xiaozhi.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public class CommonUtils {

    /** 字符串的 MD5，十六进制小写 */
    public static String md5(String str) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(str.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("JDK 缺少 MD5", e);
        }
    }
}
