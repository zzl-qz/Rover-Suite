/**
 * Agent 工作台运维接管与策略治理：操作员权限、停写/双人恢复、独立对账、预授权策略与影子认证。
 */
(() => {
    const DAY_MILLIS = 86400000;
    const OPERATOR_REFRESH_COOLDOWN_MILLIS = 5000;

    function jsonPost(body) {
        return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
    }

    async function runCertification(vm, task, fallbackError) {
        vm.wbCertificationBusy = true;
        try {
            await task();
        } catch (error) {
            vm.wbCertificationError = error.message || fallbackError;
        } finally {
            vm.wbCertificationBusy = false;
        }
    }

    async function runAutoPolicy(vm, task, fallbackError) {
        vm.wbAutoPolicyBusy = true;
        try {
            await task();
        } catch (error) {
            vm.wbAutoPolicyError = error.message || fallbackError;
        } finally {
            vm.wbAutoPolicyBusy = false;
        }
    }

    async function runOperation(vm, task, fallbackError) {
        vm.wbOperationBusy = true;
        vm.wbOperationMessage = '';
        try {
            await task();
        } catch (error) {
            vm.wbOperationMessage = error.message || fallbackError;
            await vm.wbLoadOperatorState(true);
        } finally {
            vm.wbOperationBusy = false;
        }
    }

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.operations = {
        methods: {
            wbCanManageSystem() {
                return this.wbOperatorPermissions.includes('MANAGE_SYSTEM');
            },

            wbCanPropose() {
                return this.wbOperatorPermissions.includes('PROPOSE');
            },

            wbCanManagePolicies() {
                return this.wbOperatorPermissions.includes('POLICY_ADMIN');
            },

            wbAutoTargets() {
                const candidate = this.wbAutoCandidates.find(item => item.routeId === this.wbAutoRouteId);
                return candidate ? (candidate.targets || []).filter(target => target.weight > 0) : [];
            },

            wbSyncAutoTarget() {
                const targets = this.wbAutoTargets();
                const currentValid = targets.some(item => (item.serviceName + ':' + item.group) === this.wbAutoTargetKey);
                if (!currentValid) {
                    this.wbAutoTargetKey = targets.length ? (targets[0].serviceName + ':' + targets[0].group) : '';
                }
            },

            wbAutonomyModeLabel(mode) {
                const labels = {
                    REQUIRE_APPROVAL: '按人工审批',
                    PREAUTHORIZED: '已预授权自动处置',
                    LIMITED_AUTONOMOUS: '受限自动处置',
                    DEGRADED: '已降级 · 人工审批',
                    WRITES_STOPPED: '已停写',
                };
                return labels[mode] || mode || '按人工审批';
            },

            async wbLoadOperatorState(force) {
                if (!force && Date.now() - (this._wbOperatorRefreshAt || 0) < OPERATOR_REFRESH_COOLDOWN_MILLIS) return;
                this._wbOperatorRefreshAt = Date.now();
                try {
                    const me = await RoverAdminApi.api('/api/agent/security/me');
                    this.wbOperatorPermissions = me && Array.isArray(me.permissions) ? me.permissions : [];
                    if (this.wbCanManagePolicies()) {
                        await Promise.all([this.wbLoadAutoPolicies(), this.wbLoadCertifications()]);
                    } else {
                        this.wbShadowCandidates = [];
                        this.wbCertifications = [];
                    }
                    if (!this.wbCanManageSystem()) {
                        this.wbOperationsStatus = null;
                        this.wbReconciliationQueue = [];
                        return;
                    }
                    const [statusResult, reconciliationResult] = await Promise.allSettled([
                        RoverAdminApi.api('/api/agent/operations'),
                        RoverAdminApi.api('/api/agent/actions/reconciliation?limit=100'),
                    ]);
                    this.wbOperationsStatus = statusResult.status === 'fulfilled'
                        ? statusResult.value : (statusResult.reason && statusResult.reason.body) || null;
                    this.wbReconciliationQueue = reconciliationResult.status === 'fulfilled'
                        && Array.isArray(reconciliationResult.value) ? reconciliationResult.value : [];
                    this.wbOperationMessage = this.wbOperationsStatus && !this.wbOperationsStatus.healthy
                        ? '持久存储异常：保持停写并处理已知结果，不要恢复自动变更' : '';
                } catch (error) {
                    this.wbOperationsStatus = null;
                    this.wbReconciliationQueue = [];
                    this.wbOperatorPermissions = [];
                    this.wbOperationMessage = error && error.status === 403
                        ? '当前账号没有系统接管权限' : (error && error.message) || '无法读取运维状态';
                }
            },

            async wbLoadAutoPolicies() {
                try {
                    const [policies, candidates, health] = await Promise.all([
                        RoverAdminApi.api('/api/agent/policies/autonomous'),
                        RoverAdminApi.api('/api/agent/policies/autonomous/candidates'),
                        RoverAdminApi.api('/api/agent/policies/autonomous/health'),
                    ]);
                    this.wbAutoPolicies = Array.isArray(policies) ? policies : [];
                    this.wbAutoCandidates = Array.isArray(candidates) ? candidates : [];
                    this.wbAutonomyHealth = health || null;
                    if ((!this.wbAutoRouteId || !this.wbAutoCandidates.some(item => item.routeId === this.wbAutoRouteId))
                        && this.wbAutoCandidates.length) {
                        this.wbAutoRouteId = this.wbAutoCandidates[0].routeId;
                    }
                    this.wbSyncAutoTarget();
                    this.wbAutoPolicyError = '';
                } catch (error) {
                    this.wbAutonomyHealth = null;
                    this.wbAutoPolicyError = error.message || '无法读取预授权策略';
                }
            },

            async wbLoadCertifications() {
                if (!this.wbCanManagePolicies()) return;
                try {
                    const [candidates, certifications] = await Promise.all([
                        RoverAdminApi.api('/api/agent/actions/shadow-candidates'),
                        RoverAdminApi.api('/api/agent/actions/certifications'),
                    ]);
                    this.wbShadowCandidates = Array.isArray(candidates) ? candidates : [];
                    this.wbCertifications = Array.isArray(certifications) ? certifications : [];
                    this.wbCertificationError = '';
                } catch (error) {
                    this.wbCertificationError = error.message || '无法读取影子评估与认证记录';
                }
            },

            async wbAssessShadow(candidate) {
                if (!this.wbCanManagePolicies() || !candidate || this.wbCertificationBusy) return;
                await runCertification(this, async () => {
                    const action = candidate.action || candidate;
                    const result = await RoverAdminApi.api(
                        '/api/agent/actions/' + encodeURIComponent(action.actionId) + '/shadow-assessment',
                        { method: 'POST' });
                    this.wbCertificationError = '影子评估 ' + result.outcome + '：' + result.detail;
                    await this.wbLoadCertifications();
                }, '影子评估失败');
            },

            wbCertificationActive(fingerprint) {
                return this.wbCertifications.some(item => item.subject && item.subject.fingerprint === fingerprint
                    && item.state === 'ACTIVE' && item.expiresAtMillis > Date.now());
            },

            async wbCertifyCandidate(candidate) {
                if (!this.wbCanManagePolicies() || !candidate || !candidate.certificationEligible || this.wbCertificationBusy) return;
                await runCertification(this, async () => {
                    const existing = this.wbCertifications.find(item => item.subject.fingerprint === candidate.subject.fingerprint);
                    await RoverAdminApi.api('/api/agent/actions/certifications', jsonPost({
                        fingerprint: candidate.subject.fingerprint,
                        requiredRuns: 3,
                        lifetimeMillis: 7 * DAY_MILLIS,
                        expectedVersion: (existing || {}).version || 0,
                    }));
                    this.wbCertificationError = '认证已签发 7 天；新的失败评估会暂停该认证';
                    await this.wbLoadCertifications();
                }, '签发认证失败');
            },

            async wbRevokeCertification(certification) {
                if (!this.wbCanManagePolicies() || !certification || this.wbCertificationBusy) return;
                await runCertification(this, async () => {
                    await RoverAdminApi.api(
                        '/api/agent/actions/certifications/' + encodeURIComponent(certification.subject.fingerprint) + '/revoke',
                        jsonPost({ expectedVersion: certification.version }));
                    await this.wbLoadCertifications();
                }, '撤销认证失败');
            },

            async wbRenewCertification(certification) {
                if (!this.wbCanManagePolicies() || !certification || this.wbCertificationBusy) return;
                await runCertification(this, async () => {
                    await RoverAdminApi.api(
                        '/api/agent/actions/certifications/' + encodeURIComponent(certification.subject.fingerprint) + '/renew',
                        jsonPost({
                            requiredRuns: Math.max(3, certification.passingRuns),
                            lifetimeMillis: 30 * DAY_MILLIS,
                            expectedVersion: certification.version,
                        }));
                    this.wbCertificationError = '认证已基于最新通过的影子评估续期';
                    await this.wbLoadCertifications();
                }, '重新认证失败');
            },

            async wbCreateAutoPolicy() {
                if (!this.wbCanManagePolicies() || this.wbAutoPolicyBusy) return;
                const parts = String(this.wbAutoTargetKey).split(':');
                const serviceName = parts.shift();
                const group = parts.join(':');
                if (!this.wbAutoRouteId || !serviceName || !group) {
                    this.wbAutoPolicyError = '请选择路由和当前有流量的版本';
                    return;
                }
                await runAutoPolicy(this, async () => {
                    const now = Date.now();
                    await RoverAdminApi.api('/api/agent/policies/autonomous', jsonPost({
                        policyId: 'quarantine-' + now + '-' + Math.random().toString(36).slice(2, 8),
                        route: this.wbAutoRouteId,
                        serviceName,
                        group,
                        maxBeforeTrafficPercent: Number(this.wbAutoMaxBefore),
                        maxTrafficShiftPercent: Number(this.wbAutoMaxShift),
                        maxCumulativeTrafficShiftPercent: Number(this.wbAutoMaxCumulative),
                        expiresAtMillis: now + 7 * DAY_MILLIS,
                    }));
                    this.wbAutoPolicyError = '策略已创建；仅匹配带证据和业务效果验证的隔离计划';
                    await this.wbLoadAutoPolicies();
                }, '创建预授权策略失败');
            },

            async wbRevokeAutoPolicy(policy) {
                if (!this.wbCanManagePolicies() || !policy || !policy.enabled || this.wbAutoPolicyBusy) return;
                await runAutoPolicy(this, async () => {
                    await RoverAdminApi.api(
                        '/api/agent/policies/autonomous/' + encodeURIComponent(policy.policyId) + '/revoke',
                        jsonPost({ expectedVersion: policy.version }));
                    await this.wbLoadAutoPolicies();
                }, '撤销策略失败');
            },

            async wbEnableAutoPolicy(policy) {
                if (!this.wbCanManagePolicies() || !policy || policy.enabled || this.wbAutoPolicyBusy) return;
                await runAutoPolicy(this, async () => {
                    await RoverAdminApi.api(
                        '/api/agent/policies/autonomous/' + encodeURIComponent(policy.policyId) + '/enable',
                        jsonPost({ expectedVersion: policy.version }));
                    await this.wbLoadAutoPolicies();
                }, '启用策略失败');
            },

            async wbToggleWriteStop(stopped) {
                if (!this.wbCanManageSystem() || this.wbOperationBusy) return;
                await runOperation(this, async () => {
                    await RoverAdminApi.api('/api/agent/operations/write-stop', { method: 'POST' });
                    await this.wbLoadOperatorState(true);
                    this.wbOperationMessage = '已停用 Agent 生产写操作；在途请求仍需按原操作号对账';
                }, '写入开关操作失败');
            },

            async wbApproveWriteResume() {
                if (!this.wbCanManageSystem() || this.wbOperationBusy || !this.wbOperationsStatus?.writesStopped) return;
                await runOperation(this, async () => {
                    await RoverAdminApi.api('/api/agent/operations/resume-approval', { method: 'POST' });
                    await this.wbLoadOperatorState(true);
                    const state = this.wbOperationsStatus?.writeResume;
                    this.wbOperationMessage = state && !state.stopped
                        ? '双人审批已完成，Agent 写入已恢复'
                        : '恢复审批已记录，仍需另一位系统管理员在 15 分钟内审批';
                }, '恢复审批未通过');
            },

            async wbReconcileAction(action) {
                if (!this.wbCanManageSystem() || !action || this.wbOperationBusy) return;
                await runOperation(this, async () => {
                    await RoverAdminApi.api(
                        '/api/agent/actions/' + encodeURIComponent(action.actionId) + '/reconcile',
                        { method: 'POST' });
                    await this.wbLoadOperatorState(true);
                    if (action.sessionId === this.wbActiveSessionId) await this.wbLoadActions(action.sessionId);
                    this.wbOperationMessage = '已用原 operationId 发起独立对账；没有重发变更请求';
                }, '发起对账失败');
            },
        },
    };
})();
