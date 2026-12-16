/** 实例管理页与多语言 HTTP 接入代码生成。 */
window.RoverAdminPages = window.RoverAdminPages || {};
window.RoverAdminPages.instances = {
    data() {
        return {
            instances: [],
            instancesError: null,
            instancesLoading: false,
            instanceSearch: '',
            instanceUnhealthyOnly: false,
            sdkGuideOpen: false,
            sdkLang: 'curl',
        };
    },

    computed: {
        filteredInstances() {
            const kw = String(this.instanceSearch || '').trim().toLowerCase();
            return (this.instances || []).filter(ins => {
                if (this.instanceUnhealthyOnly && ins.healthy) return false;
                if (!kw) return true;
                const haystack = [
                    ins.serviceName,
                    ins.instanceId,
                    `${ins.host}:${ins.port}`,
                    ins.group,
                ].filter(Boolean).join(' ').toLowerCase();
                return haystack.includes(kw);
            });
        },
        nameserverClientApiEnabled() {
            return Boolean(this.nameserverData && this.nameserverData.clientApiEnabled);
        },
        nameserverTokenConfigured() {
            return Boolean(this.nameserverData && this.nameserverData.tokenConfigured);
        },
        sdkBaseUrl() {
            const port = (this.nameserverData && this.nameserverData.managePort) ? this.nameserverData.managePort : 8889;
            return `http://127.0.0.1:${port}`;
        },
        sdkSnippet() {
            const base = this.sdkBaseUrl;
            const needsToken = this.nameserverTokenConfigured;
            const sampleService = (this.instances && this.instances.length && this.instances[0].serviceName)
                ? this.instances[0].serviceName
                : 'order-service';
            if (this.sdkLang === 'python') {
                const tokenArg = needsToken ? ', token="<ROVER_TOKEN>"' : '';
                return `from clients.python.rover_nameserver import RoverNameserverClient

with RoverNameserverClient("${base}"${tokenArg}) as client:
    client.register("${sampleService}", "127.0.0.1", 9001, group="v1", auto_heartbeat=True)
    instances = client.discover("${sampleService}", group="v1", healthy_only=True)
    print(instances)`;
            }
            if (this.sdkLang === 'node') {
                const optsArg = needsToken ? ", { token: '<ROVER_TOKEN>' }" : '';
                return `import { RoverNameserverClient } from './clients/node/rover-nameserver.mjs';

const client = new RoverNameserverClient('${base}'${optsArg});
await client.register({ serviceName: '${sampleService}', host: '127.0.0.1', port: 9001, group: 'v1' });
const { instances } = await client.discover('${sampleService}', { group: 'v1', healthyOnly: true });
console.log(instances);
// 进程退出前调用 await client.close() 主动摘除实例`;
            }
            if (this.sdkLang === 'go') {
                const tokenVal = needsToken ? '"<ROVER_TOKEN>"' : '""';
                return `client := roverclient.New("${base}", ${tokenVal})
_ = client.Register(ctx, roverclient.RegisterInput{
    ServiceName: "${sampleService}", Host: "127.0.0.1", Port: 9001, Group: "v1",
})
stopHB := client.StartHeartbeat(ctx, "${sampleService}", "${sampleService}-127.0.0.1:9001", 5*time.Second)
defer stopHB()
resp, _ := client.Discover(ctx, "${sampleService}", "v1", true)`;
            }
            const authLine = needsToken ? `  -H "Authorization: Bearer <ROVER_TOKEN>" \\\n` : '';
            const getAuth = needsToken ? ` -H "Authorization: Bearer <ROVER_TOKEN>"` : '';
            return `# 1. 注册实例（sessionId 需为标准 UUID，建议持久化在进程内复用）
curl -X POST ${base}/v1/client/instances/register \\
${authLine}  -H "Content-Type: application/json" \\
  -d '{"serviceName":"${sampleService}","instanceId":"${sampleService}-1","sessionId":"11111111-1111-4111-8111-111111111111","host":"127.0.0.1","port":9001,"group":"v1","weight":100}'

# 2. 发送心跳（每 5 秒一次）
curl -X POST ${base}/v1/client/instances/heartbeat \\
${authLine}  -H "Content-Type: application/json" \\
  -d '{"serviceName":"${sampleService}","instanceId":"${sampleService}-1","sessionId":"11111111-1111-4111-8111-111111111111"}'

# 3. 查询健康实例列表（支持 ETag / If-None-Match 304 轻量轮询）
curl${getAuth} "${base}/v1/client/instances?serviceName=${sampleService}&group=v1&healthyOnly=true"`;
        },
    },

    methods: {
        async fetchInstances() {
            if (this.instancesLoading) return;
            this.instancesLoading = true;
            this.instancesError = null;
            try {
                this.instances = await RoverAdminApi.api('/api/instances');
            } catch (e) {
                this.instancesError = e.message;
            } finally {
                this.instancesLoading = false;
            }
        },
        async copyInstanceAddr(ins) {
            if (!ins) return;
            const addr = `${ins.host}:${ins.port}`;
            try {
                if (typeof navigator !== 'undefined' && navigator.clipboard && navigator.clipboard.writeText) {
                    await navigator.clipboard.writeText(addr);
                }
                if (this.toast) this.toast('success', `已复制 ${addr}`);
            } catch (e) {
                if (this.toast) this.toast('error', '复制失败');
            }
        },
        async copySdkSnippet() {
            const text = this.sdkSnippet;
            try {
                if (typeof navigator !== 'undefined' && navigator.clipboard && navigator.clipboard.writeText) {
                    await navigator.clipboard.writeText(text);
                }
                if (this.toast) this.toast('success', '已复制接入代码');
            } catch (e) {
                if (this.toast) this.toast('error', '复制失败，请手动选中代码');
            }
        },
    },
};
