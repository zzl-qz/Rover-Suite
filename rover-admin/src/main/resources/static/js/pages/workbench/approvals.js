/**
 * Agent 工作台会话变更审批与处置：变更记录轮询、审批/回滚命令、计划修订、配置提案与效果验证。
 */
(() => {
    const ACTION_REFRESH_INTERVAL_MILLIS = 750;
    const ACTION_PENDING_STATUSES = ['PENDING_APPROVAL', 'UNCERTAIN', 'SUCCESS'];
    const CONFIG_ACTION_PENDING_STATUSES = ['PENDING_APPROVAL', 'UNKNOWN', 'FAILED', 'PRECONDITION_FAILED', 'EXPIRED'];
    const ACTION_IN_FLIGHT_STATUSES = ['QUEUED', 'EXECUTING', 'VERIFYING', 'ROLLBACK_QUEUED', 'ROLLING_BACK', 'RECONCILING'];
    const CONFIG_ACTION_IN_FLIGHT_STATUSES = ['QUEUED', 'EXECUTING', 'RECONCILE_QUEUED', 'RECONCILING'];
    const EFFECT_IN_FLIGHT_STATES = ['PREPARED', 'OBSERVING'];
    const VALID_PLAN_UNITS = ['RAW_WEIGHT', 'TRAFFIC_PERCENT'];

    function jsonPost(body) {
        return { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) };
    }

    function setActionBusy(vm, key, value) {
        vm.wbActionBusy = Object.assign({}, vm.wbActionBusy, { [key]: value });
    }

    function clearActionBusy(vm, key) {
        const busy = Object.assign({}, vm.wbActionBusy);
        delete busy[key];
        vm.wbActionBusy = busy;
    }

    function setActionError(vm, key, message) {
        vm.wbActionError = Object.assign({}, vm.wbActionError, { [key]: message });
    }

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.approvals = {
        computed: {
            /**
             * 待人工处置的变更条数：批准 / 拒绝 / 回滚 / 确认结果都算「等一个决定」。
             * 回读确认中、执行中的不算待人工处置（程序正在跑），失败与已完成也不算。
             */
            wbPendingActions() {
                return this.wbActions.filter(action => ACTION_PENDING_STATUSES.includes(action.status)).length
                    + this.wbConfigActions.filter(action => CONFIG_ACTION_PENDING_STATUSES.includes(action.status)).length;
            },
        },

        methods: {
            /** 读当前会话的变更记录；读不到就按「没有变更」渲染，不打扰主流程。 */
            async wbLoadActions(sessionId) {
                if (!sessionId) {
                    this.wbActions = [];
                    this.wbConfigActions = [];
                    this.wbEffectVerifications = {};
                    this.wbApprovalProgress = {};
                    this.wbScheduleActionRefresh('', false);
                    return;
                }
                const hasInFlight = () => this.wbActions.some(action => this.wbActionInFlight(action))
                    || this.wbEffectInFlight()
                    || this.wbConfigActions.some(action => CONFIG_ACTION_IN_FLIGHT_STATUSES.includes(action.status));
                try {
                    const base = '/api/agent/actions/sessions/' + encodeURIComponent(sessionId);
                    const configBase = '/api/agent/config-actions/sessions/' + encodeURIComponent(sessionId);
                    const [list, progress, verifications, configActions, eligibility] = await Promise.all([
                        RoverAdminApi.api(base),
                        RoverAdminApi.api(base + '/approval-progress').catch(() => []),
                        RoverAdminApi.api(base + '/effect-verifications').catch(() => []),
                        RoverAdminApi.api(configBase).catch(() => null),
                        RoverAdminApi.api(configBase + '/compensation-eligibility').catch(() => null),
                    ]);
                    if (this.wbActiveSessionId !== sessionId) return;
                    this.wbActions = Array.isArray(list) ? list : [];
                    // A transient read failure must not erase the last known queued action or stop its polling.
                    if (Array.isArray(configActions)) this.wbConfigActions = configActions;
                    this.wbCompensationEligible = eligibility && Array.isArray(eligibility.actionIds)
                        ? eligibility.actionIds : [];
                    this.wbEffectVerifications = Object.fromEntries((Array.isArray(verifications) ? verifications : [])
                        .map(item => [item.actionId + ':' + item.phase, item]));
                    this.wbApprovalProgress = this.wbApprovalProgressMap(progress);
                    this.wbScheduleActionRefresh(sessionId, hasInFlight());
                } catch (e) {
                    if (this.wbActiveSessionId === sessionId) {
                        // Keep current state and retry while a durable action is still in flight.
                        this.wbScheduleActionRefresh(sessionId, hasInFlight());
                    }
                }
            },

            wbActionInFlight(action) {
                return action && ACTION_IN_FLIGHT_STATUSES.includes(action.status);
            },

            wbEffectInFlight() {
                return Object.values(this.wbEffectVerifications).some(item => EFFECT_IN_FLIGHT_STATES.includes(item.state));
            },

            wbScheduleActionRefresh(sessionId, active) {
                if (this._wbActionTimer) {
                    clearTimeout(this._wbActionTimer);
                    this._wbActionTimer = null;
                }
                if (!active || !sessionId || this.wbActiveSessionId !== sessionId) return;
                this._wbActionTimer = setTimeout(() => {
                    this._wbActionTimer = null;
                    if (this.wbActiveSessionId === sessionId) this.wbLoadActions(sessionId);
                }, ACTION_REFRESH_INTERVAL_MILLIS);
            },

            wbApprovalProgressMap(progress) {
                return Object.fromEntries((Array.isArray(progress) ? progress : []).map(item => [item.actionId, item]));
            },

            async wbLoadApprovalProgress(sessionId) {
                if (!sessionId) return;
                const path = '/api/agent/actions/sessions/' + encodeURIComponent(sessionId) + '/approval-progress';
                try {
                    const progress = await RoverAdminApi.api(path);
                    if (this.wbActiveSessionId === sessionId) {
                        this.wbApprovalProgress = this.wbApprovalProgressMap(progress);
                    }
                } catch (e) {
                    if (this.wbActiveSessionId === sessionId) this.wbApprovalProgress = {};
                }
            },

            /**
             * 处置一条变更：批准 / 拒绝 / 回滚 / 确认结果。
             * 执行异步持久运行；返回的是受理后的状态，界面继续从服务端轮询真实进度。
             */
            async wbActionCommand(action, command) {
                if (!action || this.wbActionBusy[action.actionId]) return;
                if (command === 'approve' && (!action.plan || this.wbPlanExpired(action.plan))) return;
                setActionBusy(this, action.actionId, command);
                setActionError(this, action.actionId, '');
                try {
                    const options = (command === 'approve' || command === 'rollback') && action.plan
                        ? jsonPost({ planVersion: action.plan.planVersion, planHash: action.plan.planHash })
                        : { method: 'POST' };
                    const updated = await RoverAdminApi.api(
                        '/api/agent/actions/' + encodeURIComponent(action.actionId) + '/' + command, options);
                    this.wbReplaceAction(updated);
                    this.wbScheduleActionRefresh(this.wbActiveSessionId,
                        this.wbActions.some(item => this.wbActionInFlight(item)) || this.wbEffectInFlight());
                    await this.wbLoadApprovalProgress(this.wbActiveSessionId);
                } catch (e) {
                    setActionError(this, action.actionId, (e && e.message) ? e.message : '操作失败');
                    await this.wbLoadActions(this.wbActiveSessionId);
                } finally {
                    clearActionBusy(this, action.actionId);
                }
            },

            /** 就地替换一条变更：不整表重取，避免列表顺序与正在看的卡片跳动。 */
            wbReplaceAction(updated) {
                if (!updated || !updated.actionId) return;
                if (updated.sessionId && updated.sessionId !== this.wbActiveSessionId) return;
                const exists = this.wbActions.some(item => item.actionId === updated.actionId);
                this.wbActions = exists
                    ? this.wbActions.map(item => (item.actionId === updated.actionId ? updated : item))
                    : [updated].concat(this.wbActions);
            },

            /** 是否没有正在进行的操作（按钮据此禁用，避免双击发出两次请求）。 */
            wbActionIdle(action) {
                return action && !this.wbActionBusy[action.actionId];
            },

            wbPlanExpired(plan) {
                return plan && plan.expiresAtMillis <= (this.wbNow || Date.now());
            },

            wbEditPlan(action) {
                if (!action || !action.plan || action.status !== 'PENDING_APPROVAL' || !this.wbActionIdle(action)) return;
                this.wbPlanEdits = Object.assign({}, this.wbPlanEdits, { [action.actionId]: {
                    requestedValue: action.requestedValue,
                    requestedUnit: action.requestedUnit,
                } });
            },

            wbCancelPlanEdit(action) {
                const edits = Object.assign({}, this.wbPlanEdits);
                delete edits[action.actionId];
                this.wbPlanEdits = edits;
            },

            async wbSavePlanRevision(action) {
                const edit = action && this.wbPlanEdits[action.actionId];
                if (!edit || !action.plan || action.status !== 'PENDING_APPROVAL' || !this.wbActionIdle(action)) return;
                const value = Number(edit.requestedValue);
                if (String(edit.requestedValue).trim() === '' || !Number.isInteger(value)
                    || !VALID_PLAN_UNITS.includes(edit.requestedUnit)
                    || value < 0 || value > (edit.requestedUnit === 'RAW_WEIGHT' ? 10000 : 100)) {
                    setActionError(this, action.actionId, '请明确单位并填写范围内的整数目标值');
                    return;
                }
                const sessionId = this.wbActiveSessionId;
                setActionBusy(this, action.actionId, 'revise');
                setActionError(this, action.actionId, '');
                try {
                    await RoverAdminApi.api('/api/agent/v1/plans/' + encodeURIComponent(action.plan.planId) + '/versions', jsonPost({
                        expectedVersion: action.plan.planVersion,
                        expectedPlanHash: action.plan.planHash,
                        requestedValue: value,
                        requestedUnit: edit.requestedUnit,
                    }));
                    this.wbCancelPlanEdit(action);
                } catch (e) {
                    if (this.wbActiveSessionId === sessionId) {
                        setActionError(this, action.actionId, (e && e.message) ? e.message : '新版本登记失败');
                    }
                } finally {
                    clearActionBusy(this, action.actionId);
                    await this.wbLoadActions(sessionId);
                    if (this.wbActiveSessionId === sessionId) {
                        this.wbScheduleActionRefresh(sessionId,
                            this.wbActions.some(item => this.wbActionInFlight(item)) || this.wbEffectInFlight());
                    }
                }
            },

            async wbConfigActionCommand(action, command) {
                if (!action || this.wbActionBusy[action.actionId]) return;
                const sessionId = this.wbActiveSessionId;
                setActionBusy(this, action.actionId, command);
                try {
                    const options = command === 'approve'
                        ? jsonPost({ intentHash: action.intentHash })
                        : { method: 'POST' };
                    const updated = await RoverAdminApi.api(
                        '/api/agent/config-actions/' + encodeURIComponent(action.actionId) + '/' + command, options);
                    this.wbConfigActions = this.wbConfigActions.map(item => (item.actionId === updated.actionId ? updated : item));
                    // Approval only queues the durable runner; keep polling until it reports a terminal state.
                    await this.wbLoadActions(sessionId);
                } catch (e) {
                    setActionError(this, action.actionId, e.message || '操作失败');
                    await this.wbLoadActions(sessionId);
                } finally {
                    clearActionBusy(this, action.actionId);
                }
            },

            async wbProposeConfigAction(desiredValue) {
                if (!this.wbActiveSessionId || !this.wbCanPropose || this.wbActionBusy.configProposal) return;
                const sessionId = this.wbActiveSessionId;
                const incident = this.wbActiveIncident;
                const task = this.wbLatestResultTask;
                setActionBusy(this, 'configProposal', true);
                setActionError(this, 'configProposal', '');
                try {
                    const created = await RoverAdminApi.api(
                        '/api/agent/config-actions/sessions/' + encodeURIComponent(sessionId) + '/config-actions',
                        jsonPost({
                            incidentId: incident ? incident.incidentId : null,
                            taskId: task ? task.taskId : null,
                            desiredValue: String(desiredValue),
                        }));
                    this.wbConfigActions = [created, ...this.wbConfigActions.filter(item => item.actionId !== created.actionId)];
                    await this.wbLoadActions(sessionId);
                } catch (e) {
                    setActionError(this, 'configProposal', e && e.message ? e.message : '配置提案失败');
                } finally {
                    clearActionBusy(this, 'configProposal');
                }
            },

            wbEffect(action, phase) {
                return this.wbEffectVerifications[action.actionId + ':' + phase] || null;
            },
        },
    };
})();
