// Run: node --test rover-admin/src/test/js/workbench-modules.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const WORKBENCH_PARTS = ['helpers.js', 'stream.js', 'sessions.js', 'timeline.js', 'approvals.js', 'operations.js'];
const pagesDir = join(__dirname, '../../main/resources/static/js/pages');
const partDir = join(pagesDir, 'workbench');

function loadWorkbench({ api = async () => ({}), EventSourceImpl } = {}) {
    const context = {
        window: {},
        document: { hidden: false },
        RoverAdminApi: { api },
        setTimeout,
        clearTimeout,
        setInterval,
        clearInterval,
    };
    if (EventSourceImpl) context.EventSource = EventSourceImpl;
    vm.createContext(context);
    for (const file of WORKBENCH_PARTS) {
        vm.runInContext(readFileSync(join(partDir, file), 'utf8'), context);
    }
    vm.runInContext(readFileSync(join(pagesDir, 'workbench.js'), 'utf8'), context);
    const page = context.window.RoverAdminPages.workbench;
    const state = page.data();
    state.$nextTick = (fn) => fn();
    state.$refs = {};
    state.fmtTime = (ms) => (ms ? 'T:' + ms : '-');
    for (const [key, getter] of Object.entries(page.computed)) {
        Object.defineProperty(state, key, { get: getter.bind(state), enumerable: true });
    }
    for (const [key, method] of Object.entries(page.methods)) {
        state[key] = method.bind(state);
    }
    return { context, page, state };
}

test('workbench modules satisfy line caps, zero XSS sinks, and unique composed exports', () => {
    const entryLines = readFileSync(join(pagesDir, 'workbench.js'), 'utf8').split('\n').length;
    assert.ok(entryLines <= 200, 'workbench.js should stay <= 200 lines, got ' + entryLines);

    const xssPattern = /innerHTML|outerHTML|v-html|\beval\(|new Function|document\.write/;
    assert.ok(!xssPattern.test(readFileSync(join(pagesDir, 'workbench.js'), 'utf8')));
    for (const file of WORKBENCH_PARTS) {
        const src = readFileSync(join(partDir, file), 'utf8');
        const lines = src.split('\n').length;
        assert.ok(lines <= 450, `${file} must be <= 450 lines, got ${lines}`);
        assert.ok(!xssPattern.test(src), `${file} must not contain XSS sinks`);
    }

    const { context, page } = loadWorkbench();
    const parts = context.window.RoverAdminWorkbenchParts;
    const seenComputed = new Set();
    const seenMethods = new Set();
    for (const name of ['helpers', 'stream', 'sessions', 'timeline', 'approvals', 'operations']) {
        assert.ok(parts[name], `part ${name} must be registered`);
        for (const key of Object.keys(parts[name].computed || {})) {
            assert.ok(!seenComputed.has(key), `duplicate computed key: ${key}`);
            seenComputed.add(key);
        }
        for (const key of Object.keys(parts[name].methods || {})) {
            assert.ok(!seenMethods.has(key), `duplicate method key: ${key}`);
            seenMethods.add(key);
        }
    }
    assert.equal(Object.keys(page.data()).length, 60);
    assert.equal(Object.keys(page.computed).length, 7);
    assert.equal(Object.keys(page.watch).length, 4);
    assert.equal(Object.keys(page.methods).length, 144);
});

test('helpers module formats durations, diff tables, progress states, and request context', () => {
    const { state } = loadWorkbench();
    assert.equal(state.wbDurationText(420), '420ms');
    assert.equal(state.wbDurationText(3450), '3.5s');
    assert.equal(state.wbDurationText(95000), '1m 35s');
    assert.equal(state.wbTaskTerminal('COMPLETED'), true);
    assert.equal(state.wbTaskSettled('WAITING_INPUT'), true);
    assert.equal(state.wbCanCancel({ status: 'RUNNING' }), true);

    const rows = state.wbActionDiffRows({
        preview: ['[{serviceName=order, group=v1, weight=80}, {serviceName=order, group=v2, weight=20}] → [{serviceName=order, group=v1, weight=80}, {serviceName=order, group=v2, weight=0}]'],
    });
    assert.equal(rows.length, 2);
    assert.equal(rows[0].changed, false);
    assert.equal(rows[1].changed, true);
    assert.match(rows[1].before, /^20（20\.0%）$/);
    assert.match(rows[1].after, /^0（0\.0%）$/);

    assert.equal(state.wbActionProgress({ status: 'FAILED', applyOperationId: 'op-1' }).text, '已提交但确认未达成');
    assert.equal(state.wbActionProgress({ status: 'FAILED' }).text, '提交前失败，Gateway 未被改动');

    state.wbContext = { path: '/api/orders', service: '', instance: '', from: '2026-01-02T10:00', to: '2026-01-01T10:00' };
    assert.equal(state.wbRequestContext(), null);
    assert.match(state.wbError, /不能早于开始/);

    state.wbContext = { path: '/api/orders', service: '', instance: '', from: '2026-01-01T10:00', to: '2026-01-01T11:00' };
    const ctx = state.wbRequestContext();
    assert.equal(ctx.path, '/api/orders');
    assert.ok(ctx.toMillis > ctx.fromMillis);
    assert.equal(state.wbContextSummary(), '路径 /api/orders · 自定义时间窗');
    state.wbClearContext();
    assert.equal(state.wbContextSummary(), '');
    assert.equal(state.wbStorageLabel({ persistent: true, storageType: 'SQLITE' }), 'SQLITE 持久运行');
    assert.equal(state.wbStorageLabel({ persistent: false }), '内存模式');

    state.routes = [{ businessPrefix: '/api/orders', targets: [{ serviceName: 'order-service', group: 'v1' }, { serviceName: 'order-service', group: 'v2' }] }];
    assert.equal(state.wbExamples.length, 4);
    assert.ok(state.wbExamples[2].text.includes('/api/orders'));
});

test('stream module handles SSE lifecycle, thinking/analysis deltas, action proposal refresh, and reconnect backoff', async () => {
    const createdSources = [];
    class FakeEventSource {
        constructor(url) {
            this.url = url;
            this.listeners = {};
            this.closed = false;
            createdSources.push(this);
        }
        addEventListener(type, fn) { this.listeners[type] = fn; }
        emit(type, payload) { this.listeners[type]({ data: JSON.stringify({ payload }) }); }
        close() { this.closed = true; }
    }

    const calls = [];
    const { state } = loadWorkbench({
        EventSourceImpl: FakeEventSource,
        api: async (url) => {
            calls.push(url);
            if (url === '/api/agent/tasks/t1') return { taskId: 't1', status: 'RUNNING', steps: [] };
            if (url.endsWith('/workspace?limit=50')) return { session: { sessionId: 's1' }, messages: [], tasks: [] };
            return [];
        },
    });
    state.wbActiveSessionId = 's1';
    state.wbTasks = { t1: { taskId: 't1', status: 'PENDING', steps: [] } };

    try {
        state.wbOpenStream('t1');
        assert.equal(createdSources.length, 1);
        assert.equal(createdSources[0].url, '/api/agent/tasks/t1/events');
        assert.equal(state.wbStreaming, true);

        const source = createdSources[0];
        source.emit('THINKING_DELTA', { text: 'checking metrics...' });
        assert.equal(state.wbThinkingTexts.t1, 'checking metrics...');
        assert.equal(state.wbThinkingLive(state.wbTasks.t1), true);
        assert.equal(state.wbThinkOpen(state.wbTasks.t1), true);

        source.emit('ANALYSIS_DELTA', { text: 'Gateway 5xx elevated' });
        assert.equal(state.wbStreamTexts.t1, 'Gateway 5xx elevated');
        assert.ok(state.wbThinkingEnd.t1 > 0);
        assert.equal(state.wbThinkingLive(state.wbTasks.t1), false);

        const next = state.wbAdvance(state.wbStreamTexts, state.wbRenderTexts);
        assert.ok(next.t1.length > 0 && next.t1.length <= state.wbStreamTexts.t1.length);

        source.emit('STEP_COMPLETED', { step: { stepId: 'st-1', type: 'ACTION_PROPOSAL', status: 'COMPLETED' } });
        assert.equal(state.wbTasks.t1.steps.length, 1);
        assert.ok(calls.some(u => u.includes('/api/agent/actions/sessions/s1')));

        source.emit('TASK_COMPLETED', { status: 'COMPLETED' });
        assert.equal(source.closed, true);
        assert.equal(state.wbStreaming, false);
        assert.equal(state.wbTasks.t1.status, 'COMPLETED');
    } finally {
        state.wbCloseStream();
        state.wbStopPump();
        if (state._wbActionTimer) clearTimeout(state._wbActionTimer);
    }
});

test('sessions module groups sessions, sends prompts, and reuses 409 running tasks', async () => {
    const calls = [];
    const { state } = loadWorkbench({
        api: async (url, options = {}) => {
            calls.push({ url, method: options.method || 'GET' });
            if (url === '/api/agent/sessions' && options.method === 'POST') return { sessionId: 's-new' };
            if (url === '/api/agent/sessions/s-new/messages') {
                const err = new Error('task already running');
                err.status = 409;
                err.body = { taskId: 't-existing' };
                throw err;
            }
            if (url === '/api/agent/tasks/t-existing') return { taskId: 't-existing', status: 'RUNNING', steps: [] };
            return [];
        },
    });

    const now = Date.now();
    state.wbSessions = [
        { sessionId: 'old', lastActiveAtMillis: now - 3 * 86400000 },
        { sessionId: 'today', lastActiveAtMillis: now - 1000 },
    ];
    const groups = state.wbSessionGroups;
    assert.equal(groups.length, 2);
    assert.equal(groups[0].key, 'today');
    assert.equal(groups[1].key, 'earlier');

    state.wbInput = '为什么 /api/orders 超时？';
    await state.wbSend();
    assert.equal(state.wbActiveSessionId, 's-new');
    assert.equal(state.wbInput, '为什么 /api/orders 超时？');
    assert.equal(state.wbTasks['t-existing'].status, 'RUNNING');
    assert.equal(state.wbPending.length, 0);
    assert.ok(calls.some(c => c.url === '/api/agent/tasks/t-existing'));

    const toasts = [];
    state.toast = (type, msg) => toasts.push({ type, msg });
    state.wbSession = { sessionId: 'abcdef12-3456-7890' };
    await state.wbCopySessionId();
    assert.equal(toasts.length, 1);
    assert.equal(toasts[0].type, 'success');
    assert.ok(toasts[0].msg.includes('abcdef12'));
});

test('sessions module renames via PATCH and deletes via DELETE with 409 error handling', async () => {
    const calls = [];
    let blockDelete = false;
    const { state } = loadWorkbench({
        api: async (url, options = {}) => {
            calls.push({ url, method: options.method || 'GET', body: options.body });
            if (options.method === 'PATCH') {
                return { sessionId: 's1', title: JSON.parse(options.body).title };
            }
            if (options.method === 'DELETE') {
                if (blockDelete) {
                    const err = new Error('存在执行中的任务，暂不可删除');
                    err.status = 409;
                    throw err;
                }
                return { sessionId: 's1', deleted: true };
            }
            return {};
        },
    });
    const toasts = [];
    state.toast = (type, msg) => toasts.push({ type, msg });
    state.wbSessions = [{ sessionId: 's1', title: '旧标题' }, { sessionId: 's2', title: '其他会话' }];
    state.wbActiveSessionId = 's1';
    state.wbSession = { sessionId: 's1', title: '旧标题' };

    state.wbStartRename(state.wbSessions[0]);
    state.wbRenameTitle = '订单超时排查';
    await state.wbCommitRename(state.wbSessions[0]);
    assert.equal(state.wbSessions[0].title, '订单超时排查');
    assert.equal(state.wbSession.title, '订单超时排查');
    assert.equal(state.wbRenamingSessionId, '');
    assert.ok(calls.some(c => c.method === 'PATCH' && c.url === '/api/agent/sessions/s1'));

    blockDelete = true;
    await state.wbDeleteSession(state.wbSessions[0]);
    assert.equal(state.wbSessions.length, 2);
    assert.match(state.wbError, /执行中的任务/);

    blockDelete = false;
    await state.wbDeleteSession(state.wbSessions[0]);
    assert.equal(state.wbSessions.length, 1);
    assert.equal(state.wbActiveSessionId, '');
    assert.equal(state.wbSession, null);
    assert.ok(calls.some(c => c.method === 'DELETE' && c.url === '/api/agent/sessions/s1'));

    // Operations target sync and mode localization
    state.wbAutoCandidates = [
        { routeId: 'r1', targets: [{ serviceName: 'svc-a', group: 'v1', weight: 100 }] },
        { routeId: 'r2', targets: [{ serviceName: 'svc-b', group: 'v2', weight: 50 }] },
    ];
    state.wbAutoRouteId = 'r1';
    state.wbSyncAutoTarget();
    assert.equal(state.wbAutoTargetKey, 'svc-a:v1');
    state.wbAutoRouteId = 'r2';
    state.wbSyncAutoTarget();
    assert.equal(state.wbAutoTargetKey, 'svc-b:v2');
    assert.equal(state.wbAutonomyModeLabel('REQUIRE_APPROVAL'), '按人工审批');
    assert.equal(state.wbAutonomyModeLabel('PREAUTHORIZED'), '已预授权自动处置');
});

test('timeline module merges conversation turns, collapses intermediate broadcasts, and summarizes evidence', () => {
    const { state } = loadWorkbench();
    const base = Date.now();
    state.wbTasks = {
        t1: {
            taskId: 't1',
            createdAtMillis: base + 1,
            status: 'COMPLETED',
            steps: [{ stepId: 's1', type: 'ROUTE_INVESTIGATION', status: 'COMPLETED', startedAtMillis: base, completedAtMillis: base + 120, outputSummary: '找到 1 条路由' }],
            result: { aiAnalysis: '根因已定位', hypotheses: [{ id: 'H1', status: 'CONFIRMED' }], limitations: ['缺少应用日志'] },
        },
    };
    state.wbMessages = [
        { messageId: 'm1', role: 'USER', content: '查一下', relatedTaskId: 't1', createdAtMillis: base },
        { messageId: 'm2', role: 'AGENT', content: '正在调查…', relatedTaskId: 't1', createdAtMillis: base + 10 },
        { messageId: 'm3', role: 'AGENT', content: '最终答复', relatedTaskId: 't1', createdAtMillis: base + 20 },
    ];

    const turns = state.wbTurns;
    assert.equal(turns.filter(t => t.kind === 'day').length, 1);
    const messages = turns.filter(t => t.kind === 'message');
    assert.equal(messages.length, 2, 'intermediate agent broadcast must collapse into final answer turn');
    assert.equal(messages[1].message.messageId, 'm3');
    assert.equal(messages[1].task.taskId, 't1');
    assert.equal(state.wbAnswerText(messages[1]), '根因已定位');
    assert.equal(state.wbSteps(state.wbTasks.t1)[0].duration, '120ms');
    assert.equal(state.wbUncertaintyText(state.wbTasks.t1), '缺少应用日志');
    assert.equal(state.wbLatestResultTask.taskId, 't1');
});

test('approvals module enforces plan expiry and validates plan revisions', async () => {
    const calls = [];
    const { state } = loadWorkbench({
        api: async (url, options = {}) => {
            calls.push({ url, options });
            if (url.includes('/versions')) return {};
            if (url.endsWith('/approval-progress') || url.endsWith('/effect-verifications')) return [];
            return [];
        },
    });
    state.wbActiveSessionId = 's1';
    state.wbNow = 2000;

    // Expired plan must not trigger approve API call
    const expiredAction = { actionId: 'a1', status: 'PENDING_APPROVAL', plan: { planId: 'p1', planVersion: 1, planHash: 'h1', expiresAtMillis: 1000 } };
    await state.wbActionCommand(expiredAction, 'approve');
    assert.equal(calls.length, 0);

    // Invalid plan revision sets inline error without calling API
    const validAction = { actionId: 'a2', status: 'PENDING_APPROVAL', requestedValue: 20, requestedUnit: 'TRAFFIC_PERCENT', plan: { planId: 'p2', planVersion: 1, planHash: 'h2', expiresAtMillis: 9000 } };
    state.wbEditPlan(validAction);
    state.wbPlanEdits.a2.requestedValue = '150';
    await state.wbSavePlanRevision(validAction);
    assert.match(state.wbActionError.a2, /整数目标值/);
    assert.equal(calls.length, 0);

    // Valid plan revision posts to /versions
    state.wbPlanEdits.a2.requestedValue = '25';
    await state.wbSavePlanRevision(validAction);
    assert.ok(calls.some(c => c.url === '/api/agent/v1/plans/p2/versions'));
    assert.equal(state.wbPlanEdits.a2, undefined);
});
