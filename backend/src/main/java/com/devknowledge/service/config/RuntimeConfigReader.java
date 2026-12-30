package com.devknowledge.service.config;

/**
 * 动态运行配置只读契约（跨模块共享接口，由配置中心服务提供具体实现）。
 */
public interface RuntimeConfigReader {

    /**
     * 读取布尔类型配置，缺失或解析失败时返回默认值。
     */
    boolean getBoolean(String key, boolean defaultValue);

    /**
     * 读取整型配置，缺失或解析失败时返回默认值。
     */
    int getInt(String key, int defaultValue);

    /**
     * 读取长整型配置，缺失或解析失败时返回默认值。
     */
    long getLong(String key, long defaultValue);

    /**
     * 读取双精度浮点配置，缺失或解析失败时返回默认值。
     */
    double getDouble(String key, double defaultValue);

    /**
     * 读取字符串类型配置，缺失时返回默认值。
     */
    String getString(String key, String defaultValue);

    /**
     * 注册配置前缀变更监听器，当匹配前缀的配置热更新后触发回调。
     *
     * @param prefix   配置键前缀（如 {@code "redis."}、{@code "security."}）
     * @param onChange 配置变更后的回调逻辑（须非阻塞或自行调度）
     */
    void registerListener(String prefix, Runnable onChange);
}
