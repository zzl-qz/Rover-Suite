/** 实例管理页与多语言 HTTP 接入代码生成。 */
window.RoverAdminPages = window.RoverAdminPages || {};
window.RoverAdminPages.instances = {
    data() {
        return {
            instances: [],
            instancesError: null,
            instancesLoading: false,
            sdkGuideOpen: false,
            sdkLang: 'curl',
        };
    },

    computed: {
        sdkBaseUrl() {
            const port = (this.nameserverData && this.nameserverData.managePort) ? this.nameserverData.managePort : 8889;
            return `http://127.0.0.1:${port}`;
        },
        sdkSnippet() {
            const base = this.sdkBaseUrl;
            const sampleService = (this.instances && this.instances.length && this.instances[0].serviceName)
                ? this.instances[0].serviceName
                : 'order-service';
            if (this.sdkLang === 'python') {
                return `from clients.python.rover_nameserver import RoverNameserverClient, ServiceInstance

client = RoverNameserverClient("${base}", token=None)
inst = ServiceInstance(service_name="${sampleService}", host="127.0.0.1", port=9001, group="v1")
client.register(inst)
hb = client.start_heartbeat(inst, interval_seconds=5.0)
instances = client.discover("${sampleService}", group="v1", healthy_only=True)`;
            }
            if (this.sdkLang === 'node') {
                return `import { RoverNameserverClient } from './clients/node/rover-nameserver.mjs';

const client = new RoverNameserverClient({ baseUrl: '${base}' });
const inst = { serviceName: '${sampleService}', host: '127.0.0.1', port: 9001, group: 'v1' };
await client.register(inst);
const stopHeartbeat = client.startHeartbeat(inst, 5000);
const instances = await client.discover('${sampleService}', { group: 'v1', healthyOnly: true });`;
            }
            if (this.sdkLang === 'go') {
                return `client := roverclient.New("${base}", "")
inst := roverclient.Instance{ServiceName: "${sampleService}", Host: "127.0.0.1", Port: 9001, Group: "v1"}
_ = client.Register(ctx, inst)
stopHB := client.StartHeartbeat(ctx, inst, 5*time.Second)
defer stopHB()
list, _ := client.Discover(ctx, "${sampleService}", "v1", true)`;
            }
            return `# 1. 注册实例（任意语言通用 HTTP JSON API）
curl -X POST ${base}/v1/client/instances/register \\
  -H "Content-Type: application/json" \\
  -d '{"serviceName":"${sampleService}","host":"127.0.0.1","port":9001,"group":"v1","weight":100}'

# 2. 发送心跳（建议每 5 秒一次）
curl -X POST ${base}/v1/client/instances/heartbeat \\
  -H "Content-Type: application/json" \\
  -d '{"serviceName":"${sampleService}","host":"127.0.0.1","port":9001,"group":"v1"}'

# 3. 查询健康实例列表（服务发现）
curl "${base}/v1/client/instances?serviceName=${sampleService}&group=v1&healthyOnly=true"`;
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
