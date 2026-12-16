/**
 * 控制台身份认证、实时 RBAC 授权、生产写停/双人审批恢复与机器令牌管理层。
 *
 * <p>请求安全链路：
 * <pre>
 *   HTTP Request
 *     │
 *     ├─ [1] AgentSecurityFilters.ReleasePayload  (限制发布事件请求体 &lt;= 16KiB)
 *     ├─ [2] AgentSecurityFilters.Machine         (Bearer rvr_* 令牌校验 → MachineTokenStore)
 *     ├─ [3] Spring Security Session / CSRF       (AdminUserStore + AdminSecurityConfiguration)
 *     └─ [4] AgentSecurityFilters.Permissions     (实时权限检查 + 写停开关拦截 → AgentSecurityService)
 * </pre>
 *
 * <p>核心分工：
 * <ul>
 *   <li>{@link com.rover.admin.security.AgentSecurityService}：对外实现 {@code AgentAccess}，协调写门闩（{@code writeGate}）、
 *       RBAC 权限计算与生产启动校验；</li>
 *   <li>{@link com.rover.admin.security.WriteStopControl}：维护 {@code admin_agent_control} 与
 *       {@code admin_agent_write_resume} 的代次化写停与 15 分钟双人恢复审批；</li>
 *   <li>{@link com.rover.admin.security.MachineTokenStore}：管理 {@code ALERT / RELEASE} 机器令牌（仅落盘 SHA-256 哈希）；</li>
 *   <li>{@link com.rover.admin.security.AdminUserStore}：持久化控制台用户与 BCrypt 密码，并防止停用/降权最后一个管理员。</li>
 * </ul>
 */
package com.rover.admin.security;
