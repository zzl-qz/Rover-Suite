/**
 * Agent 工作台任务事件流（SSE）：订阅管理、指数退避重连、增量合并、打字机泵与深度思考面板。
 */
(() => {
    /** 事件流重连退避：1s → 2s → 4s → 8s，上限 15s；收到快照即视为连接已恢复并重置。 */
    const WB_STREAM_RETRY_MIN_MILLIS = 1000;
    const WB_STREAM_RETRY_MAX_MILLIS = 15000;

    /** 打字机节奏：30ms 一拍；每拍至少补 {@link #WB_TYPE_MIN_CHARS_PER_TICK} 字，落后越多补得越快。 */
    const WB_TYPE_TICK_MILLIS = 30;
    const WB_TYPE_MIN_CHARS_PER_TICK = 2;
    /** 追赶系数：每拍补「落后字数 / 8」，保证积压时能追上而不是越拖越远。 */
    const WB_TYPE_CATCH_UP_DIVISOR = 8;

    /** 任务事件类型：事件名就是类型，数据是完整信封（eventId / type / timestampMillis / payload）。 */
    const WB_EVENT_TYPES = [
        'SNAPSHOT', 'TASK_CREATED', 'TASK_STARTED', 'STEP_STARTED', 'STEP_COMPLETED', 'STEP_FAILED',
        'EVIDENCE_ADDED', 'ANALYSIS_DELTA', 'THINKING_DELTA', 'CLARIFICATION_REQUIRED', 'TASK_COMPLETED',
        'TASK_FAILED', 'TASK_CANCELLED',
    ];

    window.RoverAdminWorkbenchParts = window.RoverAdminWorkbenchParts || {};
    window.RoverAdminWorkbenchParts.stream = {
        methods: {
            /**
             * 这条任务的解读是不是「还在写」：决定要不要闪烁光标与状态点。
             *
             * 除订阅在推之外还有第二个条件——屏幕上的字还没追上已收到的文本。少了这一条，
             * 任务定型的瞬间渲染会从半句直接跳到全文，观感上就是「整段蹦出来」。
             */
            wbIsStreaming(task) {
                if (!task) return false;
                const streamed = this.wbStreamTexts[task.taskId];
                const rendered = this.wbRenderTexts[task.taskId];
                if (typeof streamed === 'string' && typeof rendered === 'string' && rendered.length < streamed.length) {
                    return true;
                }
                return Boolean(this.wbStreaming && this.wbStreamTaskId === task.taskId);
            },

            /**
             * 订阅任务事件流：事件名是事件类型，数据是完整信封。
             *
             * 步骤、状态与解读都从这条流实时落到任务卡上，不再等下一次轮询；右栏结论与证据在
             * 终态事件后刷新一次即可。断线由 {@link #wbStreamFailed} 按指数退避重连。
             */
            wbOpenStream(taskId) {
                if (!taskId || typeof EventSource === 'undefined') return;
                this.wbDetachStream();
                const source = new EventSource('/api/agent/tasks/' + encodeURIComponent(taskId) + '/events');
                this._wbStream = source;
                this._wbStreamTaskId = taskId;
                this.wbStreamTaskId = taskId;
                this.wbStreaming = true;
                this.wbStartClock();
                WB_EVENT_TYPES.forEach((type) => {
                    source.addEventListener(type, (event) => this.wbApplyEvent(taskId, type, event));
                });
                source.onerror = () => this.wbStreamFailed(taskId);
            },

            /**
             * 每秒推进一次的时钟：让执行中步骤的耗时自己往上走。
             *
             * 没有它，耗时只在收到事件时刷新一次，看起来像卡住了；有它，「已进行 3.4s」是活的，
             * 等待期因此不像在干等。
             */
            wbStartClock() {
                if (this._wbClockTimer) return;
                this.wbNow = Date.now();
                this._wbClockTimer = setInterval(() => { this.wbNow = Date.now(); }, 1000);
            },

            wbStopClock() {
                if (!this._wbClockTimer) return;
                clearInterval(this._wbClockTimer);
                this._wbClockTimer = null;
            },

            /** 只断开当前连接与待重连定时器，不动退避计数（重连路径要用它累加）。 */
            wbDetachStream() {
                if (this._wbStreamTimer) {
                    clearTimeout(this._wbStreamTimer);
                    this._wbStreamTimer = null;
                }
                if (this._wbStream) {
                    this._wbStream.close();
                    this._wbStream = null;
                }
                this._wbStreamTaskId = '';
                this.wbStreaming = false;
                // 时钟跟着订阅走：没有订阅就不会再有「进行中」的步骤要找它计时
                this.wbStopClock();
            },

            /** 主动关闭订阅：切换会话、任务收尾与离开工作台都走这里，退避计数一并归零。 */
            wbCloseStream() {
                this.wbDetachStream();
                this._wbStreamAttempt = 0;
            },

            /**
             * 把一条任务事件落到页面上：快照覆盖全量、增量追加解读、步骤就地合并，终态收尾。
             *
             * 快照优先于增量：重连后先按快照对齐全量，再接着收增量，不重复也不遗漏。
             */
            wbApplyEvent(taskId, type, event) {
                let envelope = null;
                try {
                    envelope = JSON.parse(event.data);
                } catch (e) {
                    return;
                }
                const payload = envelope && envelope.payload;
                if (!payload) return;
                if (type === 'SNAPSHOT') {
                    // 能收到快照说明这条连接是通的：重置退避，下次断线仍从 1s 起步。
                    this._wbStreamAttempt = 0;
                    this.wbMergeTask(payload.task);
                    if (typeof payload.analysis === 'string') {
                        // 快照是补齐既有内容（首连或断线重连），直接落到渲染位，不重放一遍打字机
                        this.wbStreamTexts = Object.assign({}, this.wbStreamTexts, { [taskId]: payload.analysis });
                        this.wbRenderTexts = Object.assign({}, this.wbRenderTexts, { [taskId]: payload.analysis });
                    }
                    if (typeof payload.thinking === 'string' && payload.thinking) {
                        this.wbThinkingTexts = Object.assign({}, this.wbThinkingTexts, { [taskId]: payload.thinking });
                        this.wbRenderThinking = Object.assign({}, this.wbRenderThinking, { [taskId]: payload.thinking });
                    }
                    return;
                }
                if (type === 'THINKING_DELTA' && typeof payload.text === 'string') {
                    const current = this.wbThinkingTexts[taskId] || '';
                    this.wbThinkingTexts = Object.assign({}, this.wbThinkingTexts, { [taskId]: current + payload.text });
                    if (this.wbRenderThinking[taskId] === undefined) {
                        this.wbRenderThinking = Object.assign({}, this.wbRenderThinking, { [taskId]: '' });
                    }
                    if (!this.wbThinkingStart[taskId]) {
                        // 首个增量到达才算开始：模型排队与建连的时间不该算进「深度思考」
                        this.wbThinkingStart = Object.assign({}, this.wbThinkingStart, { [taskId]: Date.now() });
                    }
                    this.wbPumpStream();
                    return;
                }
                if (type === 'ANALYSIS_DELTA' && typeof payload.text === 'string') {
                    const current = this.wbStreamTexts[taskId] || '';
                    this.wbStreamTexts = Object.assign({}, this.wbStreamTexts, { [taskId]: current + payload.text });
                    // 首次增量时给出渲染起点：从零开始逐字长出来，正是「正在写」的观感来源
                    if (this.wbRenderTexts[taskId] === undefined) {
                        this.wbRenderTexts = Object.assign({}, this.wbRenderTexts, { [taskId]: '' });
                    }
                    this.wbMarkThinkingDone(taskId);
                    this.wbPumpStream();
                    return;
                }
                if (type === 'TASK_CREATED' || type === 'TASK_STARTED') {
                    this.wbMergeTask(Object.assign({}, this.wbTasks[taskId], { status: payload.status }));
                    return;
                }
                if (type === 'STEP_STARTED' || type === 'STEP_COMPLETED' || type === 'STEP_FAILED') {
                    this.wbMergeStep(taskId, payload.step, type);
                    // 变更计划是在对话进行中产生的：它一落库就把右栏的卡片拉出来，
                    // 不让用户等到回答收尾才知道「有一张待审批的单子」。
                    if (payload.step && payload.step.type === 'ACTION_PROPOSAL' && type !== 'STEP_STARTED') {
                        this.wbLoadActions(this.wbActiveSessionId);
                    }
                    return;
                }
                if (type === 'CLARIFICATION_REQUIRED') {
                    // 停在澄清点：任务不再产出事件，卡片上直接展示要用户补什么。
                    this.wbMergeTask(Object.assign({}, this.wbTasks[taskId], {
                        status: 'WAITING_INPUT',
                        clarification: payload.clarification,
                    }));
                    this.wbFinishStream();
                    return;
                }
                if (type === 'TASK_FAILED') {
                    this.wbMergeTask(Object.assign({}, this.wbTasks[taskId], {
                        status: 'FAILED',
                        error: payload.error,
                    }));
                    this.wbFinishStream();
                    return;
                }
                if (type === 'TASK_COMPLETED' || type === 'TASK_CANCELLED') {
                    this.wbMergeTask(Object.assign({}, this.wbTasks[taskId], { status: payload.status }));
                    this.wbFinishStream();
                }
                // EVIDENCE_ADDED 紧随 TASK_COMPLETED：证据与结论在同一份快照里，收尾时一次取齐。
            },

            /** 任务卡上的最小合并：只替换这一条任务，其它任务不动。 */
            wbMergeTask(task) {
                if (!task || !task.taskId) return;
                this.wbTasks = Object.assign({}, this.wbTasks, { [task.taskId]: task });
            },

            /** 把事件里的步骤合并进任务卡：同一 stepId 就地覆盖，同一阶段不会出现两行。 */
            wbMergeStep(taskId, step, type) {
                if (!step) return;
                const task = this.wbTasks[taskId];
                if (!task) return;
                const steps = (task.steps || []).filter(item => item.stepId !== step.stepId);
                steps.push(step);
                this.wbMergeTask(Object.assign({}, task, {
                    steps,
                    status: task.status === 'PENDING' ? 'RUNNING' : task.status,
                    currentStage: step.type || task.currentStage,
                }));
            },

            /**
             * 流断开或超时：先取一次任务快照对齐，任务仍在执行时按指数退避重连。
             *
             * 不立即重连也不轮询替代：EventSource 默认会自己重连，那样会在服务端故障时打成一串请求，
             * 这里改为显式退避（1s → 2s → 4s → 8s，上限 15s），收到快照即视为恢复。
             */
            wbStreamFailed(taskId) {
                const sessionId = this.wbActiveSessionId;
                if (!sessionId || this._wbStreamTaskId !== taskId) return;
                this.wbDetachStream();
                this.wbReloadTask(taskId).then((task) => {
                    if (!task || this.wbActiveSessionId !== sessionId || this.wbTaskSettled(task.status)) return;
                    const attempt = (this._wbStreamAttempt || 0) + 1;
                    this._wbStreamAttempt = attempt;
                    const delay = Math.min(WB_STREAM_RETRY_MIN_MILLIS * Math.pow(2, attempt - 1),
                        WB_STREAM_RETRY_MAX_MILLIS);
                    this._wbStreamTimer = setTimeout(() => {
                        this._wbStreamTimer = null;
                        if (this.wbActiveSessionId === sessionId) this.wbOpenStream(taskId);
                    }, delay);
                }).catch(() => { /* 快照都取不到：等下一次兜底轮询或用户手动刷新 */ });
            },

            /** 任务收尾：断开订阅，重新取一次聚合视图，让结论、证据与事件状态一起跟上。 */
            wbFinishStream() {
                const sessionId = this.wbActiveSessionId;
                this.wbCloseStream();
                this.wbLoadSessions();
                if (sessionId) this.wbLoadSession(sessionId);
            },

            /**
             * 回答正文：一次提问只对应这一个气泡，里面就是模型（或规则）产出的那段话。
             *
             * 生成中优先显示流式增量、边推边出；定型后以任务结论为准，最后才退回这条 Agent 回复本身。
             * 「已继续调查…」这类受理播报属于过程，不是答案——它只在结论还没落到时间线上时临时兜底。
             */
            wbAnswerText(turn) {
                const task = turn && turn.task;
                if (task) {
                    const streamed = this.wbStreamTexts[task.taskId];
                    const rendered = this.wbRenderTexts[task.taskId];
                    // 打字机还没追上就以进度为准：任务定型也不会让正文从半句跳成全文
                    if (typeof streamed === 'string' && typeof rendered === 'string' && rendered.length < streamed.length) {
                        return rendered;
                    }
                }
                if (task && this.wbIsStreaming(task)) {
                    const streamed = this.wbStreamTexts[task.taskId];
                    if (streamed) return streamed;
                }
                const analysis = task && task.result && task.result.aiAnalysis;
                return analysis || (turn.message && turn.message.content) || '';
            },

            /**
             * 打字机泵：把「已收到的文本」逐拍补进「已渲染的文本」。
             *
             * 上游是逐 token 流时落后量很小，每拍补几个字，屏幕上是匀速书写；
             * 上游一帧吐一大段（或重连补快照）时落后量大，按比例多补，很快追上但仍是长出来的。
             * 全部追平后停泵，不留空转的定时器。
             */
            wbPumpStream() {
                if (this._wbTypeTimer) return;
                this._wbTypeTimer = setInterval(() => {
                    const answer = this.wbAdvance(this.wbStreamTexts, this.wbRenderTexts);
                    const thinking = this.wbAdvance(this.wbThinkingTexts, this.wbRenderThinking);
                    if (answer) this.wbRenderTexts = answer;
                    if (thinking) this.wbRenderThinking = thinking;
                    if (!answer && !thinking && !this.wbStreaming) this.wbStopPump();
                }, WB_TYPE_TICK_MILLIS);
            },

            /**
             * 把一批目标文本各自向前推一拍：答案与思考共用同一套节奏，只是落在不同的渲染位上。
             *
             * 没有变化时返回 null——泵据此判断是否已经追平，可以停下来。
             */
            wbAdvance(targets, rendered) {
                let changed = false;
                const next = Object.assign({}, rendered);
                Object.keys(targets).forEach((key) => {
                    const full = targets[key] || '';
                    const current = next[key] || '';
                    if (current === full) return;
                    // 目标文本被更短的快照覆盖（重连补齐）时以目标为准，只减不增
                    if (current.length > full.length) {
                        next[key] = full;
                        changed = true;
                        return;
                    }
                    const lag = full.length - current.length;
                    const step = Math.max(WB_TYPE_MIN_CHARS_PER_TICK, Math.ceil(lag / WB_TYPE_CATCH_UP_DIVISOR));
                    next[key] = full.slice(0, current.length + step);
                    changed = true;
                });
                return changed ? next : null;
            },

            wbStopPump() {
                if (!this._wbTypeTimer) return;
                clearInterval(this._wbTypeTimer);
                this._wbTypeTimer = null;
            },

            /** 思考正文：同样是「追平前以渲染进度为准」。 */
            wbThinkingText(task) {
                if (!task) return '';
                const full = this.wbThinkingTexts[task.taskId] || '';
                const rendered = this.wbRenderThinking[task.taskId];
                return typeof rendered === 'string' && rendered.length < full.length ? rendered : full;
            },

            /** 是否仍在思考：有思考内容，且答案还没开始产出、任务也还没定型。 */
            wbThinkingLive(task) {
                if (!task || !this.wbThinkingTexts[task.taskId]) return false;
                return !this.wbThinkingEnd[task.taskId] && !this.wbTaskSettled(task.status);
            },

            /** 思考面板标题：进行中报「正在深度思考」，结束后给出实际用时。 */
            wbThinkingLabel(task) {
                const used = this.wbThinkingDuration(task && task.taskId);
                if (this.wbThinkingLive(task)) {
                    return used ? '正在深度思考 · ' + used : '正在深度思考';
                }
                return used ? '已深度思考 · 用时 ' + used : '已深度思考';
            },

            /** 思考用时：进行中按当前时刻算（靠每秒时钟推进），结束后取固定的首尾差。 */
            wbThinkingDuration(taskId) {
                const start = this.wbThinkingStart[taskId];
                if (!start) return '';
                const end = this.wbThinkingEnd[taskId] || this.wbNow || Date.now();
                return this.wbDurationText(Math.max(0, end - start));
            },

            /**
             * 思考面板是否展开：思考中默认展开（这时它就是主要内容），出答案后收拢成一行，把位置让给正文。
             * 用户手动开合过就听用户的，不跟自动策略较劲。
             */
            wbThinkOpen(task) {
                if (!task) return false;
                const manual = this.wbThinkManual[task.taskId];
                return manual !== undefined ? manual : this.wbThinkingLive(task);
            },

            wbToggleThink(taskId) {
                const task = this.wbTasks[taskId];
                if (!task) return;
                this.wbThinkManual = Object.assign({}, this.wbThinkManual, { [taskId]: !this.wbThinkOpen(task) });
            },

            /** 答案开始产出即视为「思考结束」：用时只算到这一刻，之后是正文生成的时间。 */
            wbMarkThinkingDone(taskId) {
                if (this.wbThinkingStart[taskId] && !this.wbThinkingEnd[taskId]) {
                    this.wbThinkingEnd = Object.assign({}, this.wbThinkingEnd, { [taskId]: Date.now() });
                }
            },

            /**
             * 让正在生成的思考面板跟到底部：思考面板是独立滚动容器，新内容超出可视区后自动跟随。
             */
            wbFollowThinking() {
                this.$nextTick(() => {
                    const root = this.$el;
                    if (!root || !root.querySelectorAll) return;
                    root.querySelectorAll('.wb-think-body.live').forEach((el) => {
                        el.scrollTop = el.scrollHeight;
                    });
                });
            },
        },
    };
})();
