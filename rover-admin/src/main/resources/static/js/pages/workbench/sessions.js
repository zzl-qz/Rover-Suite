/**
 * Agent 工作台会话与对话交互：会话分组/切换、聚合加载、兜底轮询、发问与滚动跟随。
 */
(() => {
    /** 聚合接口一次取回的任务条数：更早的历史任务不在时间线里，避免把整个会话搬进页面。 */
    const WB_TASK_LIMIT = 50;

    function resetConversationState(vm) {
        vm.wbSession = null;
        vm.wbMessages = [];
        vm.wbActiveIncident = null;
        vm.wbIncidents = {};
        vm.wbStopPump();
        vm.wbTasks = {};
        vm.wbStreamTexts = {};
        vm.wbRenderTexts = {};
        vm.wbThinkingTexts = {};
        vm.wbRenderThinking = {};
        vm.wbThinkingStart = {};
        vm.wbThinkingEnd = {};
        vm.wbThinkManual = {};
        vm.wbPending = [];
        vm._wbLoadedSessionId = '';
    }

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.sessions = {
        computed: {
            /** 左栏分组：今天 / 昨天 / 更早，组内按最近活动倒序。 */
            wbSessionGroups() {
                const startOfToday = new Date();
                startOfToday.setHours(0, 0, 0, 0);
                const todayStart = startOfToday.getTime();
                const groups = [
                    { key: 'today', label: '今天', items: [] },
                    { key: 'yesterday', label: '昨天', items: [] },
                    { key: 'earlier', label: '更早', items: [] },
                ];
                const keyword = String(this.wbSessionSearch || '').trim().toLowerCase();
                const sorted = [...this.wbSessions]
                    .filter((s) => {
                        if (!keyword) return true;
                        const text = `${s.title || ''} ${s.sessionId || ''}`.toLowerCase();
                        return text.includes(keyword);
                    })
                    .sort((a, b) => this.wbSessionAt(b) - this.wbSessionAt(a));
                sorted.forEach((session) => {
                    const at = this.wbSessionAt(session);
                    if (at >= todayStart) groups[0].items.push(session);
                    else if (at >= todayStart - 86400000) groups[1].items.push(session);
                    else groups[2].items.push(session);
                });
                return groups.filter(group => group.items.length);
            },

            /**
             * 聊天窗头部状态：受理 / 生成解读 / 调查中 / 在线。
             *
             * 依据就是页面上已有的三份事实（提交中、事件流在推、有任务没定型），不另做一套判断。
             */
            wbAgentState() {
                if (this.wbSending) return { label: '正在受理…', tone: 'busy' };
                const active = Object.values(this.wbTasks)
                    .filter(task => task && !this.wbTaskSettled(task.status))
                    .sort((a, b) => (b.createdAtMillis || 0) - (a.createdAtMillis || 0))[0];
                if (active) {
                    // 有步骤在执行就直接说正在做什么，取不到才退回泛化措辞
                    return { label: this.wbCurrentAction(active) || '调查中…', tone: 'busy' };
                }
                if (this.wbStreaming) return { label: '正在生成解读…', tone: 'busy' };
                return { label: '在线 · 就绪', tone: 'ok' };
            },
        },

        methods: {
            /** 进入工作台时调用：拉会话列表，必要时选中最近的会话，并预热模型/路由/实例上下文。 */
            async wbRefresh() {
                if (typeof this.fetchModelConfig === 'function' && !this.modelConfig) this.fetchModelConfig();
                if (typeof this.fetchRoutes === 'function' && !(this.routes && this.routes.length)) this.fetchRoutes();
                if (typeof this.fetchInstances === 'function' && !(this.instances && this.instances.length)) this.fetchInstances();
                await this.wbLoadOperatorState();
                await this.wbLoadSessions();
                const current = this.wbSessions.find(s => s.sessionId === this.wbActiveSessionId);
                if (current) {
                    await this.wbLoadSession(current.sessionId);
                    return;
                }
                this.wbCloseStream();
                this.wbActiveSessionId = '';
                resetConversationState(this);
            },

            async wbLoadSessions() {
                try {
                    this.wbSessions = (await RoverAdminApi.api('/api/agent/sessions')) || [];
                } catch (e) {
                    this.wbError = '加载会话列表失败：' + e.message;
                }
            },

            /** 开一个空会话并返回 sessionId；左侧「新建会话」与「没有会话时直接提问」共用。 */
            async wbCreateSession() {
                const session = await RoverAdminApi.api('/api/agent/sessions', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: '{}',
                });
                if (!session || !session.sessionId) throw new Error('服务端未返回会话 ID');
                return session.sessionId;
            },

            async wbNewSession() {
                if (this.wbSending) return;
                try {
                    const sessionId = await this.wbCreateSession();
                    await this.wbLoadSessions();
                    await this.wbSwitchSession(sessionId);
                    this.wbError = null;
                } catch (e) {
                    this.wbError = '新建会话失败：' + e.message;
                }
            },

            async wbSwitchSession(sessionId) {
                if (!sessionId || sessionId === this.wbActiveSessionId) return;
                this.wbCloseStream();
                this.wbActiveSessionId = sessionId;
                resetConversationState(this);
                // 变更记录属于会话：切会话先把上一场的卡片清掉，再拉新会话自己的记录
                this.wbActions = [];
                this.wbConfigActions = [];
                this.wbEffectVerifications = {};
                this.wbActionBusy = {};
                this.wbActionError = {};
                this.wbPlanEdits = {};
                this.wbDetailOpen = {};
                this.wbError = null;
                await this.wbLoadSession(sessionId);
            },

            /**
             * 载入一个会话的展示数据：一次聚合取齐会话、对话、事件与最近任务。
             *
             * 之前是「会话详情 → 逐个事件 → 逐个任务」的 N+1 请求，随历史增长会越来越慢；
             * 聚合接口同时给出事件列表与最近若干条任务，中栏时间线与右栏事实都从这一份数据来。
             */
            async wbLoadSession(sessionId) {
                if (!sessionId) return;
                this.wbLoading = true;
                try {
                    const workspace = await RoverAdminApi.api('/api/agent/sessions/' + encodeURIComponent(sessionId)
                        + '/workspace?limit=' + WB_TASK_LIMIT);
                    if (this.wbActiveSessionId !== sessionId) return;
                    this.wbSession = workspace.session || null;
                    this.wbMessages = workspace.messages || [];
                    this.wbActiveIncident = workspace.activeIncident || null;
                    const incidents = {};
                    (workspace.incidents || []).forEach((incident) => { incidents[incident.incidentId] = incident; });
                    if (this.wbActiveIncident) incidents[this.wbActiveIncident.incidentId] = this.wbActiveIncident;
                    this.wbIncidents = incidents;
                    const tasks = {};
                    (workspace.tasks || []).forEach((task) => { tasks[task.taskId] = task; });
                    this.wbTasks = tasks;
                    // 变更记录与对话一起对齐：任务刚结束的时候，正是新提议出现的时候。
                    // 不 await：它只影响右栏一张卡，不该拖慢对话与任务卡的渲染。
                    this.wbLoadActions(sessionId);
                    this.wbError = null;
                    // 切到别的会话（含首次载入）直接落到底部；同一会话的刷新则尊重用户当前的阅读位置。
                    const switched = this._wbLoadedSessionId !== sessionId;
                    this._wbLoadedSessionId = sessionId;
                    if (switched) {
                        this.wbAtBottom = true;
                        this.wbScrollDown(true);
                    } else {
                        this.wbScrollDown(false);
                    }
                    this.wbFollowRunningTask();
                } catch (e) {
                    if (this.wbActiveSessionId === sessionId) {
                        this.wbError = '加载会话失败：' + e.message;
                    }
                } finally {
                    this.wbLoading = false;
                }
            },

            /** 取一次任务快照：断线对齐、终态收尾与 409 复用已有任务卡都靠它。 */
            async wbReloadTask(taskId) {
                const task = await RoverAdminApi.api('/api/agent/tasks/' + encodeURIComponent(taskId))
                    .catch(() => null);
                if (task) this.wbMergeTask(task);
                return task;
            },

            /** 载入会话后自动接上在跑任务的事件流：刷新页面、切回会话都能继续实时看进度。 */
            wbFollowRunningTask() {
                // 已连上、或正在退避等待重连时不重复开流：否则每次兜底轮询都会把退避冲掉。
                if (this._wbStream || this._wbStreamTimer || typeof EventSource === 'undefined') return;
                const running = Object.values(this.wbTasks)
                    .filter(task => task && !this.wbTaskSettled(task.status))
                    .sort((a, b) => b.createdAtMillis - a.createdAtMillis);
                if (running.length) this.wbOpenStream(running[0].taskId);
            },

            /**
             * 轮询兜底：SSE 正常时不轮询，只在「首次打开 / 刷新 / 断线 / 超时 / 后台标签恢复」时取一次快照。
             *
             * 任务状态、步骤与解读都已由任务事件流实时推送，固定 3 秒轮询全部在跑任务只是多余的观察税。
             */
            async wbPollSession() {
                this.wbLoadOperatorState();
                if (!this.wbActiveSessionId || this._wbStream) return;
                const ids = Object.values(this.wbTasks)
                    .filter(task => task && !this.wbTaskSettled(task.status))
                    .map(task => task.taskId);
                if (!ids.length) return;
                const fetched = await Promise.all(ids.map(taskId =>
                    RoverAdminApi.api('/api/agent/tasks/' + encodeURIComponent(taskId)).catch(() => null)));
                const tasks = Object.assign({}, this.wbTasks);
                let justFinished = false;
                fetched.filter(Boolean).forEach((task) => {
                    const previous = tasks[task.taskId];
                    if (previous && !this.wbTaskTerminal(previous.status) && this.wbTaskTerminal(task.status)) {
                        justFinished = true;
                    }
                    tasks[task.taskId] = task;
                });
                this.wbTasks = tasks;
                // 任务刚结束：事件摘要与当前结论在服务端已更新，重新载入才能让右栏跟上。
                if (justFinished && this.wbActiveSessionId) await this.wbLoadSession(this.wbActiveSessionId);
                else this.wbFollowRunningTask();
            },

            async wbSend() {
                const message = (this.wbInput || '').trim();
                if (!message || this.wbSending) return;
                const extra = this.wbRequestContext();
                if (extra === null) return;
                if (this.wbRecallSessionId) extra.recallSessionId = this.wbRecallSessionId;
                this.wbRecallSessionId = '';
                this.wbSending = true;
                this.wbError = null;
                this.wbInput = '';
                const pending = {
                    key: 'p-' + Date.now() + '-' + Math.random().toString(36).slice(2, 7),
                    content: message,
                    at: Date.now(),
                };
                this.wbPending = [...this.wbPending, pending];
                this.wbAtBottom = true;
                this.wbScrollDown(true);
                try {
                    // 没有会话时直接提问：先开一个空会话再发，主入口就是这一个输入框。
                    let sessionId = this.wbActiveSessionId;
                    if (!sessionId) {
                        sessionId = await this.wbCreateSession();
                        this.wbActiveSessionId = sessionId;
                        this.wbScrollDown(true);
                    }
                    // 202 只给任务句柄：目标解析与调查在 Agent Worker 里，进度靠任务事件流观察。
                    const response = await RoverAdminApi.api(
                        '/api/agent/sessions/' + encodeURIComponent(sessionId) + '/messages',
                        {
                            method: 'POST',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify(Object.assign({ message }, extra)),
                        });
                    this.wbDropPending(pending.key);
                    await this.wbLoadSession(sessionId);
                    this.wbLoadSessions();
                    if (response && response.taskId) this.wbOpenStream(response.taskId);
                } catch (e) {
                    this.wbDropPending(pending.key);
                    // 没发出去就把内容还回输入框：用户不必重新打一遍（已经在打新内容时不覆盖）。
                    if (!this.wbInput.trim()) this.wbInput = message;
                    if (e.status === 409) {
                        // 同会话已有执行中的任务：复用那张任务卡并接上它的事件流，而不是再开一张。
                        this.wbError = e.message;
                        const runningTaskId = e.body && e.body.taskId;
                        if (runningTaskId) {
                            await this.wbReloadTask(runningTaskId);
                            this.wbOpenStream(runningTaskId);
                        }
                    } else {
                        this.wbError = '提问失败：' + e.message;
                    }
                } finally {
                    this.wbSending = false;
                    this.wbFocusInput();
                }
            },

            /** 去掉本地回显：服务端已受理（或明确失败）后，它就该从时间线上消失。 */
            wbDropPending(key) {
                this.wbPending = this.wbPending.filter(item => item.key !== key);
            },

            /** 取消一个仍在执行中的任务：协作式——标记取消并中断执行线程，结论不会再产出。 */
            async wbCancelTask(task) {
                if (!task || !this.wbCanCancel(task)) return;
                task._cancelling = true;
                try {
                    await RoverAdminApi.api(
                        '/api/agent/tasks/' + encodeURIComponent(task.taskId) + '/cancel',
                        { method: 'POST' });
                    await this.wbReloadTask(task.taskId);
                } catch (e) {
                    this.wbError = '取消失败：' + (e && e.message ? e.message : e);
                } finally {
                    task._cancelling = false;
                }
            },

            /** Enter 发送、Shift+Enter 换行；输入法组合中的 Enter 是在选词，不能当发送。 */
            wbOnKeydown(event) {
                if (event.key !== 'Enter' || event.shiftKey || event.isComposing || event.keyCode === 229) return;
                event.preventDefault();
                this.wbSend();
            },

            /** 示例问题只填入输入框，发不发由用户决定——点了就发会剥夺改词的机会。 */
            wbUseExample(text) {
                this.wbInput = text;
                this.wbFocusInput();
            },

            wbFocusInput() {
                this.$nextTick(() => {
                    const el = this.$refs.wbInputEl;
                    if (el) el.focus();
                });
            },

            /**
             * IM 式滚动：只在用户本来就贴着底部时跟随新内容。
             * 往上翻历史时新消息不打断阅读；主动发消息与切换会话则强制落到底部。
             */
            wbOnScroll() {
                const el = this.$refs.wbBody;
                if (!el) return;
                this.wbAtBottom = el.scrollHeight - el.scrollTop - el.clientHeight < 80;
            },

            wbScrollDown(force) {
                this.$nextTick(() => {
                    const el = this.$refs.wbBody;
                    // 默认视为贴在底部：首次渲染与切换会话都能直接看到最新内容。
                    if (!el || (!force && !this.wbAtBottom)) return;
                    el.scrollTop = el.scrollHeight;
                    this.wbAtBottom = true;
                });
            },

            /** 「回到最新」：翻完历史一键落回底部，并把自动跟随重新打开。 */
            wbJumpToLatest() {
                this.wbAtBottom = true;
                this.wbScrollDown(true);
            },

            async wbCopySessionId() {
                const id = this.wbSession && this.wbSession.sessionId;
                if (!id) return;
                try {
                    if (typeof navigator !== 'undefined' && navigator.clipboard && navigator.clipboard.writeText) {
                        await navigator.clipboard.writeText(id);
                    }
                    if (typeof this.toast === 'function') this.toast('success', '已复制会话 ID：' + id.slice(0, 8));
                } catch (e) {
                    if (typeof this.toast === 'function') this.toast('error', '复制会话 ID 失败');
                }
            },

            wbStartRename(session) {
                if (!session || !session.sessionId || this.wbSessionBusyId) return;
                this.wbRenamingSessionId = session.sessionId;
                this.wbRenameTitle = session.title || '';
                this.$nextTick(() => {
                    const input = this.$refs.wbRenameInput;
                    const el = Array.isArray(input) ? input[0] : input;
                    if (el && typeof el.focus === 'function') { el.focus(); if (el.select) el.select(); }
                });
            },

            wbCancelRename() {
                this.wbRenamingSessionId = '';
                this.wbRenameTitle = '';
            },

            async wbCommitRename(session) {
                if (!session || this.wbRenamingSessionId !== session.sessionId || this.wbSessionBusyId) return;
                const title = String(this.wbRenameTitle || '').trim();
                if (!title) { this.wbError = '会话标题不能为空。'; return; }
                if (title.length > 60) { this.wbError = '会话标题不能超过 60 个字符。'; return; }
                this.wbSessionBusyId = session.sessionId;
                this.wbError = null;
                try {
                    const updated = await RoverAdminApi.api(
                        '/api/agent/sessions/' + encodeURIComponent(session.sessionId),
                        { method: 'PATCH', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ title }) });
                    const nextTitle = (updated && updated.title) || title;
                    this.wbSessions = this.wbSessions.map(s => (s.sessionId === session.sessionId ? Object.assign({}, s, { title: nextTitle }) : s));
                    if (this.wbSession && this.wbSession.sessionId === session.sessionId) {
                        this.wbSession = Object.assign({}, this.wbSession, { title: nextTitle });
                    }
                    this.wbCancelRename();
                    if (typeof this.toast === 'function') this.toast('success', '会话已重命名');
                } catch (e) {
                    const msg = (e && e.message) || '重命名会话失败';
                    this.wbError = msg;
                    if (typeof this.toast === 'function') this.toast('error', msg);
                } finally {
                    this.wbSessionBusyId = '';
                }
            },

            async wbDeleteSession(session) {
                if (!session || !session.sessionId || this.wbSessionBusyId) return;
                if (typeof confirm === 'function' && !confirm(`确定删除会话「${session.title || session.sessionId.slice(0, 8)}」吗？删除后无法恢复。`)) return;
                this.wbSessionBusyId = session.sessionId;
                this.wbError = null;
                try {
                    await RoverAdminApi.api('/api/agent/sessions/' + encodeURIComponent(session.sessionId), { method: 'DELETE' });
                    if (this.wbRenamingSessionId === session.sessionId) this.wbCancelRename();
                    this.wbSessions = this.wbSessions.filter(s => s.sessionId !== session.sessionId);
                    if (this.wbActiveSessionId === session.sessionId) {
                        this.wbCloseStream();
                        this.wbActiveSessionId = '';
                        resetConversationState(this);
                        this.wbActions = [];
                        this.wbConfigActions = [];
                        this.wbEffectVerifications = {};
                    }
                    if (typeof this.toast === 'function') this.toast('success', '会话已删除');
                } catch (e) {
                    const msg = (e && e.message) || '删除会话失败';
                    this.wbError = msg;
                    if (typeof this.toast === 'function') this.toast('error', msg);
                } finally {
                    this.wbSessionBusyId = '';
                }
            },
        },
    };
})();
