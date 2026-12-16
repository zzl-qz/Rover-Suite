/** 跨页共用：导航、探活、toast、格式化、切页刷新。 */
window.RoverAdminPages = window.RoverAdminPages || {};
window.RoverAdminPages.shared = {
    data() {
        const ICONS = RoverAdminIcons.ICONS;
        return {
            page: 'dashboard',
            mobileNavOpen: false,
            livePaused: false,
            passwordModalOpen: false,
            passwordSaving: false,
            passwordError: '',
            passwordForm: { currentPassword: '', newPassword: '', confirmPassword: '' },
            nav: [
                { id: 'dashboard', label: '仪表盘', group: '观测与诊断', icon: ICONS.dashboard },
                { id: 'metrics', label: '指标诊断', group: '观测与诊断', icon: ICONS.metrics },
                { id: 'traces', label: '请求追踪', group: '观测与诊断', icon: ICONS.traces },
                { id: 'events', label: '最近事件', group: '观测与诊断', icon: ICONS.events },
                { id: 'routes', label: '路由管理', group: '流量与治理', icon: ICONS.routes },
                { id: 'plugins', label: '插件中心', group: '流量与治理', icon: ICONS.plugins },
                { id: 'instances', label: '实例管理', group: '流量与治理', icon: ICONS.instances },
                { id: 'workbench', label: 'Agent 工作台', group: '智能与系统', icon: ICONS.workbench },
                { id: 'configs', label: '配置管理', group: '智能与系统', icon: ICONS.configs },
                { id: 'model', label: '模型配置', group: '智能与系统', icon: ICONS.model },
            ],
            loading: false,
            updatedAt: 0,
            envOpen: true,
            discoveryType: 'UNKNOWN',
            status: { gateway: null, nameserver: null },
            auth: null,
            metricsError: null,
            selfcheck: null,
            toasts: [],
            toastSeq: 0,
            liveTimer: null,
            overviewTimer: null,
            pageTimer: null,
        };
    },

    computed: {
        navGroups() {
            const groups = [];
            const byName = new Map();
            for (const item of this.nav) {
                const name = item.group || '导航';
                if (!byName.has(name)) {
                    const entry = { name, items: [] };
                    byName.set(name, entry);
                    groups.push(entry);
                }
                byName.get(name).items.push(item);
            }
            return groups;
        },
        pageTitle() {
            const item = this.nav.find(n => n.id === this.page);
            return item ? item.label : '';
        },
        pageSubtitle() {
            return {
                dashboard: 'Gateway 数据面与 Nameserver 控制面实时总览',
                metrics: '全局延迟、拒绝重试、版本分组与上游实例诊断',
                workbench: '多轮追问的故障调查工作台，保留会话与证据链',
                traces: '点击任意请求展开全链路阶段耗时',
                routes: 'Radix Tree 路由匹配、灰度权重与插件热更新',
                plugins: '按优先级编排的网关插件链与可复用模板',
                instances: 'Nameserver 实时实例快照与多语言 HTTP 接入',
                events: '按类型与服务筛选系统事件（最多缓存 200 条）',
                configs: '按组件编辑运行时参数并即时下发',
                model: '配置 Ops Agent 模型服务，密钥加密落盘',
            }[this.page] || '';
        },
        liveState() {
            if (this.liveFailCount >= 3) return 'down';
            if (this.liveFailCount > 0) return 'warn';
            return 'ok';
        },
        liveStateLabel() {
            if (this.liveState === 'down') {
                return this.page === 'dashboard' ? '实时中断' : '组件中断';
            }
            if (this.liveState === 'warn') {
                return this.page === 'dashboard' ? '实时抖动' : '组件抖动';
            }
            return this.page === 'dashboard' ? '实时' : '在线';
        },
        livePillTitle() {
            if (this.page === 'dashboard') {
                return '仪表盘可视时每秒拉 live；切走页面或后台标签会停。绿=正常，黄=偶发失败，红=连续失败';
            }
            return '非仪表盘只靠 overview 探活（约 15s）；不打 live 以免空转观察税';
        },
        updatedAtText() {
            if (!this.updatedAt) return '';
            const d = new Date(this.updatedAt);
            const pad = n => String(n).padStart(2, '0');
            return `${pad(d.getHours())}:${pad(d.getMinutes())}:${pad(d.getSeconds())}`;
        },
        gatewayOk() {
            if (this.gw) return true;
            return Boolean(this.status.gateway && this.status.gateway.reachable);
        },
        nameserverOk() {
            if (this.ns) return true;
            return Boolean(this.status.nameserver && this.status.nameserver.reachable);
        },
        gatewayData() { return this.status.gateway ? this.status.gateway.data : null; },
        nameserverData() { return this.status.nameserver ? this.status.nameserver.data : null; },
        dynamicDiscovery() {
            const type = this.discoveryType;
            return Boolean(type) && type !== 'STATIC' && type !== 'UNKNOWN';
        },
        selfcheckOk() { return Boolean(this.selfcheck && this.selfcheck.ok); },
        selfcheckText() {
            if (!this.selfcheck) return '自洽校验尚未拉取';
            return this.selfcheck.ok ? '累计加和自洽' : '累计加和不一致';
        },
        selfcheckShort() {
            if (!this.selfcheck) return '自洽 -';
            return this.selfcheck.ok ? '自洽' : '不一致';
        },
        healthyCount() { return this.instances.filter(i => i.healthy).length; },
        unhealthyCount() { return this.instances.filter(i => !i.healthy).length; },
        authUser() { return (this.auth && this.auth.username) ? this.auth.username : ''; },
        securityWarnings() {
            const items = [];
            if (this.auth && this.auth.usingDefaultPassword) {
                items.push({
                    id: 'default-password',
                    level: 'danger',
                    text: '控制台仍在使用默认弱口令 admin，建议立即修改',
                    actionLabel: '立即改密',
                    action: 'password',
                });
            }
            if (this.auth && this.auth.writesStopped) {
                items.push({
                    id: 'writes-stopped',
                    level: 'warn',
                    text: '当前处于生产写停状态，变更与隔离操作已被冻结',
                });
            }
            if (this.gatewayData && this.gatewayData.adminTokenConfigured === false) {
                items.push({
                    id: 'gw-admin-token',
                    level: 'warn',
                    text: 'Gateway 管理口未配置 adminToken，生产环境请设密并开启 ROVER_STRICT_SECURITY=true',
                });
            }
            if (this.nameserverData && this.nameserverData.adminTokenConfigured === false) {
                items.push({
                    id: 'ns-admin-token',
                    level: 'warn',
                    text: 'Nameserver 管理口未配置 adminToken',
                });
            }
            if (this.nameserverData && this.nameserverData.clientApiEnabled && this.nameserverData.tokenConfigured === false) {
                items.push({
                    id: 'ns-client-token',
                    level: 'warn',
                    text: 'Nameserver HTTP Client API 已开启但未配置协议 token，任何可访问管理口的客户端均可写注册表',
                });
            }
            if ((this.nsUnhealthy || 0) > 0) {
                items.push({
                    id: 'unhealthy-instances',
                    level: 'danger',
                    text: `当前有 ${this.nsUnhealthy} 个不健康注册实例`,
                    actionLabel: '查看实例',
                    action: 'instances',
                });
            }
            return items;
        },
    },

    methods: {
        toast(type, message) {
            const id = ++this.toastSeq;
            this.toasts.push({ id, type, message });
            if (this.toasts.length > 4) this.toasts.shift();
            setTimeout(() => {
                this.toasts = this.toasts.filter(t => t.id !== id);
            }, 3200);
        },
        ...RoverAdminFormatters,
        toggleMobileNav() {
            this.mobileNavOpen = !this.mobileNavOpen;
        },
        toggleLivePause() {
            this.livePaused = !this.livePaused;
            if (!this.livePaused && this.page === 'dashboard' && typeof this.fetchLive === 'function') {
                this.fetchLive(true);
            }
        },
        openPasswordModal() {
            this.passwordForm = { currentPassword: '', newPassword: '', confirmPassword: '' };
            this.passwordError = '';
            this.passwordModalOpen = true;
            this.mobileNavOpen = false;
        },
        closePasswordModal() {
            this.passwordModalOpen = false;
            this.passwordError = '';
            this.passwordForm = { currentPassword: '', newPassword: '', confirmPassword: '' };
        },
        async submitPasswordChange() {
            const { currentPassword, newPassword, confirmPassword } = this.passwordForm;
            if (!currentPassword) {
                this.passwordError = '请输入当前口令';
                return;
            }
            if (!newPassword || newPassword.length < 12) {
                this.passwordError = '新口令长度至少 12 位';
                return;
            }
            if (newPassword !== confirmPassword) {
                this.passwordError = '两次输入的新口令不一致';
                return;
            }
            this.passwordSaving = true;
            this.passwordError = '';
            try {
                await RoverAdminApi.api('/api/auth/password', {
                    method: 'POST',
                    headers: { 'Content-Type': 'application/json' },
                    body: JSON.stringify({ currentPassword, newPassword }),
                });
                this.closePasswordModal();
                await this.fetchAuthStatus();
                this.toast('success', '口令已更新');
            } catch (e) {
                this.passwordError = e.message || '修改口令失败';
            } finally {
                this.passwordSaving = false;
            }
        },
        handleSecurityAction(action) {
            if (action === 'password') this.openPasswordModal();
            if (action === 'instances') {
                this.instanceUnhealthyOnly = true;
                this.switchPage('instances');
            }
        },
        closeActiveOverlay() {
            if (this.passwordModalOpen) { this.closePasswordModal(); return; }
            if (this.routePluginDrawerOpen && typeof this.closeRoutePluginDrawer === 'function') {
                this.closeRoutePluginDrawer(); return;
            }
            if (this.pluginTemplateDrawerOpen && typeof this.closePluginTemplateDrawer === 'function') {
                this.closePluginTemplateDrawer(); return;
            }
            if (this.routeDrawerOpen && typeof this.closeRouteDrawer === 'function') {
                this.closeRouteDrawer(); return;
            }
            if (this.mobileNavOpen) { this.mobileNavOpen = false; }
        },
        switchPage(page) {
            this.page = page;
            this.mobileNavOpen = false;
            const refreshing = this.refreshAll();
            if (page === 'dashboard') {
                this.disposeCharts();
                this.$nextTick(() => this.initCharts());
            } else if (page !== 'traces') {
                this.selectedTrace = null;
            }
            return refreshing;
        },
        async refreshAll() {
            this.loading = true;
            try {
                if (this.page === 'dashboard') {
                    await this.fetchLive(true);
                    await this.fetchOverview();
                }
                if (this.page === 'traces') await this.fetchTraces();
                if (this.page === 'workbench') await this.wbRefresh();
                if (this.page === 'routes') await this.loadRoutesPage();
                if (this.page === 'plugins') await this.loadPluginsPage();
                if (this.page === 'metrics') await Promise.all([this.fetchRoutes(), this.refreshMetrics()]);
                if (this.page === 'instances') await this.fetchInstances();
                if (this.page === 'events') await this.fetchEvents();
                if (this.page === 'configs') await this.fetchConfigs();
                if (this.page === 'model') await this.fetchModelConfig();
            } finally {
                this.loading = false;
            }
        },
        pollCurrentPage() {
            if (document.hidden) return;
            if (this.page === 'traces') this.fetchTraces();
            if (this.page === 'workbench') this.wbPollSession();
            if (this.page === 'routes') { this.fetchRoutes(); this.fetchInstanceIsolations(); }
            if (this.page === 'instances') this.fetchInstances();
            if (this.page === 'events') this.fetchEvents();
        },
        async fetchOverview() {
            try {
                const overview = await RoverAdminApi.api('/api/overview');
                this.status = overview.status || { gateway: null, nameserver: null };
                this.discoveryType = overview.discoveryType || 'UNKNOWN';
                this.selfcheck = overview.selfcheck && overview.selfcheck.error ? null : overview.selfcheck;
            } catch (e) {
                // overview 失败不影响 live
            }
        },
        /** 登录态与 CSRF 令牌：启动时问一次；未启用鉴权时页面据此显示提示条。 */
        async fetchAuthStatus() {
            try {
                this.auth = await RoverAdminApi.api('/api/auth/status');
            } catch (e) {
                this.auth = null;
            }
        },
        async logout() {
            await RoverAdminApi.logout();
        },
    },
};
