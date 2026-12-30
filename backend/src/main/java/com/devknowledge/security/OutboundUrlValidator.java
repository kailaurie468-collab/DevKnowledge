package com.devknowledge.security;

import com.devknowledge.service.config.RuntimeConfigReader;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 出站 URL 安全校验器，防范用户配置第三方 Base URL 触发 SSRF。
 * 仅放行 http/https 协议；除管理员显式配置的白名单主机外，拦截环回、私网、链路本地（含云元数据）、
 * 未指定、组播、保留地址以及 IPv6 ULA/链路本地网段。
 */
@Service
public class OutboundUrlValidator {

    @FunctionalInterface
    interface HostResolver {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private final String baseAllowedHostsConfig;
    private final boolean baseAllowFakeIp;
    private volatile Set<String> allowedHosts;
    private volatile boolean allowFakeIp;
    private volatile RuntimeConfigReader configReader;
    private final HostResolver hostResolver;

    @Autowired
    public OutboundUrlValidator(
            @Value("${app.security.outbound-allowed-hosts:}") String allowedHostsConfig,
            @Value("${app.security.outbound-allow-fake-ip:false}") boolean allowFakeIp) {
        this(allowedHostsConfig, allowFakeIp, InetAddress::getAllByName);
    }

    public OutboundUrlValidator(String allowedHostsConfig) {
        this(allowedHostsConfig, false, InetAddress::getAllByName);
    }

    OutboundUrlValidator(String allowedHostsConfig, HostResolver hostResolver) {
        this(allowedHostsConfig, false, hostResolver);
    }

    OutboundUrlValidator(String allowedHostsConfig, boolean allowFakeIp, HostResolver hostResolver) {
        this.baseAllowedHostsConfig = allowedHostsConfig != null ? allowedHostsConfig : "";
        this.baseAllowFakeIp = allowFakeIp;
        this.allowedHosts = parseAllowedHosts(this.baseAllowedHostsConfig);
        this.allowFakeIp = allowFakeIp;
        this.hostResolver = Objects.requireNonNull(hostResolver, "hostResolver 不能为空");
    }

    @Autowired(required = false)
    public void setRuntimeConfigReader(RuntimeConfigReader configReader) {
        this.configReader = configReader;
        if (configReader != null) {
            refreshFromConfig();
            configReader.registerListener("security.", this::refreshFromConfig);
        }
    }

    /**
     * 从动态运行配置中心刷新出站白名单主机与 Fake-IP 放行开关。
     */
    public void refreshFromConfig() {
        RuntimeConfigReader reader = this.configReader;
        if (reader == null) {
            return;
        }
        this.allowFakeIp = reader.getBoolean("security.outbound_allow_fake_ip", this.baseAllowFakeIp);
        String hosts = reader.getString("security.outbound_allowed_hosts", this.baseAllowedHostsConfig);
        this.allowedHosts = parseAllowedHosts(hosts);
    }

    public boolean isAllowFakeIp() {
        return this.allowFakeIp;
    }

    public Set<String> getAllowedHosts() {
        return this.allowedHosts;
    }

    /**
     * 校验出站请求 URL 是否安全；不合法或解析指向受限地址时抛出 IllegalArgumentException。
     */
    public void validate(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            throw new IllegalArgumentException("目标 URL 不能为空");
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("目标 URL 格式无效", e);
        }

        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalArgumentException("仅允许 http 或 https 协议");
        }

        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("目标 URL 不允许包含认证凭据");
        }

        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("目标 URL 端口无效");
        }

        String normalizedHost = normalizeHost(uri.getHost());
        if (normalizedHost.isEmpty()) {
            throw new IllegalArgumentException("目标 URL 缺少有效主机名");
        }

        // 管理员显式放行的受控主机（如本机 Ollama）直接放行
        if (allowedHosts.contains(normalizedHost)) {
            return;
        }

        InetAddress[] addresses;
        try {
            addresses = resolveHost(normalizedHost);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("无法解析目标主机: " + normalizedHost, e);
        }

        if (addresses == null || addresses.length == 0) {
            throw new IllegalArgumentException("无法解析目标主机: " + normalizedHost);
        }

        for (InetAddress address : addresses) {
            if (address == null) {
                throw new IllegalArgumentException("禁止访问内网或受限网络地址: " + normalizedHost);
            }
            if (isFakeIpAddress(address)) {
                if (allowFakeIp && isExternalDomainHost(normalizedHost)) {
                    continue;
                }
                throw new IllegalArgumentException(
                        "禁止访问内网或受限网络地址: " + normalizedHost
                                + "（检测到代理 Fake-IP 网段 198.18.0.0/15，若本机开启了代理 TUN/Fake-IP 模式，请在 .env 设置 OUTBOUND_ALLOW_FAKE_IP=true）");
            }
            if (isRestrictedAddress(address)) {
                throw new IllegalArgumentException("禁止访问内网或受限网络地址: " + normalizedHost);
            }
        }
    }

    /**
     * 受保护 DNS 解析钩子，便于测试覆写离线验证。
     */
    protected InetAddress[] resolveHost(String host) throws UnknownHostException {
        return hostResolver.resolve(host);
    }

    private Set<String> parseAllowedHosts(String config) {
        if (config == null || config.isBlank()) {
            return Set.of();
        }
        return Arrays.stream(config.split(","))
                .map(this::normalizeHost)
                .filter(host -> !host.isEmpty() && !"*".equals(host))
                .collect(Collectors.toUnmodifiableSet());
    }

    private String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]") && normalized.length() >= 2) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    /**
     * 判断是否为常见代理 TUN/Fake-IP 使用的 RFC 2544 网段 198.18.0.0/15（含 IPv4 映射 IPv6）。
     */
    private boolean isFakeIpAddress(InetAddress address) {
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int b0 = bytes[0] & 0xFF;
            int b1 = bytes[1] & 0xFF;
            return b0 == 198 && (b1 == 18 || b1 == 19);
        }
        if (bytes.length == 16 && isIpv4Mapped(bytes)) {
            int b0 = bytes[12] & 0xFF;
            int b1 = bytes[13] & 0xFF;
            return b0 == 198 && (b1 == 18 || b1 == 19);
        }
        return false;
    }

    /**
     * 仅允许像 api.deepseek.com 这样的公网形态域名在开启 allowFakeIp 时通过 198.18/15 校验，
     * 严格排除原始 IP 字面量（IPv4/IPv6）以及 localhost / .local / .internal 等内网后缀。
     */
    private boolean isExternalDomainHost(String normalizedHost) {
        if (normalizedHost == null || !normalizedHost.contains(".") || normalizedHost.contains(":")) {
            return false;
        }
        // 排除点分十进制 IPv4 字面量（如 198.18.2.167）
        if (normalizedHost.matches("^[0-9.]+$")) {
            return false;
        }
        return !normalizedHost.equals("localhost")
                && !normalizedHost.endsWith(".localhost")
                && !normalizedHost.endsWith(".local")
                && !normalizedHost.endsWith(".localdomain")
                && !normalizedHost.endsWith(".internal")
                && !normalizedHost.endsWith(".lan")
                && !normalizedHost.endsWith(".home")
                && !normalizedHost.endsWith(".arpa");
    }

    private boolean isIpv4Mapped(byte[] bytes) {
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                return false;
            }
        }
        return (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF;
    }

    private boolean isRestrictedAddress(InetAddress address) {
        if (address.isAnyLocalAddress()
                || address.isLoopbackAddress()
                || address.isLinkLocalAddress()
                || address.isSiteLocalAddress()
                || address.isMulticastAddress()) {
            return true;
        }

        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address || bytes.length == 4) {
            return isRestrictedIpv4(bytes);
        }
        if (address instanceof Inet6Address || bytes.length == 16) {
            return isRestrictedIpv6(bytes);
        }
        return true;
    }

    private boolean isRestrictedIpv4(byte[] bytes) {
        if (bytes.length != 4) {
            return true;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;
        int b2 = bytes[2] & 0xFF;

        // 0.0.0.0/8 (本网络/未指定)
        if (b0 == 0) {
            return true;
        }
        // 10.0.0.0/8 (私网)
        if (b0 == 10) {
            return true;
        }
        // 100.64.0.0/10 (运营商 NAT / 阿里云元数据 100.100.100.200)
        if (b0 == 100 && (b1 & 0xC0) == 64) {
            return true;
        }
        // 127.0.0.0/8 (环回)
        if (b0 == 127) {
            return true;
        }
        // 169.254.0.0/16 (链路本地 / 云元数据 169.254.169.254)
        if (b0 == 169 && b1 == 254) {
            return true;
        }
        // 172.16.0.0/12 (私网)
        if (b0 == 172 && (b1 & 0xF0) == 16) {
            return true;
        }
        // 192.0.0.0/24 (IETF 协议保留)
        if (b0 == 192 && b1 == 0 && b2 == 0) {
            return true;
        }
        // 192.168.0.0/16 (私网)
        if (b0 == 192 && b1 == 168) {
            return true;
        }
        // 198.18.0.0/15 (基准测试私网)
        if (b0 == 198 && (b1 == 18 || b1 == 19)) {
            return true;
        }
        // 224.0.0.0/4 (组播) 与 240.0.0.0/4 (保留/广播 255.255.255.255)
        return (b0 & 0xF0) == 224 || (b0 & 0xF0) == 240;
    }

    private boolean isRestrictedIpv6(byte[] bytes) {
        if (bytes.length != 16) {
            return true;
        }
        int b0 = bytes[0] & 0xFF;
        int b1 = bytes[1] & 0xFF;

        // fc00::/7 (IPv6 ULA 唯一本地地址 fc00:: ~ fdff::)
        if ((b0 & 0xFE) == 0xFC) {
            return true;
        }
        // fe80::/10 (IPv6 链路本地)
        if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
            return true;
        }
        // fec0::/10 (废弃站点本地)
        if (b0 == 0xFE && (b1 & 0xC0) == 0xC0) {
            return true;
        }
        // ff00::/8 (组播)
        if (b0 == 0xFF) {
            return true;
        }

        // :: 与 ::1
        boolean first15Zero = true;
        for (int i = 0; i < 15; i++) {
            if (bytes[i] != 0) {
                first15Zero = false;
                break;
            }
        }
        if (first15Zero && (bytes[15] == 0 || bytes[15] == 1)) {
            return true;
        }

        // IPv4 映射地址 ::ffff:0:0/96
        boolean isIpv4Mapped = true;
        for (int i = 0; i < 10; i++) {
            if (bytes[i] != 0) {
                isIpv4Mapped = false;
                break;
            }
        }
        if (isIpv4Mapped && (bytes[10] & 0xFF) == 0xFF && (bytes[11] & 0xFF) == 0xFF) {
            byte[] ipv4 = new byte[]{bytes[12], bytes[13], bytes[14], bytes[15]};
            return isRestrictedIpv4(ipv4);
        }

        return false;
    }
}
