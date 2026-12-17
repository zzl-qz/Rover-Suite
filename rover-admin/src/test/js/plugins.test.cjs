// Run: node --test rover-admin/src/test/js/plugins.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

function loadPages(apiOverrides = {}, globals = {}) {
    const baseApi = {
        api: async () => ({}),
        getPlugins: async () => ({ plugins: [], pluginConfigs: {}, routes: [] }),
        updateRoutePlugins: async () => ({ status: 'APPLIED', revision: 2, routes: [] }),
        getPluginConfigs: async () => ({ pluginConfigs: {} }),
        updatePluginConfigs: async () => ({ status: 'APPLIED', pluginConfigs: {} }),
    };
    const api = Object.assign({}, baseApi, apiOverrides);
    const context = {
        window: {},
        URLSearchParams,
        confirm: () => true,
        ...globals,
        RoverAdminApi: api,
    };
    const staticDir = join(__dirname, '../../main/resources/static/js/pages');
    vm.runInNewContext(readFileSync(join(staticDir, 'plugins.js'), 'utf8'), context);
    vm.runInNewContext(readFileSync(join(staticDir, 'routes.js'), 'utf8'), context);

    const pluginsDef = context.window.RoverAdminPages.plugins;
    const routesDef = context.window.RoverAdminPages.routes;
    const state = Object.assign(
        {},
        pluginsDef.data(),
        routesDef.data(),
        {
            auth: { authenticated: true, permissions: ['MANAGE_SYSTEM'], writesStopped: false },
            discoveryType: 'NAMESERVER',
            toasts: [],
        }
    );
    const allMethods = Object.assign({}, pluginsDef.methods, routesDef.methods);
    for (const [key, method] of Object.entries(allMethods)) {
        state[key] = method.bind(state);
    }
    const allComputed = Object.assign({}, pluginsDef.computed, routesDef.computed);
    for (const [key, getter] of Object.entries(allComputed)) {
        Object.defineProperty(state, key, { get: getter.bind(state) });
    }
    state.toast = (type, message) => {
        state.lastToast = { type, message };
        state.toasts.push({ type, message });
    };
    return { state, helpers: context.window.RoverAdminPluginHelpers };
}

test('provides valid ready-to-edit presets for all 18 built-in plugins', () => {
    const { helpers } = loadPages();
    const expected = [
        'access-log', 'mock-response', 'proxy-cache', 'ip-restriction', 'request-validation',
        'waf', 'cors', 'circuit-breaker', 'fault-injection',
        'key-auth', 'jwt-auth', 'ext-plugin-pre-req', 'rate-limit', 'grpc-transcode',
        'header-rewrite', 'response-rewrite', 'response-compress', 'traffic-mirror',
    ];
    assert.deepEqual(Array.from(helpers.BUILTIN_PLUGIN_ORDER).sort(), expected.slice().sort());
    for (const name of expected) {
        const cfg = helpers.presetConfigFor(name);
        assert.equal(typeof cfg, 'object');
        assert.equal(Array.isArray(cfg), false);
        assert.ok(Object.keys(cfg).length > 0, `preset for ${name} should not be empty`);
    }
    assert.deepEqual(JSON.parse(JSON.stringify(helpers.presetConfigFor('custom-unknown'))), {});
});

test('entries round-trip _disabled, _priority and reject invalid JSON client-side', () => {
    const { helpers } = loadPages();
    const entries = helpers.entriesFromPluginsMap({
        'rate-limit': { _priority: 120, _disabled: true, permitsPerSecond: 50, burst: 100 },
        cors: { allowOrigins: ['*'] },
    }, [
        { name: 'rate-limit', defaultPriority: 300 },
        { name: 'cors', defaultPriority: 150 },
    ]);
    assert.equal(entries[0].name, 'rate-limit');
    assert.equal(entries[0].disabled, true);
    assert.equal(entries[0].priority, '120');

    const built = helpers.buildPluginsMapFromEntries(entries);
    assert.equal(built.ok, true);
    assert.equal(built.plugins['rate-limit']._disabled, true);
    assert.equal(built.plugins['rate-limit']._priority, 120);
    assert.equal(built.plugins['rate-limit'].permitsPerSecond, 50);

    entries[0].configText = '{ broken json';
    const invalid = helpers.buildPluginsMapFromEntries(entries);
    assert.equal(invalid.ok, false);
    assert.match(entries[0].jsonError, /JSON 语法错误/);

    entries[0].configText = '["not-an-object"]';
    const arrayErr = helpers.buildPluginsMapFromEntries(entries);
    assert.equal(arrayErr.ok, false);
    assert.match(entries[0].jsonError, /JSON 对象/);
});

test('route plugin drawer submits PUT /api/routes/plugins and handles 409 conflict refresh', async () => {
    const calls = [];
    let shouldConflict = false;
    const { state } = loadPages({
        api: async (url) => {
            calls.push({ url });
            if (url === '/api/routes') return { revision: 7, routes: [{ id: 'orders', businessPrefix: '/api/orders' }] };
            return {};
        },
        getPlugins: async () => {
            calls.push({ url: '/api/plugins' });
            return {
                plugins: [{ name: 'cors', defaultPriority: 150, description: 'CORS', source: 'BUILTIN' }],
                pluginConfigs: { 'public-api': { cors: { allowOrigins: ['*'] } } },
                routes: [{ routeId: 'orders', businessPrefix: '/api/orders', pluginConfigId: 'public-api', plugins: [{ name: 'cors', priority: 150 }] }],
            };
        },
        updateRoutePlugins: async (payload) => {
            calls.push({ url: '/api/routes/plugins', method: 'PUT', payload });
            if (shouldConflict) {
                const err = new Error('版本冲突：期望 3，当前 7');
                err.status = 409;
                throw err;
            }
            return { status: 'APPLIED', revision: 4, message: '路由插件已更新', routes: [{ id: 'orders', businessPrefix: '/api/orders' }] };
        },
    });

    state.routesRevision = 3;
    const route = { id: 'orders', businessPrefix: '/api/orders', pluginConfigId: 'public-api', plugins: {} };
    await state.openRoutePluginDrawer(route);
    state.addPluginToRoute('rate-limit');
    assert.equal(state.routePluginEntries.length, 1);
    state.routePluginEntries[0].disabled = true;

    await state.saveRoutePlugins();
    const putCall = calls.find(c => c.url === '/api/routes/plugins');
    assert.ok(putCall);
    assert.equal(putCall.payload.routeId, 'orders');
    assert.equal(putCall.payload.revision, 3);
    assert.equal(putCall.payload.pluginConfigId, 'public-api');
    assert.equal(putCall.payload.plugins['rate-limit']._disabled, true);
    assert.ok(putCall.payload.operationId);
    assert.equal(state.routePluginDrawerOpen, false);

    // 409 conflict refreshes revision to latest
    shouldConflict = true;
    state.routesRevision = 3;
    await state.openRoutePluginDrawer(route);
    await state.saveRoutePlugins();
    assert.match(state.routePluginError, /版本冲突/);
    assert.equal(state.routesRevision, 7);
});

test('regular route editing preserves existing pluginConfigId and plugins', () => {
    const { state } = loadPages();
    state.discoveryType = 'STATIC';
    state.openRouteDrawer({
        id: 'orders',
        businessPrefix: '/api/orders',
        targetUrl: 'http://127.0.0.1:8081',
        pluginConfigId: 'public-api',
        plugins: { cors: { allowOrigins: ['*'] } },
    });
    const payload = state.buildRoutePayload();
    assert.equal(payload.pluginConfigId, 'public-api');
    assert.deepEqual(JSON.parse(JSON.stringify(payload.plugins)), { cors: { allowOrigins: ['*'] } });
});

test('plugin center filters catalog and saves/deletes pluginConfigs templates', async () => {
    const putPayloads = [];
    const { state } = loadPages({
        getPlugins: async () => ({
            plugins: [
                { name: 'cors', defaultPriority: 150, description: 'CORS 跨域', source: 'BUILTIN' },
                { name: 'custom-sign', defaultPriority: 220, description: '签名校验', source: 'SPI' },
            ],
            pluginConfigs: {
                'public-api': { cors: { allowOrigins: ['*'] } },
            },
            routes: [
                { routeId: 'orders', businessPrefix: '/api/orders', pluginConfigId: 'public-api', plugins: [{ name: 'cors', priority: 150 }] },
            ],
        }),
        getPluginConfigs: async () => ({
            pluginConfigs: {
                'public-api': { cors: { allowOrigins: ['*'] } },
            },
        }),
        updatePluginConfigs: async (payload) => {
            putPayloads.push(payload);
            return { status: 'APPLIED', message: '插件组合模板已热更新', pluginConfigs: payload.pluginConfigs };
        },
    });

    await state.loadPluginsPage();
    assert.equal(state.filteredPluginCatalog.length, 2);
    assert.equal(state.filteredPluginCatalog[0].mountedCount, 1);

    state.pluginSourceFilter = 'SPI';
    assert.equal(state.filteredPluginCatalog.length, 1);
    assert.equal(state.filteredPluginCatalog[0].name, 'custom-sign');

    state.openPluginTemplateDrawer(null);
    state.pluginTemplateId = 'secure-api';
    state.addPluginToTemplate('key-auth');
    await state.savePluginTemplate();
    assert.equal(putPayloads.length, 1);
    assert.ok(putPayloads[0].pluginConfigs['public-api']);
    assert.ok(putPayloads[0].pluginConfigs['secure-api']['key-auth']);

    await state.deletePluginTemplate('public-api');
    assert.equal(putPayloads.length, 2);
    assert.equal(putPayloads[1].pluginConfigs['public-api'], undefined);
});

test('routeActivePlugins does not collide when multiple routes share businessPrefix with distinct ids', () => {
    const { state, helpers } = loadPages();
    state.pluginRouteSummaries = [
        { routeId: 'orders-get', businessPrefix: '/api/orders', plugins: [{ name: 'cors', priority: 150 }] },
    ];
    const routeA = { id: 'orders-get', businessPrefix: '/api/orders' };
    const routeB = { id: 'orders-post', businessPrefix: '/api/orders' };
    const unnamedRoute = { id: '', businessPrefix: '/api/orders' };

    assert.equal(state.routeActivePlugins(routeA).length, 1);
    assert.equal(state.routeActivePlugins(routeA)[0].name, 'cors');
    assert.equal(state.routeActivePlugins(routeB).length, 0);
    assert.equal(state.routeActivePlugins(unnamedRoute).length, 0);

    const extPreset = helpers.presetConfigFor('ext-plugin-pre-req');
    assert.deepEqual(JSON.parse(JSON.stringify(extPreset.conf[0].value)), { setHeaders: { 'X-Ext-Tag': 'rust' } });
});
