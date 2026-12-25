package com.devknowledge.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("EncryptionService - 独立 AES-256-GCM 加密服务")
class EncryptionServiceTest {

    private static final String MASTER_KEY = "unit-test-master-key-at-least-32-chars!!";
    private static final String LEGACY_KEY = "unit-test-legacy-key-from-old-deployment";
    private static final String WRONG_KEY = "another-completely-different-secret-key!";

    @Nested
    @DisplayName("构造器启动校验（fail-fast）")
    class ConstructorValidation {

        @Test
        @DisplayName("masterKey 为 null 时抛出 IllegalStateException")
        void rejectNullMasterKey() {
            assertThatThrownBy(() -> new EncryptionService(null, null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("aes-master-key");
        }

        @Test
        @DisplayName("masterKey 为空字符串或纯空白时抛出 IllegalStateException")
        void rejectBlankMasterKey() {
            assertThatThrownBy(() -> new EncryptionService("", null))
                    .isInstanceOf(IllegalStateException.class);
            assertThatThrownBy(() -> new EncryptionService("                    ", null))
                    .isInstanceOf(IllegalStateException.class);
        }

        @Test
        @DisplayName("masterKey 长度不足 16 字符时抛出 IllegalStateException")
        void rejectShortMasterKey() {
            assertThatThrownBy(() -> new EncryptionService("short-15-chars!", null))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("16");
        }

        @Test
        @DisplayName("masterKey 恰好 16 字符时允许初始化")
        void acceptExact16CharMasterKey() {
            EncryptionService service = new EncryptionService("1234567890abcdef", null);
            String cipher = service.encrypt("sk-exact-16-test");
            assertThat(service.decrypt(cipher)).isEqualTo("sk-exact-16-test");
        }
    }

    @Nested
    @DisplayName("加解密与随机 IV")
    class EncryptAndDecrypt {

        @Test
        @DisplayName("正常加解密往返一致（含中英文与特殊符号）")
        void roundTrip() {
            EncryptionService service = new EncryptionService(MASTER_KEY);
            String plain = "sk-proj-AbCdEf1234567890-中文测试!@#";

            String cipher = service.encrypt(plain);
            assertThat(cipher).isNotBlank().isNotEqualTo(plain);
            assertThat(service.decrypt(cipher)).isEqualTo(plain);
        }

        @Test
        @DisplayName("相同明文每次加密产生不同密文（随机 IV）")
        void randomIvProducesDistinctCiphertexts() {
            EncryptionService service = new EncryptionService(MASTER_KEY);
            String cipher1 = service.encrypt("sk-same-api-key-123456");
            String cipher2 = service.encrypt("sk-same-api-key-123456");

            assertThat(cipher1).isNotEqualTo(cipher2);
            assertThat(service.decrypt(cipher1)).isEqualTo("sk-same-api-key-123456");
            assertThat(service.decrypt(cipher2)).isEqualTo("sk-same-api-key-123456");
        }

        @Test
        @DisplayName("空输入拒绝加解密")
        void rejectInvalidInput() {
            EncryptionService service = new EncryptionService(MASTER_KEY);

            assertThatThrownBy(() -> service.encrypt(null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.decrypt(null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> service.decrypt("   "))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("旧密钥兼容解密（legacyKey 迁移）")
    class LegacyKeyFallback {

        @Test
        @DisplayName("优先使用 masterKey 解密新密文")
        void decryptWithMasterKeyFirst() {
            EncryptionService service = new EncryptionService(MASTER_KEY, LEGACY_KEY);
            String cipher = service.encrypt("sk-new-key-9999");

            assertThat(service.decrypt(cipher)).isEqualTo("sk-new-key-9999");
        }

        @Test
        @DisplayName("配置 legacyKey 时可兼容解密旧密钥加密的存量密文")
        void decryptLegacyCiphertextWhenLegacyKeyConfigured() {
            String legacyCipher = new AesUtil(LEGACY_KEY).encrypt("sk-legacy-stored-key-8888");
            EncryptionService service = new EncryptionService(MASTER_KEY, LEGACY_KEY);

            assertThat(service.decrypt(legacyCipher)).isEqualTo("sk-legacy-stored-key-8888");
        }

        @Test
        @DisplayName("未配置 legacyKey 时无法解密旧密文")
        void failLegacyCiphertextWithoutLegacyKey() {
            String legacyCipher = new AesUtil(LEGACY_KEY).encrypt("sk-legacy-stored-key-8888");
            EncryptionService service = new EncryptionService(MASTER_KEY, "");

            assertThatThrownBy(() -> service.decrypt(legacyCipher))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("解密失败");
        }

        @Test
        @DisplayName("主密钥与旧密钥均不匹配时抛出解密失败异常")
        void failWhenNeitherKeyMatches() {
            String wrongCipher = new AesUtil(WRONG_KEY).encrypt("sk-other-key");
            EncryptionService service = new EncryptionService(MASTER_KEY, LEGACY_KEY);

            assertThatThrownBy(() -> service.decrypt(wrongCipher))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("解密失败");
        }
    }

    @Nested
    @DisplayName("脱敏展示")
    class Masking {

        @Test
        @DisplayName("正常长度 API Key 保留前 4 后 4 位")
        void maskNormalKey() {
            EncryptionService service = new EncryptionService(MASTER_KEY);
            assertThat(service.mask("sk-1234567890abcdef")).isEqualTo("sk-1****cdef");
        }

        @Test
        @DisplayName("短字符串或 null 返回 ****")
        void maskShortOrNull() {
            EncryptionService service = new EncryptionService(MASTER_KEY);
            assertThat(service.mask("short")).isEqualTo("****");
            assertThat(service.mask(null)).isEqualTo("****");
        }
    }
}
