package com.devknowledge.security;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 独立加密服务，专门负责用户 API Key 等敏感凭据的 AES-256-GCM 加解密与脱敏。
 * 与 JWT 签名密钥彻底解耦，并支持配置 legacyKey 兼容存量历史密文平滑过渡。
 */
@Slf4j
@Service
public class EncryptionService {

    private static final int MIN_MASTER_KEY_LENGTH = 16;

    private final AesUtil masterAes;
    private final AesUtil legacyAes;

    @Autowired
    public EncryptionService(
            @Value("${app.security.aes-master-key:}") String masterKey,
            @Value("${app.security.aes-legacy-key:}") String legacyKey) {
        if (masterKey == null || masterKey.isBlank() || masterKey.trim().length() < MIN_MASTER_KEY_LENGTH) {
            throw new IllegalStateException(
                    "app.security.aes-master-key (AES_MASTER_KEY) 未配置或长度不足 " + MIN_MASTER_KEY_LENGTH + " 字符");
        }
        this.masterAes = new AesUtil(masterKey);
        if (legacyKey != null && !legacyKey.isBlank() && !legacyKey.equals(masterKey)) {
            this.legacyAes = new AesUtil(legacyKey);
        } else {
            this.legacyAes = null;
        }
    }

    public EncryptionService(String masterKey) {
        this(masterKey, null);
    }

    /**
     * 使用当前主密钥加密明文。
     */
    public String encrypt(String plainText) {
        if (plainText == null) {
            throw new IllegalArgumentException("待加密文本不能为空");
        }
        return masterAes.encrypt(plainText);
    }

    /**
     * 优先使用当前主密钥解密；仅当解密失败且配置了 legacyKey 时回退尝试兼容存量密文。
     */
    public String decrypt(String cipherText) {
        if (cipherText == null || cipherText.isBlank()) {
            throw new IllegalArgumentException("待解密密文不能为空");
        }
        try {
            return masterAes.decrypt(cipherText);
        } catch (RuntimeException primaryEx) {
            if (legacyAes == null) {
                throw primaryEx;
            }
            try {
                String plainText = legacyAes.decrypt(cipherText);
                log.debug("使用兼容旧密钥（aes-legacy-key）解密存量密文成功，建议后续重新加密迁移");
                return plainText;
            } catch (RuntimeException legacyEx) {
                primaryEx.addSuppressed(legacyEx);
                throw primaryEx;
            }
        }
    }

    /**
     * 对明文凭据进行脱敏展示，委托 AesUtil.mask。
     */
    public String mask(String plainText) {
        return AesUtil.mask(plainText);
    }
}
