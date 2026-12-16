// Run: node --test rover-admin/src/test/js/workbench-operations.test.cjs
const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { join } = require('node:path');
const vm = require('node:vm');

const WORKBENCH_PARTS = ['helpers.js', 'stream.js', 'sessions.js', 'timeline.js', 'approvals.js', 'operations.js'];
const workbenchDir = join(__dirname, '../../main/resources/static/js/pages/workbench');
const sources = [
    ...WORKBENCH_PARTS.map(file => readFileSync(join(workbenchDir, file), 'utf8')),
    readFileSync(join(__dirname, '../../main/resources/static/js/pages/workbench.js'), 'utf8'),
];
function workbench(api) {
    const context = { window: {}, document: { hidden: false }, RoverAdminApi: { api }, setTimeout, clearTimeout };
    vm.createContext(context);
    for (const source of sources) vm.runInContext(source, context);
    const page = context.window.RoverAdminPages.workbench;
    const state = page.data();
    for (const [key, method] of Object.entries(page.methods)) state[key] = method.bind(state);
    return state;
}

test('non-manager reads only own permissions and never probes operator endpoints', async () => {
    const urls = [];
    const state = workbench(async url => { urls.push(url); return { principal: 'viewer', permissions: ['READ'] }; });
    await state.wbLoadOperatorState(true);
    assert.deepEqual(urls, ['/api/agent/security/me']);
    assert.equal(state.wbOperationsStatus, null);
    assert.equal(state.wbReconciliationQueue.length, 0);
});

test('manager sees system status and uncertain action reconciliation queue', async () => {
    const urls = [];
    const state = workbench(async url => {
        urls.push(url);
        if (url.endsWith('/me')) return { permissions: ['READ', 'MANAGE_SYSTEM'] };
        if (url === '/api/agent/operations') return { healthy: true, writesStopped: true, uncertainActions: 1 };
        return [{ actionId: 'a1', applyOperationId: 'op-original' }];
    });
    await state.wbLoadOperatorState(true);
    assert.equal(state.wbCanManageSystem(), true);
    assert.equal(state.wbOperationsStatus.writesStopped, true);
    assert.equal(state.wbReconciliationQueue[0].applyOperationId, 'op-original');
    assert.deepEqual(Array.from(urls), ['/api/agent/security/me', '/api/agent/operations', '/api/agent/actions/reconciliation?limit=100']);
});

test('operator reconcile sends no body and refreshes authoritative state', async () => {
    const calls = [];
    const state = workbench(async (url, options = {}) => {
        calls.push({ url, options });
        if (url.endsWith('/me')) return { permissions: ['MANAGE_SYSTEM'] };
        if (url === '/api/agent/operations') return { healthy: true, writesStopped: false };
        if (url.includes('/reconciliation')) return [];
        return {};
    });
    state.wbOperatorPermissions = ['MANAGE_SYSTEM'];
    state.wbActiveSessionId = '';
    await state.wbReconcileAction({ actionId: 'a1', sessionId: 'other-session' });
    const request = calls.find(call => call.url.endsWith('/a1/reconcile'));
    assert.equal(request.options.method, 'POST');
    assert.equal(request.options.body, undefined);
    assert.match(state.wbOperationMessage, /没有重发变更请求/);
});

test('emergency stop sends the one-way endpoint request and refreshes state', async () => {
    const calls = [];
    const state = workbench(async (url, options = {}) => {
        calls.push({ url, options });
        if (url.endsWith('/me')) return { permissions: ['MANAGE_SYSTEM'] };
        if (url === '/api/agent/operations') return { healthy: true, writesStopped: true };
        if (url.includes('/reconciliation')) return [];
        return {};
    });
    state.wbOperatorPermissions = ['MANAGE_SYSTEM'];
    await state.wbToggleWriteStop(true);
    const request = calls.find(call => call.url.endsWith('/write-stop'));
    assert.equal(request.options.method, 'POST');
    assert.equal(request.options.body, undefined);
    assert.equal(state.wbOperationsStatus.writesStopped, true);
});

test('resume approval waits for authoritative two-person state', async () => {
    const calls = [];
    let status = { healthy: true, writesStopped: true, canApproveWriteResume: true, writeResume: { stopped: true, approvals: 1, requiredApprovals: 2 } };
    const state = workbench(async (url, options = {}) => {
        calls.push({ url, options });
        if (url.endsWith('/me')) return { permissions: ['MANAGE_SYSTEM'] };
        if (url === '/api/agent/operations') return status;
        if (url.includes('/reconciliation')) return [];
        if (url.endsWith('/resume-approval')) {
            assert.equal(options.method, 'POST');
            status = { ...status, writesStopped: false, writeResume: { stopped: false, approvals: 2, requiredApprovals: 2 } };
        }
        return {};
    });
    state.wbOperatorPermissions = ['MANAGE_SYSTEM'];
    state.wbOperationsStatus = status;
    await state.wbApproveWriteResume();
    assert.equal(calls.filter(call => call.url.endsWith('/resume-approval')).length, 1);
    assert.equal(state.wbOperationsStatus.writesStopped, false);
    assert.match(state.wbOperationMessage, /双人审批已完成/);
});

test('system status failure is visible even while the reconciliation list stays available', async () => {
    const state = workbench(async url => {
        if (url.endsWith('/me')) return { permissions: ['MANAGE_SYSTEM'] };
        if (url === '/api/agent/operations') {
            const error = new Error('storage unavailable');
            error.status = 503;
            error.body = { healthy: false, writesStopped: true };
            throw error;
        }
        return [{ actionId: 'a1' }];
    });
    await state.wbLoadOperatorState(true);
    assert.equal(state.wbOperationsStatus.healthy, false);
    assert.equal(state.wbReconciliationQueue.length, 1);
    assert.match(state.wbOperationMessage, /存储异常/);
});

test('autonomy status fails closed to approval mode when health cannot be read', async () => {
    const urls = [];
    const state = workbench(async url => {
        urls.push(url);
        if (url === '/api/agent/policies/autonomous') return [];
        if (url.endsWith('/candidates')) return [];
        if (url.endsWith('/health')) throw new Error('health unavailable');
        return {};
    });
    await state.wbLoadAutoPolicies();
    assert.ok(urls.some(url => url.endsWith('/health')));
    assert.equal(state.wbAutonomyHealth, null);
    assert.match(state.wbAutoPolicyError, /health unavailable/);
});

test('config action approval reloads its queued state and keeps polling the runner', async () => {
    const calls = [];
    const queued = { actionId: 'config-1', status: 'QUEUED', intentHash: 'hash', approvals: [] };
    const state = workbench(async (url, options = {}) => {
        calls.push({ url, options });
        if (url.endsWith('/config-1/approve')) return queued;
        if (url === '/api/agent/actions/sessions/s1') return [];
        if (url.endsWith('/approval-progress') || url.endsWith('/effect-verifications')) return [];
        if (url === '/api/agent/config-actions/sessions/s1') return [{ actionId: 'config-1', status: 'QUEUED', intentHash: 'hash', approvals: [] }];
        throw new Error('unexpected request: ' + url);
    });
    state.wbActiveSessionId = 's1';
    state.wbConfigActions = [{ actionId: 'config-1', status: 'PENDING_APPROVAL', intentHash: 'hash', approvals: [] }];

    try {
        await state.wbConfigActionCommand(state.wbConfigActions[0], 'approve');
        assert.equal(state.wbConfigActions[0] && state.wbConfigActions[0].status, 'QUEUED', JSON.stringify({ active: state.wbActiveSessionId, actions: state.wbConfigActions, calls }));
        assert.ok(calls.some(call => call.url === '/api/agent/config-actions/sessions/s1'));
        assert.notEqual(state._wbActionTimer, null, 'queued config action must schedule a status refresh');
    } finally {
        if (state._wbActionTimer) clearTimeout(state._wbActionTimer);
    }
});

test('config action list read failure preserves current state and schedules a retry', async () => {
    const state = workbench(async url => {
        if (url === '/api/agent/actions/sessions/s1' || url.endsWith('/approval-progress') || url.endsWith('/effect-verifications')) return [];
        if (url === '/api/agent/config-actions/sessions/s1') throw new Error('temporary database error');
        throw new Error('unexpected request: ' + url);
    });
    state.wbActiveSessionId = 's1';
    const pending = { actionId: 'config-1', status: 'QUEUED', approvals: [] };
    state.wbConfigActions = [pending];

    try {
        await state.wbLoadActions('s1');
        assert.equal(state.wbConfigActions[0], pending, 'temporary read failure must not erase the queued action');
        assert.notEqual(state._wbActionTimer, null, 'queued action must get a retry');
    } finally {
        if (state._wbActionTimer) clearTimeout(state._wbActionTimer);
    }
});
