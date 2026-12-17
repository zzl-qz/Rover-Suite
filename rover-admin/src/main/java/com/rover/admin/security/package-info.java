/**
 * 控制台登录、会话认证、RBAC 权限与安全审计包。
 *
 * <h2>请求过滤链与核心组件</h2>
 * <ul>
 *   <li>{@link com.rover.admin.security.AdminSecurityConfiguration}：Spring Security 过滤链，启用表单登录、
 *       CSRF Cookie/Header 保护、防爆破限流、安全响应头与站内防开放重定向校验；</li>
 *   <li>{@link com.rover.admin.security.AdminSecurityFilters}：对 {@code /api/**} 执行实时 RBAC 权限校验并注入审计主体；</li>
 *   <li>{@link com.rover.admin.security.AdminUserStore} 与 {@link com.rover.admin.security.SecurityJdbcSupport}：
 *       持久化管理 {@code admin_user} 与 {@code admin_audit} 表（兼容 SQLite / MySQL / PostgreSQL / H2）；</li>
 *   <li>{@link com.rover.admin.security.AdminAuthController}：提供登录态/CSRF 下发（{@code GET /api/auth/status}）
 *       与自助改密（{@code POST /api/auth/password}）。</li>
 * </ul>
 */
package com.rover.admin.security;
