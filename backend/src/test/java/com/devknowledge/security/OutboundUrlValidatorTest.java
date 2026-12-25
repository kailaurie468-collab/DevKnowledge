package com.devknowledge.security;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("OutboundUrlValidator - 出站 SSRF 安全校验")
class OutboundUrlValidatorTest {

    private static OutboundUrlValidator validatorWithDns(String allowedHosts, Map<String, byte[][]> dnsTable) {
        return validatorWithDns(allowedHosts, false, dnsTable);
    }

    private static OutboundUrlValidator validatorWithDns(String allowedHosts, boolean allowFakeIp, Map<String, byte[][]> dnsTable) {
        return new OutboundUrlValidator(allowedHosts, allowFakeIp, host -> {
            byte[][] rawIps = dnsTable.get(host);
            if (rawIps == null) {
                throw new UnknownHostException("Unknown host: " + host);
            }
            InetAddress[] result = new InetAddress[rawIps.length];
            for (int i = 0; i < rawIps.length; i++) {
                result[i] = InetAddress.getByAddress(host, rawIps[i]);
            }
            return result;
        });
    }

    private static byte[] ipv4(int a, int b, int c, int d) {
        return new byte[]{(byte) a, (byte) b, (byte) c, (byte) d};
    }

    private static byte[] ipv6(int... bytes) {
        byte[] result = new byte[16];
        for (int i = 0; i < 16; i++) {
            result[i] = (byte) bytes[i];
        }
        return result;
    }

    @Nested
    @DisplayName("格式与协议校验")
    class SyntaxAndSchemeValidation {

        private final OutboundUrlValidator validator = validatorWithDns("", Map.of());

        @Test
        @DisplayName("拒绝 null 和空白 URL")
        void rejectNullAndBlank() {
            assertThatThrownBy(() -> validator.validate(null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("   "))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @ParameterizedTest
        @ValueSource(strings = {
                "file:///etc/passwd",
                "ftp://example.com/file",
                "gopher://127.0.0.1:6379/_INFO",
                "javascript:alert(1)",
                "dict://127.0.0.1:11211/stat",
                "api.openai.com/v1",
                "http://user:pass@api.openai.com/v1",
                "http://:8080/v1",
                "not a valid url with spaces"
        })
        @DisplayName("拒绝非 http/https 协议、凭据混淆或非法 URI")
        void rejectForbiddenSchemesAndMalformedUris(String url) {
            assertThatThrownBy(() -> validator.validate(url))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Nested
    @DisplayName("IPv4 / IPv6 内网与云元数据拦截（离线 DNS Stub）")
    class RestrictedIpBlocking {

        @Test
        @DisplayName("拦截环回地址 127.0.0.1 与 ::1")
        void blockLoopback() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "loopback-v4.test", new byte[][]{ipv4(127, 0, 0, 1)},
                    "loopback-v4-alt.test", new byte[][]{ipv4(127, 12, 34, 56)},
                    "loopback-v6.test", new byte[][]{ipv6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)}
            ));

            assertThatThrownBy(() -> validator.validate("http://loopback-v4.test:11434/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://loopback-v4-alt.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://loopback-v6.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("拦截 RFC1918 私网段 10/8、172.16/12、192.168/16")
        void blockPrivateIpv4Ranges() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "priv-10.test", new byte[][]{ipv4(10, 0, 0, 8)},
                    "priv-172-start.test", new byte[][]{ipv4(172, 16, 0, 1)},
                    "priv-172-end.test", new byte[][]{ipv4(172, 31, 255, 254)},
                    "priv-192.test", new byte[][]{ipv4(192, 168, 1, 100)}
            ));

            assertThatThrownBy(() -> validator.validate("http://priv-10.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://priv-172-start.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://priv-172-end.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://priv-192.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("拦截链路本地 169.254/16（云元数据 169.254.169.254）与阿里云元数据 100.100.100.200")
        void blockLinkLocalAndCloudMetadata() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "metadata-aws.test", new byte[][]{ipv4(169, 254, 169, 254)},
                    "link-local.test", new byte[][]{ipv4(169, 254, 1, 1)},
                    "metadata-aliyun.test", new byte[][]{ipv4(100, 100, 100, 200)}
            ));

            assertThatThrownBy(() -> validator.validate("http://metadata-aws.test/latest/meta-data/"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://link-local.test/"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://metadata-aliyun.test/latest/meta-data/"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("拦截未指定 0.0.0.0/::、组播、广播以及 IPv6 ULA(fc00::/7) 与链路本地(fe80::/10)")
        void blockUnspecifiedMulticastAndIpv6Local() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "unspec-v4.test", new byte[][]{ipv4(0, 0, 0, 0)},
                    "unspec-v6.test", new byte[][]{ipv6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)},
                    "multicast-v4.test", new byte[][]{ipv4(224, 0, 0, 1)},
                    "broadcast-v4.test", new byte[][]{ipv4(255, 255, 255, 255)},
                    "ipv6-ula-fc.test", new byte[][]{ipv6(0xFC, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)},
                    "ipv6-ula-fd.test", new byte[][]{ipv6(0xFD, 0x12, 0x34, 0x56, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)},
                    "ipv6-link-local.test", new byte[][]{ipv6(0xFE, 0x80, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)},
                    "ipv6-multicast.test", new byte[][]{ipv6(0xFF, 0x02, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1)},
                    "ipv4-mapped-v6.test", new byte[][]{ipv6(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0xFF, 0xFF, 169, 254, 169, 254)}
            ));

            for (String host : new String[]{
                    "unspec-v4.test", "unspec-v6.test", "multicast-v4.test", "broadcast-v4.test",
                    "ipv6-ula-fc.test", "ipv6-ula-fd.test", "ipv6-link-local.test",
                    "ipv6-multicast.test", "ipv4-mapped-v6.test"
            }) {
                assertThatThrownBy(() -> validator.validate("http://" + host + "/v1"))
                        .as("应拦截受限主机: %s", host)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }

        @Test
        @DisplayName("多条 DNS 解析结果中只要有一条指向私网即整体拦截")
        void blockWhenAnyResolvedAddressIsPrivate() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "dual-record.test", new byte[][]{
                            ipv4(93, 184, 216, 34),
                            ipv4(10, 0, 0, 5)
                    }
            ));

            assertThatThrownBy(() -> validator.validate("https://dual-record.test/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("DNS 解析失败时抛出 IllegalArgumentException")
        void blockWhenDnsResolutionFails() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of());

            assertThatThrownBy(() -> validator.validate("https://nonexistent.invalid/v1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("无法解析目标主机");
        }
    }

    @Nested
    @DisplayName("公网放行与白名单放行")
    class PublicAndWhitelistAllowing {

        @Test
        @DisplayName("合法公网 IPv4 / IPv6 地址正常放行")
        void allowPublicAddresses() {
            OutboundUrlValidator validator = validatorWithDns("", Map.of(
                    "api.openai.com", new byte[][]{ipv4(104, 18, 7, 192)},
                    "edge-172-15.test", new byte[][]{ipv4(172, 15, 0, 1)},
                    "edge-172-32.test", new byte[][]{ipv4(172, 32, 0, 1)},
                    "ipv6-public.test", new byte[][]{ipv6(0x26, 0x06, 0x28, 0x00, 0x02, 0x20, 0, 1, 0x02, 0x48, 0x18, 0x93, 0x25, 0xC8, 0x19, 0x46)}
            ));

            assertThatCode(() -> validator.validate("https://api.openai.com/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("https://edge-172-15.test/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("https://edge-172-32.test/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("https://ipv6-public.test/v1")).doesNotThrowAnyException();
        }

        @Test
        @DisplayName("显式配置的白名单主机（如本地 Ollama）直接放行，未列入白名单的内网主机仍拦截")
        void allowWhitelistedHostsOnly() {
            OutboundUrlValidator validator = validatorWithDns(
                    " localhost , 127.0.0.1, [::1], ollama.internal ",
                    Map.of(
                            "localhost", new byte[][]{ipv4(127, 0, 0, 1)},
                            "ollama.internal", new byte[][]{ipv4(192, 168, 10, 50)},
                            "other.internal", new byte[][]{ipv4(192, 168, 10, 51)}
                    ));

            assertThatCode(() -> validator.validate("http://localhost:11434/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("http://LOCALHOST.:11434/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("http://127.0.0.1:11434/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("http://[::1]:11434/v1")).doesNotThrowAnyException();
            assertThatCode(() -> validator.validate("http://ollama.internal:11434/v1")).doesNotThrowAnyException();

            assertThatThrownBy(() -> validator.validate("http://other.internal:11434/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("白名单配置通配符 * 不会被当作放行所有主机")
        void ignoreWildcardInWhitelist() {
            OutboundUrlValidator validator = validatorWithDns("*", Map.of(
                    "evil.local", new byte[][]{ipv4(127, 0, 0, 1)}
            ));

            assertThatThrownBy(() -> validator.validate("http://evil.local/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
        }

        @Test
        @DisplayName("默认关闭 Fake-IP 放行时拦截 198.18.0.0/15 并给出配置提示")
        void blockFakeIpByDefaultWithHint() {
            OutboundUrlValidator validator = validatorWithDns("", false, Map.of(
                    "api.deepseek.com", new byte[][]{ipv4(198, 18, 2, 167)}
            ));

            assertThatThrownBy(() -> validator.validate("https://api.deepseek.com/v1"))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("OUTBOUND_ALLOW_FAKE_IP=true");
        }

        @Test
        @DisplayName("开启 allowFakeIp 时仅放行公网域名解析出的 198.18/15，仍拦截裸 IP、内网后缀与所有私网/元数据段")
        void allowFakeIpForExternalDomainsOnly() {
            OutboundUrlValidator validator = validatorWithDns("", true, Map.of(
                    "api.deepseek.com", new byte[][]{ipv4(198, 18, 2, 167)},
                    "198.18.2.167", new byte[][]{ipv4(198, 18, 2, 167)},
                    "svc.internal", new byte[][]{ipv4(198, 18, 2, 168)},
                    "box.local", new byte[][]{ipv4(198, 18, 2, 169)},
                    "evil.example.com", new byte[][]{ipv4(127, 0, 0, 1)},
                    "meta.example.com", new byte[][]{ipv4(169, 254, 169, 254)}
            ));

            assertThatCode(() -> validator.validate("https://api.deepseek.com/v1")).doesNotThrowAnyException();

            assertThatThrownBy(() -> validator.validate("http://198.18.2.167/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://svc.internal/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("http://box.local/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("https://evil.example.com/v1"))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> validator.validate("https://meta.example.com/latest/meta-data/"))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}
