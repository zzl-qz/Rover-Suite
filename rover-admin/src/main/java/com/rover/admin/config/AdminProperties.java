package com.rover.admin.config;

import com.rover.common.constants.GatewayConstants;
import com.rover.common.constants.NameserverConstants;
import com.rover.common.db.DatabaseConfig;
import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Author: Daylight
 * Created: 2026-08-09 13:45:00
 * Description: Admin 管理口连接与运行配置。
 */
@Data
@ConfigurationProperties(prefix = AdminProperties.PREFIX)
public class AdminProperties {

    public static final String PREFIX = "rover.admin";

    /** Gateway 管理口地址，默认端口 80（与 GatewayConfig.DEFAULT_PORT 保持一致） */
    private String gatewayUrl = GatewayConstants.DEFAULT_URL;
    private String nameserverManageUrl = NameserverConstants.DEFAULT_MANAGE_URL;
    /** 管理口鉴权 token，调用 Gateway/Nameserver 管理口时通过 X-Rover-Admin-Token 携带；空表示不鉴权 */
    private String adminToken;

    /** 单进程 Agent 的服务端资产范围，不接受 HTTP/模型传入的环境或团队覆盖。 */
    private String agentOrganizationId = "local";
    private String agentTeamId = "operators";
    private String agentEnvironmentId = "local";
    /** 留空时从已配置 Gateway URL 的摘要生成稳定 ID。 */
    private String gatewayControlTargetId;
    /** 首次建库的引导口令；仅通过环境/受控配置提供，已有账号不覆盖。 */
    private String bootstrapPassword;

    /**
     * 统一存储后端配置：默认内置 SQLite（零配置单文件）；
     * 多节点部署时可切为 MySQL 或 PostgreSQL，并向下兼容历史 H2。
     */
    private StorageProperties storage = new StorageProperties();

    /** 兼容旧版配置：嵌入式库文件路径（当 storage.path 与 storage.url 均为空时生效）；默认 ./rover-logs/rover */
    private String logStorePath = "./rover-logs/rover";
    /** 落盘记录保留天数（诊断证据类：配置变更/健康翻转/审计），超期清理；默认 30 天 */
    private int logRetentionDays = 30;
    /** 遥测类记录保留天数（指标采样/慢链路/心跳），超期清理；默认 3 天，避免膨胀 */
    private int logTelemetryRetentionDays = 3;
    /** 遥测采集间隔（秒）：周期拉取 Gateway/Nameserver 指标与链路写入落盘库；默认 30 */
    private int logCollectIntervalSeconds = 30;
    /** 异步写入普通(遥测)队列容量；满则 best-effort 丢弃；默认 8192 */
    private int logQueueCapacity = 8192;
    /** 异步写入高优(诊断证据)队列容量；满则短暂阻塞等待，尽量不丢；默认 16384 */
    private int logCriticalCapacity = 16384;

    /**
     * 解析 Admin 持久化存储配置（日志库、账号表、安全控制表与 Agent 状态库共用同一配置）。
     */
    public DatabaseConfig toDatabaseConfig() {
        StorageProperties s = storage == null ? new StorageProperties() : storage;
        String effectivePath = (s.getPath() != null && !s.getPath().isBlank()) ? s.getPath() : logStorePath;
        return DatabaseConfig.resolve(
                s.getType(),
                effectivePath,
                s.getUrl(),
                s.getUsername(),
                s.getPassword(),
                s.getMaxPoolSize());
    }

    @Data
    public static class StorageProperties {
        /** 数据库类型：sqlite（默认）/ mysql / postgresql（别名 pg）/ h2 */
        private String type = "sqlite";
        /** 嵌入式库文件路径（sqlite / h2）；留空则沿用 rover.admin.log-store-path */
        private String path;
        /** 外置数据库 JDBC URL（mysql / postgresql 必填） */
        private String url;
        /** 数据库用户名 */
        private String username;
        /** 数据库密码 */
        private String password;
        /** 连接池上限；<=0 使用内置默认值（嵌入式 4，集中式 10） */
        private int maxPoolSize = 0;
    }
}
