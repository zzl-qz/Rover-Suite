// Run: node --test rover-admin/src/test/js/admin-list-pages.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

function page(name, api) {
    const file = join(__dirname, '../../main/resources/static/js/pages/' + name + '.js');
    const context = { window: {}, RoverAdminApi: { api }, URLSearchParams };
    vm.runInNewContext(readFileSync(file, 'utf8'), context);
    const definition = context.window.RoverAdminPages[name];
    const state = definition.data();
    for (const [key, method] of Object.entries(definition.methods)) state[key] = method.bind(state);
    for (const [key, get] of Object.entries(definition.computed || {})) {
        Object.defineProperty(state, key, { get: get.bind(state) });
    }
    return state;
}

function deferred() {
    let resolve;
    let reject;
    const promise = new Promise((done, fail) => { resolve = done; reject = fail; });
    return { promise, resolve, reject };
}

test('trace query ignores late results and retains the last successful rows on failure', async () => {
    const old = deferred();
    const current = deferred();
    const calls = [];
    let fail = false;
    const state = page('traces', url => {
        calls.push(url);
        if (fail) return Promise.reject(new Error('offline'));
        return calls.length === 1 ? old.promise : current.promise;
    });
    state.traceFilter.traceId = 'old';
    const oldRequest = state.fetchTraces();
    state.traceFilter.traceId = 'current';
    const currentRequest = state.fetchTraces(true);
    current.resolve({ traces: [{ traceId: 'current' }] });
    await currentRequest;
    old.resolve({ traces: [{ traceId: 'old' }] });
    await oldRequest;
    assert.deepEqual(calls, ['/api/traces?traceId=old', '/api/traces?traceId=current']);
    assert.equal(state.traces[0].traceId, 'current');
    fail = true;
    await state.fetchTraces();
    assert.equal(state.traces[0].traceId, 'current');
    assert.equal(state.tracesError, 'offline');
    assert.equal(state.tracesLoading, false);
});

test('event and instance polls do not overlap and keep their last successful data on failure', async () => {
    for (const [name, initial, response] of [
        ['events', 'events', [{ type: 'REGISTER', serviceName: 'orders' }]],
        ['instances', 'instances', [{ instanceId: 'node-1' }]],
    ]) {
        const pending = deferred();
        let calls = 0;
        let fail = false;
        const state = page(name, () => {
            calls++;
            if (fail) return Promise.reject(new Error('offline'));
            return pending.promise;
        });
        const load = name === 'events' ? 'fetchEvents' : 'fetchInstances';
        const first = state[load]();
        const duplicate = state[load]();
        assert.equal(calls, 1);
        await duplicate;
        pending.resolve(response);
        await first;
        assert.equal(state[initial].length, 1);
        fail = true;
        await state[load]();
        assert.equal(state[initial].length, 1);
        assert.equal(state[name === 'events' ? 'eventsError' : 'instancesError'], 'offline');
    }
});

test('config refresh keeps dirty values and ignores an older concurrent snapshot', async () => {
    const old = deferred();
    const current = deferred();
    let calls = 0;
    const state = page('configs', () => (++calls === 1 ? old.promise : current.promise));
    state.configs = [{ component: 'gateway', key: 'timeout', value: '300', _saved: '300' }];
    state.configs[0].value = '450';

    const oldRequest = state.fetchConfigs();
    const currentRequest = state.fetchConfigs();
    current.resolve([{ component: 'gateway', key: 'timeout', value: '600' }]);
    await currentRequest;
    old.resolve([{ component: 'gateway', key: 'timeout', value: '300' }]);
    await oldRequest;

    assert.equal(state.configs[0].value, '450');
    assert.equal(state.configs[0]._saved, '600');
});

test('instances page generates exact multi-language SDK snippets and filters instances', () => {
    const state = page('instances', () => Promise.resolve([]));
    state.nameserverData = { managePort: 9889, clientApiEnabled: true, tokenConfigured: true };
    state.instances = [
        { serviceName: 'billing-service', instanceId: 'b-1', host: '10.0.1.1', port: 9001, group: 'v1', healthy: true },
        { serviceName: 'order-service', instanceId: 'o-2', host: '10.0.1.2', port: 9002, group: 'v2', healthy: false },
    ];
    assert.equal(state.sdkBaseUrl, 'http://127.0.0.1:9889');
    assert.equal(state.nameserverClientApiEnabled, true);
    assert.equal(state.nameserverTokenConfigured, true);

    for (const [lang, expected] of [
        ['curl', 'Authorization: Bearer <ROVER_TOKEN>'],
        ['python', 'client.register("billing-service", "127.0.0.1", 9001, group="v1", auto_heartbeat=True)'],
        ['node', "new RoverNameserverClient('http://127.0.0.1:9889', { token: '<ROVER_TOKEN>' })"],
        ['go', 'client.StartHeartbeat(ctx, "billing-service"'],
    ]) {
        state.sdkLang = lang;
        assert.ok(state.sdkSnippet.includes(expected), `${lang} snippet should contain ${expected}`);
    }

    state.instanceUnhealthyOnly = true;
    assert.equal(state.filteredInstances.length, 1);
    assert.equal(state.filteredInstances[0].instanceId, 'o-2');
    state.instanceUnhealthyOnly = false;
    state.instanceSearch = '10.0.1.1';
    assert.equal(state.filteredInstances.length, 1);
    assert.equal(state.filteredInstances[0].instanceId, 'b-1');
});

test('routes page preserves and edits Radix Tree hosts, methods, priority, and conditions', () => {
    const file = join(__dirname, '../../main/resources/static/js/pages/routes.js');
    const context = { window: {}, RoverAdminApi: { api: () => Promise.resolve({}) }, URLSearchParams };
    vm.runInNewContext(readFileSync(file, 'utf8'), context);
    const def = context.window.RoverAdminPages.routes;
    const state = { ...def.data(), dynamicDiscovery: true, toast: () => {} };
    for (const [k, m] of Object.entries(def.methods)) state[k] = m.bind(state);
    for (const [k, g] of Object.entries(def.computed || {})) Object.defineProperty(state, k, { get: g.bind(state) });

    const original = {
        id: 'orders-api',
        businessPrefix: '/api/orders',
        hosts: ['api.rover.local', '*.internal'],
        methods: ['GET', 'POST'],
        priority: 150,
        conditions: [{ source: 'header', name: 'X-Tenant', operator: 'eq', value: 'vip' }],
        targets: [{ serviceName: 'order-service', group: 'v1', weight: 100 }],
    };
    state.routes = [original];
    state.openRouteDrawer(original);
    state.toggleRouteMethod('PUT');
    const payload = state.buildRoutePayload();
    assert.deepEqual(Array.from(payload.hosts), ['api.rover.local', '*.internal']);
    assert.deepEqual(Array.from(payload.methods), ['GET', 'POST', 'PUT']);
    assert.equal(payload.priority, 150);
    assert.equal(payload.conditions.length, 1);
    assert.equal(payload.conditions[0].name, 'X-Tenant');

    state.routeSearch = 'api.rover.local';
    assert.equal(state.filteredRoutes.length, 1);
    state.routeSearch = 'no-such-route';
    assert.equal(state.filteredRoutes.length, 0);
});

test('shared page groups navigation, computes security warnings, and toggles live pause', () => {
    const file = join(__dirname, '../../main/resources/static/js/pages/shared.js');
    const context = {
        window: {},
        RoverAdminIcons: { ICONS: new Proxy({}, { get: () => '<svg/>' }) },
        RoverAdminFormatters: {},
        RoverAdminApi: { api: () => Promise.resolve({}) },
    };
    vm.runInNewContext(readFileSync(file, 'utf8'), context);
    const definition = context.window.RoverAdminPages.shared;
    const state = definition.data();
    state.refreshAll = () => Promise.resolve();
    state.disposeCharts = () => {};
    state.$nextTick = fn => fn();
    state.initCharts = () => {};
    state.fetchLive = () => {};
    state.instances = [];
    for (const [key, method] of Object.entries(definition.methods)) {
        if (key !== 'refreshAll') state[key] = method.bind(state);
    }
    for (const [key, get] of Object.entries(definition.computed || {})) {
        Object.defineProperty(state, key, { get: get.bind(state) });
    }

    assert.equal(state.page, 'dashboard');
    assert.deepEqual(Array.from(state.navGroups, g => g.name), ['观测与诊断', '流量与治理', '系统管理']);
    assert.equal(state.navGroups.reduce((n, g) => n + g.items.length, 0), state.nav.length);
    const navIds = Array.from(state.nav, item => item.id);
    assert.deepEqual(navIds, ['dashboard', 'metrics', 'traces', 'events', 'routes', 'plugins', 'instances', 'configs']);
    state.toggleMobileNav();
    assert.equal(state.mobileNavOpen, true);
    state.switchPage('routes');
    assert.equal(state.page, 'routes');
    assert.equal(state.mobileNavOpen, false);

    state.toggleLivePause();
    assert.equal(state.livePaused, true);
    state.auth = { authenticated: true, usingDefaultPassword: true, writesStopped: false };
    state.status = {
        gateway: { reachable: true, data: { adminTokenConfigured: false } },
        nameserver: { reachable: true, data: { adminTokenConfigured: true, clientApiEnabled: true, tokenConfigured: false } },
    };
    const warnIds = Array.from(state.securityWarnings, w => w.id);
    assert.ok(warnIds.includes('default-password'));
    assert.ok(warnIds.includes('gw-admin-token'));
    assert.ok(warnIds.includes('ns-client-token'));
});

test('formatters fmtCompactTime formats today as HH:mm and older dates as MM-DD HH:mm', () => {
    const file = join(__dirname, '../../main/resources/static/js/formatters.js');
    const context = { window: {} };
    vm.runInNewContext(readFileSync(file, 'utf8'), context);
    const { fmtCompactTime } = context.window.RoverAdminFormatters;
    assert.equal(fmtCompactTime(0), '-');
    const now = new Date();
    const todaySample = new Date(now.getFullYear(), now.getMonth(), now.getDate(), 9, 5, 12).getTime();
    assert.equal(fmtCompactTime(todaySample), '09:05');
    const olderSample = new Date(now.getFullYear(), now.getMonth(), now.getDate() - 2, 14, 30, 0);
    const pad = n => String(n).padStart(2, '0');
    const expectedOlder = `${pad(olderSample.getMonth() + 1)}-${pad(olderSample.getDate())} 14:30`;
    assert.equal(fmtCompactTime(olderSample.getTime()), expectedOlder);
});

test('events sorts newest-first defensively and configs filters by keyword', async () => {
    const eventsState = page('events', async () => [
        { timestampMillis: 1000, type: 'REGISTER', serviceName: 'old-svc' },
        { timestampMillis: 3000, type: 'PUSH', serviceName: 'new-svc' },
        { timestampMillis: 2000, type: 'UNREGISTER', serviceName: 'mid-svc' },
    ]);
    await eventsState.fetchEvents();
    assert.deepEqual(Array.from(eventsState.events, e => e.serviceName), ['new-svc', 'mid-svc', 'old-svc']);

    const cfgState = page('configs', async () => []);
    cfgState.configs = [
        { component: 'gateway', key: 'gateway.trace.sampleRate', description: '采样率', value: '0', _saved: '0' },
        { component: 'nameserver', key: 'ns.heartbeat.timeout', description: '心跳超时', value: '5000', _saved: '5000' },
    ];
    cfgState.configSearch = 'samplerate';
    assert.equal(cfgState.configGroups[0].items.length, 1);
    assert.equal(cfgState.configGroups[1].items.length, 0);
});

test('control-plane index.html scripts and app.js boot cleanly with dashboard landing page', () => {
    const staticDir = join(__dirname, '../../main/resources/static');
    const html = readFileSync(join(staticDir, 'index.html'), 'utf8');
    const scriptSrcs = [...html.matchAll(/<script\s+src="([^"]+)"><\/script>/g)].map(m => m[1]);
    const appScripts = scriptSrcs.filter(src => src.startsWith('/js/'));
    assert.ok(appScripts.length >= 10, 'expected control-plane scripts in index.html');

    let mountedSelector = null;
    let capturedOptions = null;
    const context = {
        window: {},
        document: { cookie: '', hidden: false, addEventListener() {}, removeEventListener() {} },
        URLSearchParams,
        Vue: {
            createApp(options) {
                capturedOptions = options;
                return { mount(selector) { mountedSelector = selector; } };
            },
        },
        echarts: { init() { return { setOption() {}, resize() {}, dispose() {} }; } },
    };
    context.window = context;

    for (const src of appScripts) {
        const scriptPath = join(staticDir, src.replace(/^\//, ''));
        vm.runInNewContext(readFileSync(scriptPath, 'utf8'), context, { filename: src });
    }

    assert.equal(mountedSelector, '#app');
    assert.ok(capturedOptions && typeof capturedOptions.data === 'function');
    const data = capturedOptions.data();
    assert.equal(data.page, 'dashboard');
    for (const item of data.nav) {
        assert.ok(
            html.includes(`v-if="page === '${item.id}'"`),
            `index.html should render section for nav page ${item.id}`,
        );
    }
});
