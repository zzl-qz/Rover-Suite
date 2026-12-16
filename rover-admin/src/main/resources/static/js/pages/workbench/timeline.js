/**
 * Agent 工作台时间线与诊断视图：对话归并、调查步骤、证据卡片、变更时间线、假设与不确定性。
 */
(() => {
    const STEP_MARKS = { COMPLETED: '✓', FAILED: '!', RUNNING: '●' };
    const STEP_STATES = { COMPLETED: 'done', FAILED: 'failed', RUNNING: 'running' };

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.timeline = {
        computed: {
            /**
             * 中栏时间线：会话消息与本地回显按时间归并，再按天插入日期分隔。
             *
             * 一次提问只对应一条 Agent 回答——过程条与答案同属这条回答（模板里是同一个 turn），
             * 与主流 Agent 一样：过程收在答案上方，点开才看真实经过。
             *
             * 一个任务可能留下多条 Agent 消息（「已开始调查 X」→ 目标解析的澄清 → 最终结论），
             * 只有最后一条算回答、由它携带过程条；中间播报并入过程条，不在时间线上另起一条，
             * 否则一次提问看起来是两条回复。还没产出回答的任务自己成一条过程条。
             */
            wbTurns() {
                const tasks = {};
                Object.values(this.wbTasks).forEach((task) => { if (task) tasks[task.taskId] = task; });

                /** 每个任务的最后一条 Agent 消息：这条是回答，其余都是过程播报。 */
                const answer = {};
                this.wbMessages.forEach((message) => {
                    if (message.role !== 'AGENT' || !message.relatedTaskId || !tasks[message.relatedTaskId]) return;
                    const previous = answer[message.relatedTaskId];
                    if (!previous || (message.createdAtMillis || 0) >= (previous.createdAtMillis || 0)) {
                        answer[message.relatedTaskId] = message;
                    }
                });

                const askedAt = {};
                const turns = [];
                this.wbMessages.forEach((message) => {
                    const taskId = message.relatedTaskId;
                    if (taskId && message.role === 'USER' && askedAt[taskId] === undefined) {
                        askedAt[taskId] = message.createdAtMillis || 0;
                    }
                    if (message.role === 'AGENT' && taskId && tasks[taskId] && answer[taskId] !== message) {
                        return;
                    }
                    turns.push({
                        kind: 'message',
                        key: 'm-' + message.messageId,
                        at: message.createdAtMillis || 0,
                        // 消息经 relatedTaskId 稳定绑定任务：回答带着过程条，是同一条回复的两个部分
                        task: message.role === 'AGENT' && taskId ? (tasks[taskId] || null) : null,
                        message,
                    });
                });
                this.wbPending.forEach((item) => turns.push({
                    kind: 'message',
                    key: item.key,
                    at: item.at,
                    task: null,
                    message: { role: 'USER', content: item.content, createdAtMillis: item.at },
                }));
                Object.values(tasks).forEach((task) => {
                    if (answer[task.taskId]) return;
                    // 任务注册比用户消息落库早 1~2ms，直接按时间排会跑到提问前面；锚到那次提问之后。
                    const asked = askedAt[task.taskId];
                    turns.push({
                        kind: 'task',
                        key: 't-' + task.taskId,
                        at: asked === undefined ? (task.createdAtMillis || 0) : asked + 1,
                        task,
                        message: null,
                    });
                });
                const sorted = turns.sort((a, b) => a.at - b.at);
                const withDays = [];
                let lastDay = '';
                sorted.forEach((turn) => {
                    const day = this.wbDayKey(turn.at);
                    if (day && day !== lastDay) {
                        withDays.push({ kind: 'day', key: 'day-' + day, at: turn.at, label: this.wbDayLabel(turn.at) });
                        lastDay = day;
                    }
                    withDays.push(turn);
                });
                return withDays;
            },

            /** 当前事件下最近一次产出结论的任务，右栏「当前诊断」与「证据」都用它。 */
            wbLatestResultTask() {
                const incidentId = this.wbActiveIncident ? this.wbActiveIncident.incidentId : null;
                const tasks = Object.values(this.wbTasks)
                    .filter(task => task && task.result && (!incidentId || task.incidentId === incidentId));
                if (!tasks.length) return null;
                return tasks.reduce((best, task) => (task.createdAtMillis >= best.createdAtMillis ? task : best));
            },

            /** 需要补充信息的任务：最近的澄清提问显示在输入框上方（可能有多次提问留在会话里）。 */
            wbHint() {
                const waiting = Object.values(this.wbTasks).filter(task => task && task.clarification);
                if (!waiting.length) return null;
                return waiting.reduce((best, task) => (task.createdAtMillis >= best.createdAtMillis ? task : best))
                    .clarification;
            },
        },

        methods: {
            /**
             * 任务卡上的步骤：完全按后端上报的 steps 展示，后端没执行的阶段不凭空构造。
             */
            wbSteps(task) {
                return ((task && task.steps) || []).map((step) => ({
                    key: step.stepId,
                    label: step.name || this.wbStepTypeLabel(step.type),
                    mark: STEP_MARKS[step.status] || '○',
                    state: STEP_STATES[step.status] || 'pending',
                    status: step.status || 'PENDING',
                    title: step.error || step.outputSummary || step.inputSummary || '',
                    // 进行中的说明在 inputSummary（「正在查什么」），结束时结果说明在 outputSummary
                    detail: step.error || step.outputSummary || step.inputSummary || '',
                    duration: this.wbStepDuration(step),
                }));
            },

            /**
             * 步骤耗时：进行中按当前时刻算（靠 {@link #wbNow} 每秒推进），完成后用真实起止时刻。
             */
            wbStepDuration(step) {
                const started = Number(step && step.startedAtMillis);
                if (!Number.isFinite(started) || started <= 0) return '';
                const finished = Number(step && step.completedAtMillis);
                const end = Number.isFinite(finished) && finished > 0 ? finished : (this.wbNow || Date.now());
                return this.wbDurationText(Math.max(0, end - started));
            },

            /**
             * 当前正在做的事：取最后一个执行中步骤的说明。
             * 只认 inputSummary，不把已完成的结果 outputSummary 当成进度。
             */
            wbCurrentAction(task) {
                const steps = (task && task.steps) || [];
                const running = steps.filter(step => step.status === 'RUNNING').pop();
                if (!running) return '';
                return running.inputSummary || running.name || this.wbStepTypeLabel(running.type);
            },

            /** 当前阶段：最后一个执行中的步骤，没有就取最后上报的那一步。 */
            wbCurrentStage(task) {
                const steps = (task && task.steps) || [];
                const running = steps.filter(step => step.status === 'RUNNING').pop();
                const step = running || steps[steps.length - 1];
                if (!step) return task && task.status === 'PENDING' ? '等待执行' : '';
                return step.name || this.wbStepTypeLabel(step.type);
            },

            /** 计划步骤的执行情况：已执行的能力在计划里就地标出来，不必对照两份清单。 */
            wbPlanState(task, capability) {
                const executed = (task && task.executedCapabilities) || [];
                return executed.includes(capability) ? 'done' : 'pending';
            },

            wbPlanMark(task, capability) {
                return this.wbPlanState(task, capability) === 'done' ? '✓' : '○';
            },

            /** 已执行能力的中文清单；没有时返回空串，由模板决定是否展示这一行。 */
            wbExecutedCapabilities(task) {
                return ((task && task.executedCapabilities) || []).map(cap => this.wbCapabilityLabel(cap)).join('、');
            },

            /** 被调查对象：目标解析完成前路径为空，如实显示待解析而不是伪造一个对象。 */
            wbTargetText(task) {
                const target = task && task.target;
                if (target && target.value) return target.value;
                return (task && task.path) || '';
            },

            /** 任务卡是否展开。默认收起，只留一行进度；用户点开才看步骤和证据。 */
            wbTaskOpen(task) {
                if (!task) return false;
                return this.wbDetailOpen[task.taskId] === true;
            },

            wbRecallCards(task) {
                return (task && task.recalls) || [];
            },

            wbPickRecall(card) {
                if (!card || !card.value || this.wbSending) return;
                this.wbRecallSessionId = card.value;
                this.wbInput = card.label;
                this.wbSend();
            },

            wbToggleTask(taskId) {
                const task = this.wbTasks[taskId];
                if (!task) return;
                this.wbDetailOpen = Object.assign({}, this.wbDetailOpen, { [taskId]: !this.wbTaskOpen(task) });
            },

            /** 折叠条上的进度：有步骤在执行就直接说「正在读什么」，否则给「3/4 步」。 */
            wbTaskStepText(task) {
                const steps = this.wbSteps(task);
                if (!steps.length) return '';
                const running = steps.filter(step => step.state === 'running').pop();
                if (running) return running.detail || ('正在' + running.label + '…');
                return steps.filter(step => step.state === 'done').length + '/' + steps.length + ' 步';
            },

            wbTaskToggleHint(task) {
                return this.wbTaskOpen(task) ? '收起过程' : '查看调查过程';
            },

            /**
             * 证据的统计口径摘要：窗口秒数与样本量直接来自证据 metadata。
             * 样本不足时前端也要看得见「样本量」，否则无法判断「有没有异常」的依据够不够。
             */
            wbEvidenceScope(item) {
                const meta = (item && item.metadata) || {};
                const envelope = item && item.envelope;
                const parts = [];
                if (envelope) {
                    parts.push(this.wbEvidenceQualityLabel(envelope.qualityStatus));
                    parts.push('样本 ' + envelope.sampleCount);
                    parts.push('覆盖 ' + (envelope.coverageRange ? this.wbTimeRangeText(envelope.coverageRange) : '未声明'));
                    if (envelope.requestedRange && envelope.requestedRange.toMillis) {
                        parts.push('请求时段 ' + this.wbTimeRangeText(envelope.requestedRange));
                    }
                    const refs = envelope.resourceRefs || [];
                    refs.slice(0, 3).forEach(ref => parts.push(ref.resourceId + ' UID=' + ref.resourceUid + ' 代次=' + ref.generation));
                    if (refs.length > 3) parts.push('另有 ' + (refs.length - 3) + ' 个资源身份，见详情');
                }
                const windowSeconds = Number(meta.windowSeconds);
                if (windowSeconds > 0) parts.push('窗口 ' + windowSeconds + 's');
                else if (windowSeconds === 0 && !envelope) parts.push('时点快照');
                const sampleSize = Number(meta.sampleSize);
                if (!envelope && Number.isFinite(sampleSize) && sampleSize >= 0) parts.push('样本 ' + sampleSize);
                if (meta.routeId) parts.push('路由 ' + meta.routeId);
                if (meta.hostPort) parts.push('上游 ' + meta.hostPort);
                if (meta.component) parts.push('组件 ' + meta.component);
                return parts.join(' · ');
            },

            wbTimelineEvents(item) {
                return item && item.envelope && item.envelope.sourceId === 'rover.change-timeline'
                    && Array.isArray(item.envelope.facts.events) ? item.envelope.facts.events : [];
            },

            wbTimelineTime(event) {
                const utc = value => Number.isFinite(Number(value)) && Number(value) > 0 ? new Date(Number(value)).toISOString() : '未知';
                if (event.occurredAtMillis) return '源时间 ' + utc(event.occurredAtMillis) + '（源时钟未校准）';
                const range = event.occurrenceRange || {};
                return '观测区间 ' + utc(range.fromMillis) + ' ~ ' + utc(range.toMillis) + '（实际变更时刻未知）';
            },

            wbTimelineDescription(event) {
                const subject = event.subject || {};
                const facts = event.facts || {};
                const identity = [subject.routeId, subject.routeUid && ('UID=' + subject.routeUid + ' 代次=' + subject.generation),
                    (subject.services || []).join(', '), subject.group, subject.hostPort, subject.component].filter(Boolean).join(' · ');
                return identity + (facts.releaseId ? ' · 发布 ' + facts.releaseId + ' · 制品 ' + facts.artifact + ' · ' + facts.status
                    : ' · ' + JSON.stringify({ before: facts.before, after: facts.after }));
            },

            wbHypotheses(task) {
                return (task && task.result && task.result.hypotheses) || (task && task.plan && task.plan.assessments) || [];
            },

            /** 本次没能确认的部分：取数边界随结论一起产出，折叠状态下也要能看见提示。 */
            wbUncertainties(task) {
                return (task && task.result && task.result.limitations) || [];
            },

            /** 没能确认的部分的一句话摘要，供折叠状态直接展示，不必展开详情。 */
            wbUncertaintyText(task) {
                return this.wbUncertainties(task).join('；');
            },
        },
    };
})();
