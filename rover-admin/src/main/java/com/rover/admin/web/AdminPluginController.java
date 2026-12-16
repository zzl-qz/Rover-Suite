package com.rover.admin.web;

import com.rover.admin.service.AdminConfigService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 路由插件目录、单路由插件编排热更新与可复用插件组合模板管理 API。
 * 与 {@link AdminConfigController} 共用同源 {@code /api/*} 鉴权、RBAC 与 CSRF 保护边界。
 */
@RestController
@RequestMapping(AdminApiPaths.PREFIX)
public class AdminPluginController {

    private final AdminConfigService configService;

    public AdminPluginController(AdminConfigService configService) {
        this.configService = configService;
    }

    /** 读取 Gateway 已注册插件目录、当前模板及路由生效插件摘要。 */
    @GetMapping(AdminApiPaths.PLUGINS)
    public Map<String, Object> plugins() {
        return configService.loadPlugins();
    }

    /** 原子热更新单条路由的插件编排配置（PUT 主入口）。 */
    @PutMapping(AdminApiPaths.ROUTES_PLUGINS)
    public Map<String, Object> updateRoutePlugins(@RequestBody Map<String, Object> body) {
        return configService.updateRoutePlugins(body);
    }

    /** 单条路由插件编排热更新兼容别名（POST），语义与 PUT 完全一致。 */
    @PostMapping(AdminApiPaths.ROUTES_PLUGINS)
    public Map<String, Object> updateRoutePluginsPost(@RequestBody Map<String, Object> body) {
        return configService.updateRoutePlugins(body);
    }

    /** 读取 Gateway 可复用命名插件组合模板（pluginConfigs）。 */
    @GetMapping(AdminApiPaths.PLUGIN_CONFIGS)
    public Map<String, Object> pluginConfigs() {
        return configService.loadPluginConfigs();
    }

    /** 原子热更新 Gateway 可复用命名插件组合模板（pluginConfigs）。 */
    @PutMapping(AdminApiPaths.PLUGIN_CONFIGS)
    public Map<String, Object> updatePluginConfigs(@RequestBody Map<String, Object> body) {
        return configService.updatePluginConfigs(body);
    }
}
