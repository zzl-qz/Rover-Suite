/**
 * 管理端控制台 Web API 层：为静态 SPA（{@code src/main/resources/static}）提供同源 {@code /api/*} JSON 接口。
 *
 * <pre>
 *   静态 SPA 前端
 *     └─ /api/* (AdminApiPaths)
 *          ├─ AdminConfigController  (仪表盘聚合 / 实时曲线 / 路由与实例隔离 / 配置热更新 / 日志与链路)
 *          ├─ AdminAuthController    (登录态与 CSRF 令牌)
 *          └─ AdminErrorHandler      (4xx / 409 / 5xx 统一错误体映射)
 * </pre>
 */
package com.rover.admin.web;
