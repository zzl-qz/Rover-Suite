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
    const { state, helpers } = loadPages();
    const expectedPriorities = {
        'access-log': 10,
        'mock-response': 50,
        'proxy-cache': 80,
        'ip-restriction': 100,
        'request-validation': 115,
        waf: 120,
        cors: 150,
        'circuit-breaker': 170,
        'fault-injection': 180,
        'key-auth': 200,
        'jwt-auth': 210,
        'ext-plugin-pre-req': 250,
        'rate-limit': 300,
        'grpc-transcode': 390,
        'header-rewrite': 400,
        'response-rewrite': 450,
        'response-compress': 460,
        'traffic-mirror': 480,
    };
    const expected = Object.keys(expectedPriorities);
    assert.equal(expected.length, 18);
    assert.deepEqual(Array.from(helpers.BUILTIN_PLUGIN_ORDER), expected);
    assert.deepEqual(Object.keys(helpers.PLUGIN_PRESETS).sort(), expected.slice().sort());

    for (const name of expected) {
        const meta = helpers.presetMetaFor(name);
        assert.ok(meta, `preset metadata missing for ${name}`);
        assert.equal(meta.defaultPriority, expectedPriorities[name], `priority mismatch for ${name}`);
        assert.ok(helpers.PLUGIN_CATEGORIES[meta.category], `invalid category ${meta.category} for ${name}`);
        assert.ok(meta.label && meta.label.trim().length > 0, `label missing for ${name}`);
        assert.ok(meta.description && meta.description.trim().length > 0, `Chinese description missing for ${name}`);
        assert.ok(meta.descriptionEn && meta.descriptionEn.trim().length > 0, `English description missing for ${name}`);
        assert.ok(meta.hint && meta.hint.trim().length > 0, `field hint missing for ${name}`);
        const cfg = helpers.presetConfigFor(name);
        assert.equal(typeof cfg, 'object');
        assert.equal(Array.isArray(cfg), false);
        assert.ok(Object.keys(cfg).length > 0, `preset for ${name} should not be empty`);
    }
    assert.deepEqual(JSON.parse(JSON.stringify(helpers.presetConfigFor('custom-unknown'))), {});

    // Even before Gateway responds, fallback catalog options expose all 18 plugins ordered by priority
    assert.equal(state.pluginCatalogOptions.length, 18);
    assert.deepEqual(Array.from(state.pluginCatalogOptions, o => o.name), expected);
});

test('6 new built-in plugins have accurate presets and response-compress strictly supports gzip/deflate only', () => {
    const { helpers } = loadPages();

    const accessLog = helpers.presetConfigFor('access-log');
    assert.equal(accessLog.sink, 'stdout');
    assert.equal(accessLog.alwaysLogErrors, true);
    const accessExamples = Array.from(helpers.presetExamplesFor('access-log'), e => e.id);
    assert.deepEqual(accessExamples, ['stdout', 'file', 'http-otlp']);

    const compressMeta = helpers.presetMetaFor('response-compress');
    const compressCfg = helpers.presetConfigFor('response-compress');
    assert.deepEqual(Array.from(compressCfg.encodings), ['gzip', 'deflate']);
    const compressText = [
        compressMeta.label,
        compressMeta.description,
        compressMeta.descriptionEn,
        compressMeta.hint,
        JSON.stringify(compressCfg),
    ].join(' ');
    assert.match(compressText, /gzip/i);
    assert.match(compressText, /deflate/i);
    assert.doesNotMatch(compressText, /\bbr\b|brotli|zstd/i);

    const cacheCfg = helpers.presetConfigFor('proxy-cache');
    assert.equal(cacheCfg.store, 'memory');
    const cacheRedis = helpers.presetConfigFor('proxy-cache', 'redis');
    assert.equal(cacheRedis.store, 'redis');
    assert.equal(cacheRedis.redisHost, '127.0.0.1');
    assert.equal(cacheRedis.redisPort, 6379);

    const reqValCfg = helpers.presetConfigFor('request-validation');
    assert.ok(Array.isArray(reqValCfg.requiredHeaders));
    assert.equal(reqValCfg.bodySchema.type, 'object');

    const breakerCfg = helpers.presetConfigFor('circuit-breaker');
    assert.equal(breakerCfg.windowSeconds, 10);
    assert.equal(breakerCfg.minRequests, 20);
    assert.equal(breakerCfg.fallbackStatus, 503);

    const grpcCfg = helpers.presetConfigFor('grpc-transcode');
    assert.ok(grpcCfg.service);
    assert.ok(grpcCfg.method);
    assert.ok(grpcCfg.contentType.startsWith('application/grpc'));
});

test('upgraded jwt-auth, rate-limit, and waf presets expose scenario examples and apply cleanly in drawers', () => {
    const { state, helpers } = loadPages();

    // jwt-auth: HS256 secret, RS256 publicKey, RS256/ES256 jwksUri, OIDC oidcIssuer (mutually exclusive key sources)
    const jwtExamples = helpers.presetExamplesFor('jwt-auth');
    assert.equal(jwtExamples.length, 4);
    const keySources = ['secret', 'publicKey', 'jwks', 'jwksUri', 'oidcIssuer'];
    for (const ex of jwtExamples) {
        const present = keySources.filter(k => ex.config[k] !== undefined);
        assert.equal(present.length, 1, `jwt-auth example ${ex.id} must specify exactly one key source`);
    }
    const rsPub = helpers.presetConfigFor('jwt-auth', 'rs256-public-key');
    assert.equal(rsPub.algorithm, 'RS256');
    assert.match(rsPub.publicKey, /BEGIN PUBLIC KEY/);
    const jwksCfg = helpers.presetConfigFor('jwt-auth', 'es256-jwks-uri');
    assert.deepEqual(Array.from(jwksCfg.algorithms), ['RS256', 'ES256']);
    assert.match(jwksCfg.jwksUri, /jwks\.json$/);
    const oidcCfg = helpers.presetConfigFor('jwt-auth', 'oidc-discovery');
    assert.deepEqual(Array.from(oidcCfg.algorithms), ['RS256', 'ES256']);
    assert.ok(oidcCfg.oidcIssuer);

    // rate-limit & proxy-cache: shared Lettuce client supports standalone, TLS rediss://, Sentinel, and Cluster
    const rlDefault = helpers.presetConfigFor('rate-limit');
    assert.equal(rlDefault.policy, 'local');
    const rlRedis = helpers.presetConfigFor('rate-limit', 'redis-distributed');
    assert.equal(rlRedis.policy, 'redis');
    assert.equal(rlRedis.redisHost, '127.0.0.1');
    assert.equal(rlRedis.redisPort, 6379);
    assert.equal(rlRedis.fallbackToLocal, true);
    const rlHint = helpers.presetMetaFor('rate-limit').hint;
    assert.match(rlHint, /Lettuce/);
    assert.match(rlHint, /单机/);
    assert.match(rlHint, /TLS/);
    assert.match(rlHint, /rediss:\/\//);
    assert.match(rlHint, /Sentinel/);
    assert.match(rlHint, /Cluster/);
    assert.doesNotMatch(rlHint, /仅支持单机明文|不支持\s*TLS/);
    const cacheHint = helpers.presetMetaFor('proxy-cache').hint;
    assert.match(cacheHint, /Lettuce/);
    assert.match(cacheHint, /单机/);
    assert.match(cacheHint, /TLS/);
    assert.match(cacheHint, /rediss:\/\//);
    assert.match(cacheHint, /Sentinel/);
    assert.match(cacheHint, /Cluster/);
    assert.doesNotMatch(cacheHint, /仅支持单机明文|不支持\s*TLS/);

    // waf: inspectBody, maxBodyInspectBytes, customRules
    const wafBody = helpers.presetConfigFor('waf', 'body-and-custom-rules');
    assert.equal(wafBody.inspectBody, true);
    assert.equal(wafBody.maxBodyInspectBytes, 65536);
    assert.equal(wafBody.customRules.length, 1);
    assert.ok(wafBody.customRules[0].id);
    assert.ok(wafBody.customRules[0].category);
    assert.ok(wafBody.customRules[0].pattern);

    // Applying examples in both route drawer and template drawer updates JSON and clears error
    state.addPluginToRoute('jwt-auth');
    state.routePluginEntries[0].jsonError = 'old error';
    state.applyRoutePluginExample(state.routePluginEntries[0], 'es256-jwks-uri');
    assert.equal(state.routePluginEntries[0].jsonError, '');
    assert.equal(JSON.parse(state.routePluginEntries[0].configText).jwksUri, jwksCfg.jwksUri);

    state.addPluginToTemplate('rate-limit');
    state.pluginTemplateEntries[0].jsonError = 'old error';
    state.applyTemplatePluginExample(state.pluginTemplateEntries[0], 'redis-distributed');
    assert.equal(state.pluginTemplateEntries[0].jsonError, '');
    assert.equal(JSON.parse(state.pluginTemplateEntries[0].configText).policy, 'redis');
});

test('plugin center category filter and bilingual search work across all 18 built-in plugins', () => {
    const { state, helpers } = loadPages();
    state.pluginCatalog = helpers.BUILTIN_PLUGIN_ORDER.map(name => ({
        name,
        defaultPriority: helpers.PLUGIN_PRESETS[name].defaultPriority,
        description: helpers.PLUGIN_PRESETS[name].description,
        source: 'BUILTIN',
    }));

    assert.equal(state.filteredPluginCatalog.length, 18);
    state.pluginCategoryFilter = 'observability';
    assert.deepEqual(Array.from(state.filteredPluginCatalog, p => p.name), ['access-log']);

    state.pluginCategoryFilter = 'transform';
    assert.deepEqual(
        Array.from(state.filteredPluginCatalog, p => p.name),
        ['mock-response', 'grpc-transcode', 'header-rewrite', 'response-rewrite', 'response-compress']
    );

    state.pluginCategoryFilter = 'ALL';
    state.pluginSearch = 'transcoding';
    assert.deepEqual(Array.from(state.filteredPluginCatalog, p => p.name), ['grpc-transcode']);

    state.pluginSearch = 'Aho-Corasick';
    assert.deepEqual(Array.from(state.filteredPluginCatalog, p => p.name), ['waf']);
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
