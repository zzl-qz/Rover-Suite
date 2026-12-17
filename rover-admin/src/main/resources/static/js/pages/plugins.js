/** 插件中心页（已注册插件目录 + 可复用插件组合模板）与插件预设公共工具。 */
window.RoverAdminPages = window.RoverAdminPages || {};

(function () {
    'use strict';

    const PLUGIN_PRESETS = {
        'access-log': {
            defaultPriority: 10,
            label: '访问日志',
            config: {
                sink: 'stdout',
                sampleRate: 1.0,
                alwaysLogErrors: true,
                slowThresholdMs: 1000,
                includeHeaders: ['User-Agent', 'X-Request-Id'],
                redactHeaders: ['Authorization', 'Cookie'],
            },
        },
        'mock-response': {
            defaultPriority: 50,
            label: 'Mock 响应',
            config: {
                status: 200,
                contentType: 'application/json; charset=UTF-8',
                headers: { 'X-Mock': 'true' },
                body: '{"ok":true}',
            },
        },
        'proxy-cache': {
            defaultPriority: 80,
            label: '代理响应缓存',
            config: {
                store: 'memory',
                maxEntries: 1024,
                maxBodyBytes: 262144,
                ttlSeconds: 30,
                cacheStatuses: [200, 301, 302, 404],
                varyHeaders: ['Accept-Language'],
            },
        },
        'ip-restriction': {
            defaultPriority: 100,
            label: 'IP 黑白名单',
            config: {
                whitelist: ['127.0.0.1', '10.0.0.0/8'],
                blacklist: [],
                status: 403,
                message: 'Forbidden',
            },
        },
        'request-validation': {
            defaultPriority: 115,
            label: '请求参数校验',
            config: {
                requiredHeaders: ['X-Tenant-Id'],
                requiredQueryParams: [],
                queryPatterns: {},
                maxBodyBytes: 65536,
                bodySchema: {
                    type: 'object',
                    required: ['name'],
                    properties: {
                        name: { type: 'string', minLength: 1, maxLength: 64 },
                    },
                },
            },
        },
        waf: {
            defaultPriority: 120,
            label: 'WAF 安全防护',
            config: {
                mode: 'block',
                rulesets: ['sqli', 'xss', 'path-traversal', 'cmd-injection', 'ssrf', 'scanner'],
                inspectPath: true,
                inspectQuery: true,
                inspectBody: false,
                maxBodyInspectBytes: 65536,
                customRules: [],
                status: 403,
                message: 'Blocked by WAF',
            },
        },
        cors: {
            defaultPriority: 150,
            label: 'CORS 跨域',
            config: {
                allowOrigins: ['*'],
                allowMethods: ['GET', 'POST', 'PUT', 'PATCH', 'DELETE', 'OPTIONS'],
                allowHeaders: ['*'],
                allowCredentials: false,
                maxAgeSeconds: 3600,
            },
        },
        'circuit-breaker': {
            defaultPriority: 170,
            label: '路由熔断器',
            config: {
                windowSeconds: 10,
                minRequests: 20,
                errorRateThreshold: 0.5,
                slowCallMs: 2000,
                slowCallRateThreshold: 0.8,
                openDurationSeconds: 15,
                halfOpenMaxCalls: 3,
                fallbackStatus: 503,
                fallbackBody: '{"error":"circuit_open"}',
            },
        },
        'fault-injection': {
            defaultPriority: 180,
            label: '故障注入',
            config: {
                delay: {
                    durationMillis: 200,
                    percentage: 10.0,
                },
                abort: {
                    status: 503,
                    body: 'Injected Fault',
                    percentage: 0.0,
                },
            },
        },
        'key-auth': {
            defaultPriority: 200,
            label: 'API Key 鉴权',
            config: {
                header: 'X-API-Key',
                keys: { 'demo-secret-key': 'demo-consumer' },
                consumerHeader: 'X-Consumer-Id',
                hideCredentials: true,
                status: 401,
                message: 'Unauthorized',
            },
        },
        'jwt-auth': {
            defaultPriority: 210,
            label: 'JWT 鉴权',
            config: {
                algorithm: 'HS256',
                secret: 'change-me-in-production',
                header: 'Authorization',
                prefix: 'Bearer ',
                requireExp: true,
                clockSkewSeconds: 30,
                subjectHeader: 'X-User-Id',
                hideCredentials: false,
            },
        },
        'ext-plugin-pre-req': {
            defaultPriority: 250,
            label: '外部多语言插件',
            config: {
                socket: 'tcp://127.0.0.1:19900',
                conf: [{ name: 'rust-tag', value: { setHeaders: { 'X-Ext-Tag': 'rust' } } }],
                timeoutMillis: 500,
                poolSize: 8,
                allowDegradation: false,
            },
        },
        'rate-limit': {
            defaultPriority: 300,
            label: '路由限流',
            config: {
                algorithm: 'token_bucket',
                permitsPerSecond: 100,
                burst: 200,
                key: 'route',
                status: 429,
                message: 'Too Many Requests',
            },
        },
        'grpc-transcode': {
            defaultPriority: 390,
            label: 'gRPC 透明转码',
            config: {
                service: 'demo.Greeter',
                method: 'SayHello',
                timeoutMs: 3000,
                contentType: 'application/grpc+json',
            },
        },
        'header-rewrite': {
            defaultPriority: 400,
            label: '请求头/路径改写',
            config: {
                set: { 'X-Gateway': 'rover' },
                add: {},
                remove: [],
            },
        },
        'response-rewrite': {
            defaultPriority: 450,
            label: '响应头改写',
            config: {
                set: { 'X-Powered-By': 'Rover' },
                add: {},
                remove: [],
            },
        },
        'response-compress': {
            defaultPriority: 460,
            label: '响应流式压缩',
            config: {
                level: 6,
                minLength: 1024,
                encodings: ['gzip', 'deflate'],
                contentTypes: ['application/json', 'text/*', 'application/javascript', 'application/xml'],
            },
        },
        'traffic-mirror': {
            defaultPriority: 480,
            label: '影子流量镜像',
            config: {
                host: 'http://127.0.0.1:9090',
                sampleRatio: 0.1,
                timeoutMillis: 1000,
                maxInflight: 64,
            },
        },
    };

    const BUILTIN_PLUGIN_ORDER = [
        'access-log',
        'mock-response',
        'proxy-cache',
        'ip-restriction',
        'request-validation',
        'waf',
        'cors',
        'circuit-breaker',
        'fault-injection',
        'key-auth',
        'jwt-auth',
        'ext-plugin-pre-req',
        'rate-limit',
        'grpc-transcode',
        'header-rewrite',
        'response-rewrite',
        'response-compress',
        'traffic-mirror',
    ];

    let entrySeq = 0;

    function nextEntryKey() {
        entrySeq += 1;
        return 'plg-' + entrySeq;
    }

    function deepClone(value) {
        return JSON.parse(JSON.stringify(value));
    }

    function presetConfigFor(name) {
        const key = String(name || '').trim();
        const preset = PLUGIN_PRESETS[key];
        return preset ? deepClone(preset.config) : {};
    }

    function formatConfigJson(configObj) {
        return JSON.stringify(configObj && typeof configObj === 'object' ? configObj : {}, null, 2);
    }

    function catalogPriorityOf(name, catalogList) {
        if (Array.isArray(catalogList)) {
            const found = catalogList.find(item => item && item.name === name);
            if (found && Number.isFinite(Number(found.defaultPriority))) {
                return Number(found.defaultPriority);
            }
        }
        const preset = PLUGIN_PRESETS[name];
        return preset ? preset.defaultPriority : null;
    }

    function createPluginEntry(name, rawConfig, catalogList) {
        const cleanName = String(name || '').trim();
        const source = rawConfig && typeof rawConfig === 'object' && !Array.isArray(rawConfig)
            ? rawConfig
            : {};
        const disabled = Boolean(source._disabled);
        const hasPriority = source._priority !== undefined && source._priority !== null && source._priority !== '';
        const priority = hasPriority ? String(source._priority) : '';
        const body = {};
        Object.keys(source).forEach(k => {
            if (k !== '_disabled' && k !== '_priority') {
                body[k] = source[k];
            }
        });
        return {
            key: nextEntryKey(),
            name: cleanName,
            disabled,
            priority,
            defaultPriority: catalogPriorityOf(cleanName, catalogList),
            configText: formatConfigJson(body),
            jsonError: '',
        };
    }

    function entriesFromPluginsMap(pluginsMap, catalogList) {
        if (!pluginsMap || typeof pluginsMap !== 'object' || Array.isArray(pluginsMap)) {
            return [];
        }
        const rows = Object.keys(pluginsMap).map(name =>
            createPluginEntry(name, pluginsMap[name], catalogList));
        rows.sort((a, b) => {
            const pa = effectivePriority(a);
            const pb = effectivePriority(b);
            if (pa !== pb) return pa - pb;
            return a.name.localeCompare(b.name);
        });
        return rows;
    }

    function effectivePriority(entry) {
        const custom = String(entry.priority ?? '').trim();
        if (custom !== '' && /^-?\d+$/.test(custom)) {
            return Number(custom);
        }
        return entry.defaultPriority !== null && entry.defaultPriority !== undefined
            ? Number(entry.defaultPriority)
            : 1000;
    }

    function parseEntryJson(entry) {
        const text = String((entry && entry.configText) ?? '').trim();
        if (!text) {
            if (entry) entry.jsonError = '';
            return {};
        }
        try {
            const parsed = JSON.parse(text);
            if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) {
                if (entry) entry.jsonError = '插件配置必须是 JSON 对象（{ ... }）';
                return null;
            }
            if (entry) entry.jsonError = '';
            return parsed;
        } catch (err) {
            if (entry) entry.jsonError = 'JSON 语法错误：' + err.message;
            return null;
        }
    }

    function buildPluginsMapFromEntries(entries) {
        const list = Array.isArray(entries) ? entries : [];
        const plugins = {};
        const seen = new Set();
        for (let i = 0; i < list.length; i += 1) {
            const entry = list[i];
            const name = String((entry && entry.name) || '').trim();
            if (!name) {
                return { ok: false, error: '插件名称不能为空' };
            }
            if (seen.has(name)) {
                return { ok: false, error: `插件 "${name}" 重复配置，请保留一条` };
            }
            seen.add(name);
            const parsed = parseEntryJson(entry);
            if (!parsed) {
                return { ok: false, error: `插件 "${name}" 配置非法：${entry.jsonError}` };
            }
            const merged = Object.assign({}, parsed);
            delete merged._disabled;
            delete merged._priority;
            const priorityText = String(entry.priority ?? '').trim();
            if (priorityText !== '') {
                if (!/^-?\d+$/.test(priorityText)) {
                    return { ok: false, error: `插件 "${name}" 的优先级必须为整数` };
                }
                merged._priority = Number(priorityText);
            }
            if (entry.disabled) {
                merged._disabled = true;
            }
            plugins[name] = merged;
        }
        return { ok: true, plugins };
    }

    function apiGetPlugins() {
        if (typeof RoverAdminApi.getPlugins === 'function') {
            return RoverAdminApi.getPlugins();
        }
        return RoverAdminApi.api('/api/plugins');
    }

    function apiGetPluginConfigs() {
        if (typeof RoverAdminApi.getPluginConfigs === 'function') {
            return RoverAdminApi.getPluginConfigs();
        }
        return RoverAdminApi.api('/api/plugin-configs');
    }

    function apiUpdatePluginConfigs(payload) {
        if (typeof RoverAdminApi.updatePluginConfigs === 'function') {
            return RoverAdminApi.updatePluginConfigs(payload);
        }
        return RoverAdminApi.api('/api/plugin-configs', {
            method: 'PUT',
            headers: { 'Content-Type': 'application/json' },
            body: JSON.stringify(payload),
        });
    }

    window.RoverAdminPluginHelpers = {
        PLUGIN_PRESETS,
        BUILTIN_PLUGIN_ORDER,
        presetConfigFor,
        formatConfigJson,
        createPluginEntry,
        entriesFromPluginsMap,
        effectivePriority,
        parseEntryJson,
        buildPluginsMapFromEntries,
    };

    window.RoverAdminPages.plugins = {
        data() {
            return {
                pluginCatalog: [],
                pluginConfigs: {},
                pluginRouteSummaries: [],
                pluginsLoading: false,
                pluginsRequest: 0,
                pluginsError: null,
                pluginConfigsLoading: false,
                pluginConfigsRequest: 0,
                pluginConfigsError: null,
                pluginSearch: '',
                pluginSourceFilter: 'ALL',
                pluginTemplateDrawerOpen: false,
                pluginTemplateIsNew: false,
                pluginTemplateId: '',
                pluginTemplateEntries: [],
                pluginTemplateAddSelect: '',
                pluginTemplateCustomName: '',
                pluginTemplateSaving: false,
                pluginTemplateError: null,
            };
        },

        computed: {
            pluginPresetNames() {
                return BUILTIN_PLUGIN_ORDER;
            },
            pluginCatalogOptions() {
                const map = new Map();
                (this.pluginCatalog || []).forEach(item => {
                    if (item && item.name) {
                        map.set(item.name, item);
                    }
                });
                BUILTIN_PLUGIN_ORDER.forEach(name => {
                    if (!map.has(name)) {
                        const preset = PLUGIN_PRESETS[name];
                        map.set(name, {
                            name,
                            defaultPriority: preset.defaultPriority,
                            description: preset.label,
                            source: 'BUILTIN',
                        });
                    }
                });
                return Array.from(map.values()).sort((a, b) => {
                    const pa = Number(a.defaultPriority ?? 1000);
                    const pb = Number(b.defaultPriority ?? 1000);
                    if (pa !== pb) return pa - pb;
                    return String(a.name).localeCompare(String(b.name));
                });
            },
            filteredPluginCatalog() {
                const keyword = String(this.pluginSearch || '').trim().toLowerCase();
                const sourceFilter = this.pluginSourceFilter || 'ALL';
                const mountedByName = new Map();
                (this.pluginRouteSummaries || []).forEach(route => {
                    const label = route.routeId || route.businessPrefix || '-';
                    (route.plugins || []).forEach(plg => {
                        if (!plg || !plg.name) return;
                        if (!mountedByName.has(plg.name)) mountedByName.set(plg.name, []);
                        mountedByName.get(plg.name).push({
                            routeId: route.routeId || '',
                            businessPrefix: route.businessPrefix || '',
                            label,
                            priority: plg.priority,
                        });
                    });
                });
                return (this.pluginCatalog || [])
                    .filter(item => {
                        if (!item) return false;
                        if (sourceFilter !== 'ALL' && String(item.source || '').toUpperCase() !== sourceFilter) {
                            return false;
                        }
                        if (!keyword) return true;
                        const text = (String(item.name || '') + ' ' + String(item.description || '')).toLowerCase();
                        return text.includes(keyword);
                    })
                    .map(item => {
                        const mountedRoutes = mountedByName.get(item.name) || [];
                        return Object.assign({}, item, {
                            mountedRoutes,
                            mountedCount: mountedRoutes.length,
                        });
                    });
            },
            pluginConfigIds() {
                return Object.keys(this.pluginConfigs || {}).sort();
            },
            pluginConfigRows() {
                const configs = this.pluginConfigs || {};
                const summaries = this.pluginRouteSummaries || [];
                return Object.keys(configs).sort().map(id => {
                    const bundle = configs[id] || {};
                    const pluginEntries = Object.keys(bundle).map(name => {
                        const cfg = bundle[name] || {};
                        const hasPriority = cfg._priority !== undefined && cfg._priority !== null;
                        const priority = hasPriority
                            ? Number(cfg._priority)
                            : catalogPriorityOf(name, this.pluginCatalog);
                        return {
                            name,
                            priority,
                            disabled: Boolean(cfg._disabled),
                        };
                    }).sort((a, b) => {
                        const pa = a.priority ?? 1000;
                        const pb = b.priority ?? 1000;
                        if (pa !== pb) return pa - pb;
                        return a.name.localeCompare(b.name);
                    });
                    const boundRoutes = summaries.filter(r => r && r.pluginConfigId === id);
                    return {
                        id,
                        pluginEntries,
                        boundRoutes,
                        boundCount: boundRoutes.length,
                    };
                });
            },
        },

        methods: {
            async loadPluginsPage() {
                await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
            },
            async fetchPlugins(force = false) {
                if (this.pluginsLoading && !force) return;
                const request = ++this.pluginsRequest;
                this.pluginsLoading = true;
                this.pluginsError = null;
                try {
                    const data = await apiGetPlugins();
                    if (request !== this.pluginsRequest) return;
                    this.pluginCatalog = Array.isArray(data.plugins) ? data.plugins : [];
                    if (data.pluginConfigs && typeof data.pluginConfigs === 'object') {
                        this.pluginConfigs = data.pluginConfigs;
                    }
                    this.pluginRouteSummaries = Array.isArray(data.routes) ? data.routes : [];
                } catch (e) {
                    if (request === this.pluginsRequest) this.pluginsError = e.message;
                } finally {
                    if (request === this.pluginsRequest) this.pluginsLoading = false;
                }
            },
            async fetchPluginConfigs(force = false) {
                if (this.pluginConfigsLoading && !force) return;
                const request = ++this.pluginConfigsRequest;
                this.pluginConfigsLoading = true;
                this.pluginConfigsError = null;
                try {
                    const data = await apiGetPluginConfigs();
                    if (request !== this.pluginConfigsRequest) return;
                    this.pluginConfigs = (data && data.pluginConfigs && typeof data.pluginConfigs === 'object')
                        ? data.pluginConfigs
                        : {};
                } catch (e) {
                    if (request === this.pluginConfigsRequest) this.pluginConfigsError = e.message;
                } finally {
                    if (request === this.pluginConfigsRequest) this.pluginConfigsLoading = false;
                }
            },
            pluginSourceBadgeClass(source) {
                const upper = String(source || '').toUpperCase();
                if (upper === 'BUILTIN') return 'ok';
                if (upper === 'SPI') return 'warn';
                return 'comp';
            },
            pluginPresetLabel(name) {
                const preset = PLUGIN_PRESETS[name];
                return preset ? preset.label : name;
            },
            pluginEffectivePriority(entry) {
                return effectivePriority(entry);
            },
            openPluginTemplateDrawer(templateId = null) {
                this.pluginTemplateError = null;
                this.pluginTemplateAddSelect = '';
                this.pluginTemplateCustomName = '';
                if (templateId && this.pluginConfigs && this.pluginConfigs[templateId]) {
                    this.pluginTemplateIsNew = false;
                    this.pluginTemplateId = templateId;
                    this.pluginTemplateEntries = entriesFromPluginsMap(
                        this.pluginConfigs[templateId], this.pluginCatalog);
                } else {
                    this.pluginTemplateIsNew = true;
                    this.pluginTemplateId = '';
                    this.pluginTemplateEntries = [];
                }
                this.pluginTemplateDrawerOpen = true;
            },
            closePluginTemplateDrawer() {
                this.pluginTemplateDrawerOpen = false;
                this.pluginTemplateError = null;
            },
            addPluginToTemplate(pluginName) {
                const name = String(pluginName || '').trim();
                if (!name) {
                    this.toast('error', '请选择或输入插件名称');
                    return;
                }
                if (this.pluginTemplateEntries.some(e => e.name === name)) {
                    this.toast('error', `模板中已包含插件 "${name}"`);
                    return;
                }
                this.pluginTemplateEntries.push(
                    createPluginEntry(name, presetConfigFor(name), this.pluginCatalog));
            },
            addSelectedPluginToTemplate() {
                if (!this.pluginTemplateAddSelect) return;
                this.addPluginToTemplate(this.pluginTemplateAddSelect);
                this.pluginTemplateAddSelect = '';
            },
            addCustomPluginToTemplate() {
                const name = String(this.pluginTemplateCustomName || '').trim();
                if (!name) {
                    this.toast('error', '请输入自定义插件名');
                    return;
                }
                this.addPluginToTemplate(name);
                this.pluginTemplateCustomName = '';
            },
            removePluginFromTemplate(index) {
                this.pluginTemplateEntries.splice(index, 1);
            },
            validateTemplatePluginEntry(entry) {
                parseEntryJson(entry);
            },
            formatTemplatePluginJson(entry) {
                const parsed = parseEntryJson(entry);
                if (parsed) {
                    entry.configText = formatConfigJson(parsed);
                }
            },
            resetTemplatePluginPreset(entry) {
                entry.configText = formatConfigJson(presetConfigFor(entry.name));
                entry.jsonError = '';
            },
            async savePluginTemplate() {
                const id = String(this.pluginTemplateId || '').trim();
                if (!id) {
                    this.pluginTemplateError = '模板 ID 不能为空';
                    this.toast('error', this.pluginTemplateError);
                    return;
                }
                if (this.pluginTemplateIsNew && this.pluginConfigs && this.pluginConfigs[id]) {
                    this.pluginTemplateError = `模板 "${id}" 已存在，请更换 ID 或直接编辑已有模板`;
                    this.toast('error', this.pluginTemplateError);
                    return;
                }
                const built = buildPluginsMapFromEntries(this.pluginTemplateEntries);
                if (!built.ok) {
                    this.pluginTemplateError = built.error;
                    this.toast('error', built.error);
                    return;
                }
                const nextConfigs = deepClone(this.pluginConfigs || {});
                nextConfigs[id] = built.plugins;
                this.pluginTemplateSaving = true;
                this.pluginTemplateError = null;
                try {
                    const result = await apiUpdatePluginConfigs({ pluginConfigs: nextConfigs });
                    if (result && result.pluginConfigs) {
                        this.pluginConfigs = result.pluginConfigs;
                    }
                    this.toast('success', (result && result.message) || `模板 ${id} 已热生效`);
                    this.closePluginTemplateDrawer();
                    await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
                } catch (e) {
                    this.pluginTemplateError = e.message;
                    this.toast('error', e.message);
                } finally {
                    this.pluginTemplateSaving = false;
                }
            },
            async deletePluginTemplate(templateId) {
                const bound = (this.pluginRouteSummaries || []).filter(r => r && r.pluginConfigId === templateId);
                const warning = bound.length
                    ? `\n注意：当前有 ${bound.length} 条路由引用了该模板，直接删除可能被网关拒绝。`
                    : '';
                if (!confirm(`确定删除插件模板 "${templateId}" 吗？${warning}`)) return;
                const nextConfigs = deepClone(this.pluginConfigs || {});
                delete nextConfigs[templateId];
                try {
                    const result = await apiUpdatePluginConfigs({ pluginConfigs: nextConfigs });
                    if (result && result.pluginConfigs) {
                        this.pluginConfigs = result.pluginConfigs;
                    }
                    this.toast('success', (result && result.message) || `模板 ${templateId} 已删除并热生效`);
                    await Promise.all([this.fetchPlugins(true), this.fetchPluginConfigs(true)]);
                } catch (e) {
                    this.toast('error', e.message);
                }
            },
            jumpToRoutesFromPlugins(routeQuery) {
                if (routeQuery !== undefined && routeQuery !== null && typeof routeQuery !== 'object') {
                    this.routeSearch = String(routeQuery);
                }
                if (typeof this.switchPage === 'function') {
                    this.switchPage('routes');
                }
            },
        },
    };
})();
