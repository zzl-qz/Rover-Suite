/**
 * Agent 工作台主入口：把「一次路径诊断」升级成带会话上下文的连续调查。
 *
 * 三栏：左栏会话列表（原话与调查过程落在记录库），中栏对话与调查进度，右栏当前事件上下文。
 * 数据来源分两条：会话展示数据一次取自聚合接口 workspace（会话 + 对话 + 事件 + 最近任务），
 * 任务卡上的步骤、状态与解读由「任务事件流」实时推送——轮询只做断线、刷新与后台恢复时的兜底。
 *
 * 模块拆分（均同步挂载在 {@code window.RoverAdminWorkbenchParts}）：
 * - {@code workbench/helpers.js}：纯函数、文案/徽标映射、时间与上下文解析、变更差异展示
 * - {@code workbench/stream.js}：SSE 事件流、指数退避重连、打字机泵与深度思考面板
 * - {@code workbench/sessions.js}：会话列表分组、切换、聚合加载、发问与滚动跟随
 * - {@code workbench/timeline.js}：对话时间线归并、调查步骤、证据卡片、变更时间线与假设
 * - {@code workbench/approvals.js}：会话变更审批、计划修订、配置提案与效果验证
 * - {@code workbench/operations.js}：操作员权限、停写/双人恢复、独立对账、预授权策略与影子认证
 */
(() => {
    const PART_ORDER = ['helpers', 'stream', 'sessions', 'timeline', 'approvals', 'operations'];
    const parts = window.RoverAdminWorkbenchParts || {};

    function mergeSection(section) {
        const merged = {};
        PART_ORDER.forEach((name) => {
            const part = parts[name];
            if (part && part[section]) {
                Object.assign(merged, part[section]);
            }
        });
        return merged;
    }

    window.RoverAdminPages = window.RoverAdminPages || {};
    window.RoverAdminPages.workbench = {
        data() {
            return {
                wbSessions: [],
                wbSessionSearch: '',
                wbRenamingSessionId: '',
                wbRenameTitle: '',
                wbSessionBusyId: '',
                wbSideTab: 'inspect',
                wbSideOpen: true,
                wbActiveSessionId: '',
                wbSession: null,
                wbMessages: [],
                wbActiveIncident: null,
                wbIncidents: {},
                wbTasks: {},
                wbError: null,
                wbLoading: false,
                wbInput: '',
                wbContext: { path: '', service: '', instance: '', from: '', to: '' },
                wbContextOpen: false,
                wbSending: false,
                /** 点旧对话卡片时带上的会话 ID，只对这一次发送有效。 */
                wbRecallSessionId: '',
                /** 本地回显的用户消息：服务端受理前先显示出来，IM 的手感是「发出去就立刻看到」。 */
                wbPending: [],
                wbDetailOpen: {},
                wbStreamTaskId: '',
                /** 流式增量的完整目标文本（服务端推多少就是多少，不在渲染层做裁剪）。 */
                wbStreamTexts: {},
                /**
                 * 已渲染到屏幕的文本：目标文本先落这里，再由打字机逐字追上。
                 * 拆成目标与进度之后，无论上游是逐字流还是整段到达，屏幕上的字都是匀速长出来的。
                 */
                wbRenderTexts: {},
                /** 模型思考文本：与答案同构的两份，各自走打字机，互不干扰。 */
                wbThinkingTexts: {},
                wbRenderThinking: {},
                /** 思考用时的起止时刻：首条思考增量到首条答案增量之间，就是这次「深度思考」花掉的时间。 */
                wbThinkingStart: {},
                wbThinkingEnd: {},
                /** 用户手动开合过思考面板的标记：手动优先，没动过则「思考中展开、出答案收拢」。 */
                wbThinkManual: {},
                wbStreaming: false,
                /** 每秒推进一次的时钟：让「进行中」的步骤耗时与思考用时自己往上走，不必等下一个事件。 */
                wbNow: 0,
                /** 视图是否贴着对话底部：决定自动跟随，以及要不要显示「回到最新」。 */
                wbAtBottom: true,
                /** 当前会话的变更记录（新的在前）：待审批、执行结果与回滚都从服务端读回来。 */
                wbActions: [],
                wbConfigActions: [],
                wbEffectVerifications: {},
                wbOperatorPermissions: [],
                wbAutoPolicies: [],
                wbAutoCandidates: [],
                wbAutonomyHealth: null,
                wbAutoRouteId: '',
                wbAutoTargetKey: '',
                wbAutoPolicyBusy: false,
                wbAutoPolicyError: '',
                wbAutoMaxBefore: 5,
                wbAutoMaxShift: 5,
                wbAutoMaxCumulative: 10,
                wbShadowCandidates: [],
                wbCertifications: [],
                wbCertificationBusy: false,
                wbCertificationError: '',
                wbOperationsStatus: null,
                wbReconciliationQueue: [],
                wbOperationBusy: false,
                wbOperationMessage: '',
                /** 服务端实时计算的执行/补偿审批进度。 */
                wbApprovalProgress: {},
                wbCompensationEligible: [],
                /** 每条变更正在进行的操作（approve / reject / rollback / resolve）：用来禁用按钮，避免连点。 */
                wbActionBusy: {},
                /** 每条变更最近一次操作失败的原因：服务端拒绝（409/404）时显示在卡片里，而不是整页报错。 */
                wbActionError: {},
                /** 修改仅登记新版本，旧计划继续作为历史记录展示。 */
                wbPlanEdits: {},
            };
        },

        computed: mergeSection('computed'),

        /**
         * 对话是一扇滚动窗口：新消息、新步骤与流式增量都要把视图带到底部。
         * 跟随发生在「用户本来就贴着底部」时；往上翻历史时新内容不打扰阅读，与 IM 一致。
         */
        watch: {
            wbTurns() { this.wbScrollDown(false); },
            wbStreamTexts() { this.wbScrollDown(false); },
            // 打字机每推进一拍都可能长出新行：跟随滚动要挂在渲染进度上，
            // 挂在目标文本上会在「还没写到那里」时提前把视图拉到底。
            wbRenderTexts() { this.wbScrollDown(false); },
            wbRenderThinking() { this.wbFollowThinking(); },
        },

        methods: mergeSection('methods'),
    };
})();
