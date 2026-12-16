/**
 * Agent 工作台纯函数与文案映射：状态/徽标、时间格式化、高级上下文解析、变更差异与进度。
 */
(() => {
    /**
     * 空态里可直接点的问题示例：都落在已接入的能力范围内（只读调查 + 一个待审批的权重变更），
     * 点了只填进输入框而不是直接发送——含变更意图的例子更要留出改词的机会。
     */
    const WB_EXAMPLES = [
        '网关现在 QPS 多少？',
        'order-service 有几个健康实例？',
        '为什么 /api/demo/tt 调用失败？',
        '把 /api/order 的 v2 放量到 20（会生成待审批变更）',
        '你能做什么？',
    ];

    const TASK_TERMINAL_STATUSES = ['COMPLETED', 'FAILED', 'CANCELLED', 'INTERRUPTED'];

    const STEP_TYPE_LABELS = {
        PLANNING: '调查规划',
        ANSWER: '回答',
        TARGET_RESOLUTION: '目标解析',
        ROUTE_INVESTIGATION: '读取路由',
        INSTANCE_INVESTIGATION: '读取实例',
        METRIC_INVESTIGATION: '读取指标',
        TRACE_INVESTIGATION: '读取追踪',
        CONFIG_INVESTIGATION: '读取配置',
        EVENT_INVESTIGATION: '读取事件',
        DIAGNOSIS: '生成结论',
        ACTION_PROPOSAL: '变更计划',
        MEMORY: '记忆',
        AI_EXPLANATION: 'AI 解读',
    };

    const TASK_TYPE_LABELS = { CONVERSATION: '智能问答', INVESTIGATION: '故障调查' };
    const TASK_TYPE_BADGES = { CONVERSATION: 'ok', INVESTIGATION: 'comp' };

    const CAPABILITY_LABELS = {
        ROUTE_QUERY: '路由查询',
        INSTANCE_QUERY: '实例查询',
        GATEWAY_METRICS_QUERY: '指标查询',
        TRACE_QUERY: '追踪查询',
        CONFIG_READ: '配置读取',
        EVENT_QUERY: '事件查询',
    };

    const TASK_STATUS_LABELS = {
        PENDING: '排队中', RUNNING: '调查中', WAITING_INPUT: '待补充', COMPLETED: '已完成',
        FAILED: '失败', CANCELLED: '已取消', INTERRUPTED: '已中断',
    };
    const TASK_STATUS_BADGES = {
        COMPLETED: 'ok', FAILED: 'bad', CANCELLED: 'warn', RUNNING: 'warn', WAITING_INPUT: 'warn',
        INTERRUPTED: 'warn',
    };

    const INCIDENT_STATUS_LABELS = { OPEN: '已登记', INVESTIGATING: '调查中', RESOLVED: '已结论' };
    const INCIDENT_STATUS_BADGES = { RESOLVED: 'ok', INVESTIGATING: 'warn', OPEN: 'comp' };
    const ORIGIN_LABELS = { USER: '用户提问', ALERT: '告警', INSPECTION: '巡检' };
    const TARGET_TYPE_LABELS = { ROUTE: '路由', SERVICE: '服务', INSTANCE: '实例', UNKNOWN: '未确定' };
    const EVIDENCE_TYPE_LABELS = {
        ROUTE: '路由', INSTANCE: '实例', METRIC: '指标', TRACE: '追踪',
        LOG: '日志', EVENT: '事件', CONFIG: '配置', KNOWLEDGE: '知识',
    };
    const EVIDENCE_QUALITY_LABELS = {
        AVAILABLE: '可用', EMPTY: '无样本', PARTIAL: '覆盖不完整', UNAVAILABLE: '数据不可用',
        STALE: '已过期', OUT_OF_RANGE: '不覆盖该时段',
    };
    const CONFIDENCE_LABELS = { HIGH: '高', MEDIUM: '中', LOW: '低', UNKNOWN: '未知' };
    const HYPOTHESIS_LABELS = { CONFIRMED: '确认', REJECTED: '排除', UNKNOWN: '无法验证' };
    const HYPOTHESIS_BADGES = { CONFIRMED: 'bad', REJECTED: 'ok', UNKNOWN: 'warn' };
    const STEP_TONES = { COMPLETED: 'ok', FAILED: 'bad', RUNNING: 'warn' };

    const ACTION_TYPE_LABELS = { ADJUST_ROUTE_TARGET_WEIGHT: '灰度权重调整' };
    const ACTION_STATUS_LABELS = {
        PENDING_APPROVAL: '待审批',
        QUEUED: '已排队',
        APPLIED: '已生效（配置回执）',
        RECONCILE_QUEUED: '对账已排队',
        EXECUTING: '执行中',
        VERIFYING: '验证中',
        SUCCESS: '已完成',
        FAILED: '失败',
        PRECONDITION_FAILED: '预检未通过',
        UNCERTAIN: '结果未知',
        RECONCILING: '对账中',
        UNKNOWN: '结果未知，待对账',
        EXPIRED: '已过期',
        REJECTED: '已拒绝',
        SUPERSEDED: '已有新版本',
        ROLLING_BACK: '回滚中',
        ROLLBACK_QUEUED: '回滚已排队',
        ROLLED_BACK: '已回滚',
        ROLLBACK_PRECONDITION_FAILED: '回滚预检未通过',
    };
    const ACTION_BADGES = {
        SUCCESS: 'ok',
        ROLLED_BACK: 'ok',
        FAILED: 'bad',
        PRECONDITION_FAILED: 'bad',
        ROLLBACK_PRECONDITION_FAILED: 'bad',
        UNCERTAIN: 'warn',
        PENDING_APPROVAL: 'warn',
        QUEUED: 'warn',
        EXECUTING: 'warn',
        RECONCILE_QUEUED: 'warn',
        ROLLBACK_QUEUED: 'warn',
        RECONCILING: 'warn',
        UNKNOWN: 'warn',
        REJECTED: 'comp',
        SUPERSEDED: 'comp',
    };
    const EFFECT_OUTCOME_LABELS = {
        PENDING: '等待效果观察窗口',
        RECOVERED: '业务指标达到恢复阈值',
        IMPROVED: '指标有所改善，尚未达到恢复标准',
        NOT_RECOVERED: '观察期结束，未达到恢复标准',
        BASELINE_ALREADY_HEALTHY: '变更前业务指标已达标，不能归因于本次动作',
        WORSENED: '业务指标恶化或触发护栏',
        INSUFFICIENT_SAMPLE: '样本不足，无法判断',
        MISSING_DATA: '数据缺失，无法判断',
        CONTAMINATED: '同期发生其他变更，无法单独归因',
        NOT_APPLIED: '控制面动作未确认生效',
    };

    const ACTION_PROGRESS = {
        PENDING_APPROVAL: { mark: '○', text: '尚未执行，等人工批准', tone: 'idle' },
        QUEUED: { mark: '●', text: '审批已通过，等待 Admin 执行', tone: 'run' },
        REJECTED: { mark: '○', text: '已拒绝，未执行', tone: 'idle' },
        SUPERSEDED: { mark: '○', text: '已由新版本替代，原版本未执行且不能再批准', tone: 'idle' },
        EXECUTING: { mark: '●', text: '已批准，正在校验当前状态并提交', tone: 'run' },
        VERIFYING: { mark: '●', text: '已提交，正在回读路由确认结果', tone: 'run' },
        ROLLING_BACK: { mark: '●', text: '正在把权重补偿回变更前的值', tone: 'run' },
        ROLLBACK_QUEUED: { mark: '●', text: '补偿审批已通过，等待 Admin 执行', tone: 'run' },
        RECONCILING: { mark: '●', text: '正在使用原操作号确认结果', tone: 'run' },
        SUCCESS: { mark: '✓', text: '已提交并回读确认，权重已生效', tone: 'ok' },
        ROLLED_BACK: { mark: '✓', text: '已补偿回滚并回读确认', tone: 'ok' },
        PRECONDITION_FAILED: { mark: '!', text: '预检未通过，Gateway 未被改动', tone: 'bad' },
        ROLLBACK_PRECONDITION_FAILED: { mark: '!', text: '当前权重已不是这次写入的值，未自动补偿', tone: 'bad' },
        UNCERTAIN: { mark: '!', text: '已提交但结果未确认，请用原操作号核对', tone: 'bad' },
    };

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.helpers = {
        computed: {
            /** 空态可直接点的场景化问题卡片：优先基于当前 Gateway 真实路由与注册服务生成。 */
            wbExamples() {
                const routes = Array.isArray(this.routes) ? this.routes : [];
                const instances = Array.isArray(this.instances) ? this.instances : [];
                const firstRoute = routes.find(r => r && r.businessPrefix);
                const canaryRoute = routes.find(r => r && Array.isArray(r.targets) && r.targets.length > 1);
                const firstService = (instances[0] && instances[0].serviceName)
                    || (firstRoute && firstRoute.targets && firstRoute.targets[0] && firstRoute.targets[0].serviceName)
                    || 'order-service';
                const routePath = firstRoute ? firstRoute.businessPrefix : '/api/demo';
                const canaryPath = canaryRoute ? canaryRoute.businessPrefix : routePath;
                const canaryGroup = (canaryRoute && canaryRoute.targets[1] && canaryRoute.targets[1].group) || 'v2';
                return [
                    { tag: '流量总览', text: '网关现在 QPS、错误率和 P95 延迟怎么样？' },
                    { tag: '实例健康', text: `${firstService} 当前有几个健康实例，有没有异常摘除？` },
                    { tag: '路径排障', text: `帮我排查 ${routePath} 最近有没有慢请求或 5xx 错误` },
                    { tag: '灰度变更', text: `把 ${canaryPath} 的 ${canaryGroup} 放量到 20（生成待审批变更）` },
                ];
            },
        },

        methods: {
            wbTaskTerminal(status) {
                return TASK_TERMINAL_STATUSES.includes(status);
            },

            /** 已定型、不会再自己变化的任务：终态之外，等你补充信息的澄清点也算。 */
            wbTaskSettled(status) {
                return this.wbTaskTerminal(status) || status === 'WAITING_INPUT';
            },

            /** 任务仍可取消：还在排队或执行中；已定型或待补充的任务取消无意义。 */
            wbCanCancel(task) {
                return task && (task.status === 'PENDING' || task.status === 'RUNNING');
            },

            wbDurationText(millis) {
                if (!Number.isFinite(millis) || millis < 0) return '';
                if (millis < 1000) return Math.round(millis) + 'ms';
                const seconds = millis / 1000;
                if (seconds < 10) return seconds.toFixed(1) + 's';
                if (seconds < 60) return Math.round(seconds) + 's';
                const minutes = Math.floor(seconds / 60);
                return minutes + 'm ' + Math.round(seconds % 60) + 's';
            },

            wbDayKey(millis) {
                if (!millis) return '';
                const date = new Date(millis);
                return date.getFullYear() + '-' + (date.getMonth() + 1) + '-' + date.getDate();
            },

            wbDayLabel(millis) {
                const day = this.wbDayKey(millis);
                if (day === this.wbDayKey(Date.now())) return '今天';
                if (day === this.wbDayKey(Date.now() - 86400000)) return '昨天';
                const date = new Date(millis);
                return (date.getMonth() + 1) + '月' + date.getDate() + '日';
            },

            /** 高级上下文：只把填了的项发给服务端；时间范围要么都填要么都不填。 */
            wbRequestContext() {
                const context = this.wbContext;
                const body = {};
                const path = (context.path || '').trim();
                const service = (context.service || '').trim();
                const instance = (context.instance || '').trim();
                if (path) body.path = path;
                else if (service) body.service = service;
                else if (instance) body.instance = instance;
                const from = this.wbLocalMillis(context.from);
                const to = this.wbLocalMillis(context.to);
                if (from === null && to === null) return body;
                if (from === null || to === null || to < from) {
                    this.wbError = '时间范围要么都填、要么都不填，且结束不能早于开始。';
                    return null;
                }
                body.fromMillis = from;
                body.toMillis = to;
                return body;
            },

            wbLocalMillis(value) {
                if (!value) return null;
                const millis = new Date(value).getTime();
                return Number.isNaN(millis) ? null : millis;
            },

            wbSessionAt(session) {
                return session.lastActiveAtMillis || session.createdAtMillis || 0;
            },

            /** 步骤类型的中文名：只在后端没给 step.name 时兜底，不参与任何流程判断。 */
            wbStepTypeLabel(type) {
                return STEP_TYPE_LABELS[type] || type || '步骤';
            },

            /** 任务类型：一次执行以什么形态进行，后端 taskType 直接给出，不靠文本猜。 */
            wbTaskTypeLabel(type) {
                return TASK_TYPE_LABELS[type] || '智能问答';
            },

            wbTaskTypeBadge(type) {
                return TASK_TYPE_BADGES[type] || 'ok';
            },

            /** 只读能力的中文名：与后端 AgentCapability 一一对应，用于计划与已执行能力展示。 */
            wbCapabilityLabel(capability) {
                return CAPABILITY_LABELS[capability] || capability || '-';
            },

            wbStatusLabel(status) {
                return TASK_STATUS_LABELS[status] || status || '等待中';
            },

            wbStatusBadge(status) {
                return TASK_STATUS_BADGES[status] || 'comp';
            },

            wbIncidentStatusLabel(status) {
                return INCIDENT_STATUS_LABELS[status] || status || '未知';
            },

            wbIncidentBadge(status) {
                return INCIDENT_STATUS_BADGES[status] || 'comp';
            },

            wbOriginLabel(origin) {
                return ORIGIN_LABELS[origin] || origin || '-';
            },

            wbTargetTypeLabel(type) {
                return TARGET_TYPE_LABELS[type] || type || '未确定';
            },

            wbEvidenceTypeLabel(type) {
                return EVIDENCE_TYPE_LABELS[type] || type || '-';
            },

            wbEvidenceQualityLabel(quality) {
                return EVIDENCE_QUALITY_LABELS[quality] || '质量未知';
            },

            wbTimeRangeText(range) {
                if (!range || (!range.fromMillis && !range.toMillis)) return '默认窗口';
                return this.fmtTime(range.fromMillis) + ' ~ ' + this.fmtTime(range.toMillis);
            },

            wbConfidenceLabel(value) {
                return CONFIDENCE_LABELS[value] || value || '未标注';
            },

            wbHypothesisLabel(status) {
                return HYPOTHESIS_LABELS[status] || status || '未验证';
            },

            wbHypothesisBadge(status) {
                return HYPOTHESIS_BADGES[status] || 'comp';
            },

            wbStepTone(status) {
                return STEP_TONES[status] || 'comp';
            },

            wbActionTypeLabel(type) {
                return ACTION_TYPE_LABELS[type] || type || '变更';
            },

            wbActionStatusLabel(status) {
                return ACTION_STATUS_LABELS[status] || status || '';
            },

            /** 状态徽标色：绿=确认生效/已补偿，红=确认失败，黄=等你决定，灰=已拒绝，其余为进行中。 */
            wbActionBadge(status) {
                return ACTION_BADGES[status] || 'comp';
            },

            wbActionTarget(action) {
                if (!action) return '';
                return action.serviceName + ' · ' + (action.group ? '分组 ' + action.group : '不限分组');
            },

            /** 服务端 impact 形如「缩量：…（80 → 70）」，数字卡片上已有，只取冒号前的动作名当标签。 */
            wbActionKind(action) {
                return action && action.impact ? action.impact.split('：')[0] : '';
            },

            /**
             * 预计流量占比：审批真正要看的东西。
             * 占比由服务端按整条路由算好带过来，让批准建立在流量变化而不是抽象权重上。
             */
            wbActionShare(action) {
                if (!action || action.beforeTrafficPercent == null || action.desiredTrafficPercent == null) {
                    return null;
                }
                return {
                    from: action.beforeTrafficPercent.toFixed(1) + '%',
                    to: action.desiredTrafficPercent.toFixed(1) + '%',
                };
            },

            /** 预览只有一行且不是差异（如「预览不可用：…」「无差异」）时直接露出，这类话审批人必须看到。 */
            wbActionPreviewNote(action) {
                const lines = (action && action.preview) || [];
                return lines.length === 1 && !/^(ADDED|REMOVED|MODIFIED)\b/.test(lines[0]) ? lines[0] : '';
            },

            /**
             * 把网关差异原文还原成「分组 / 改前 / 改后」表，让审批人看到整条路由而不止被改的那一行。
             * 对不上 targets 列表 toString 格式就返回 null，模板退回展示原文。
             */
            wbActionDiffRows(action) {
                const lines = (action && action.preview) || [];
                if (lines.length !== 1) return null;
                const halves = lines[0].split(' → ');
                if (halves.length !== 2) return null;
                const parse = (text) => {
                    const map = new Map();
                    for (const m of text.matchAll(/\{serviceName=([^,}]*), group=([^,}]*), weight=(\d+)\}/g)) {
                        map.set(m[2], Number(m[3]));
                    }
                    return map;
                };
                const before = parse(halves[0]);
                const after = parse(halves[1]);
                if (!before.size && !after.size) return null;
                const share = (map, group) => {
                    const total = [...map.values()].reduce((sum, w) => sum + w, 0);
                    if (!map.has(group)) return '—';
                    const w = map.get(group);
                    return w + '（' + (total ? (w / total * 100).toFixed(1) : '0.0') + '%）';
                };
                const groups = [...new Set([...before.keys(), ...after.keys()])];
                return groups.map(group => ({
                    group,
                    label: group || '不限分组',
                    before: share(before, group),
                    after: share(after, group),
                    changed: before.get(group) !== after.get(group),
                }));
            },

            /** 请求口径：留着原始口径（权重值还是流量占比），避免事后只见换算结果说不清批的是什么。 */
            wbActionRequestText(action) {
                if (!action) return '';
                if (!action.requestedUnit) return '权重 ' + action.desiredWeight + '（未声明单位）';
                if (action.requestedUnit === 'TRAFFIC_PERCENT') return '流量占比 ' + action.requestedValue + '%';
                return '权重值 ' + action.requestedValue;
            },

            /** 卡片底部进度：只由服务端状态推出，刻意不给未确认的变更画绿勾。 */
            wbActionProgress(action) {
                if (action.status === 'FAILED') {
                    return {
                        mark: '!',
                        text: action.applyOperationId ? '已提交但确认未达成' : '提交前失败，Gateway 未被改动',
                        tone: 'bad',
                    };
                }
                const entry = ACTION_PROGRESS[action.status];
                return entry ? Object.assign({}, entry) : { mark: '○', text: '', tone: 'idle' };
            },

            wbEffectLabel(item) {
                if (!item) return '尚未安排业务效果观察';
                return EFFECT_OUTCOME_LABELS[item.outcome] || item.outcome || '等待业务效果观察';
            },

            /** 卡片角落的署名：谁提的、谁批的、什么时候——变更必须能追到人。 */
            wbActionMeta(action) {
                const parts = [];
                if (action.requestedBy) parts.push('提议 ' + action.requestedBy);
                if (action.approvedBy) parts.push('批准 ' + action.approvedBy);
                parts.push(this.fmtTime(action.updatedAtMillis));
                return parts.join(' · ');
            },

            wbStorageLabel(status) {
                if (!status || !status.persistent) return '内存模式';
                const kind = String(status.storageType || 'SQLITE').toUpperCase();
                return `${kind} 持久运行`;
            },

            wbContextSummary() {
                const ctx = this.wbContext || {};
                const parts = [];
                if (ctx.path && ctx.path.trim()) parts.push('路径 ' + ctx.path.trim());
                else if (ctx.service && ctx.service.trim()) parts.push('服务 ' + ctx.service.trim());
                else if (ctx.instance && ctx.instance.trim()) parts.push('实例 ' + ctx.instance.trim());
                if (ctx.from || ctx.to) parts.push('自定义时间窗');
                return parts.join(' · ');
            },

            wbClearContext() {
                this.wbContext = { path: '', service: '', instance: '', from: '', to: '' };
            },
        },
    };
})();
