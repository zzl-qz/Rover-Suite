// 长连接治理实验场：隔离启动 mock 后端 + 真实网关进程，跑场景并打印 PASS/FAIL。
//   node lab.mjs                 跑全部场景
//   node lab.mjs per-ip rate     只跑指定场景
//   node lab.mjs up              拉起后端+网关保持运行，供手工 curl（Ctrl+C 退出）
//   node lab.mjs --build ...     先 mvn 重新打包网关 jar
// 网关工作目录是 stream-lab/run/，不会碰仓库根目录的 config/（overlay、master.key）。
import http from 'node:http';
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { spawn, spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';
import { startUpstream, readFrame } from './upstream.mjs';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(HERE, '../..');
const JAR = path.join(ROOT, 'rover-gateway-bootstrap/target/rover-gateway-bootstrap-1.0.0-SNAPSHOT.jar');
const RUN = path.join(HERE, 'run');
const GW = 18080;
const UP = 19001;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

// ------------------------------------------------------------------ 网关进程
function writeConfig(gateway = {}, server = {}) {
  fs.rmSync(path.join(RUN, 'config'), { recursive: true, force: true });
  fs.mkdirSync(path.join(RUN, 'config'), { recursive: true });
  const target = `http://127.0.0.1:${UP}`;
  const cfg = {
    rover: {
      gateway: {
        port: GW, adminEnabled: true, adminToken: '',
        server: { bindHost: '127.0.0.1', ...server },
        metrics: { enabled: true }, trace: { enabled: false },
        proxy: { outbound: 'netty' },
        filters: { enabled: true, pluginDir: 'plugins', accessLog: false, classes: [] },
        discovery: { type: 'static' },
        routes: [
          { id: 'sse', businessPrefix: '/sse', targetUrl: target, stripPrefix: '' },
          { id: 'ws', businessPrefix: '/ws', targetUrl: target, stripPrefix: '' },
        ],
        ...gateway,
      },
    },
  };
  // JSON 是 YAML 的子集，直接写 JSON 省去 YAML 序列化依赖
  fs.writeFileSync(path.join(RUN, 'config/rover-gateway.yml'), JSON.stringify(cfg, null, 2));
}

async function startGateway(gateway, server) {
  if (!fs.existsSync(JAR)) throw new Error(`找不到 ${JAR}，先加 --build`);
  fs.mkdirSync(RUN, { recursive: true });
  writeConfig(gateway, server);
  const log = fs.openSync(path.join(RUN, 'gateway.log'), 'w');
  const child = spawn('java', ['-Xmx256m', '-jar', JAR], { cwd: RUN, stdio: ['ignore', log, log] });
  const exited = new Promise((r) => child.on('exit', r));
  for (let i = 0; i < 100; i++) {
    if (child.exitCode !== null) throw new Error('网关启动即退出，见 run/gateway.log');
    const r = await get('/_manage/health').catch(() => null);
    if (r && r.status === 200) break;
    await sleep(200);
    if (i === 99) throw new Error('网关 20s 未就绪，见 run/gateway.log');
  }
  return {
    exited,
    stop: async () => { child.kill('SIGTERM'); await Promise.race([exited, sleep(8000)]); child.kill('SIGKILL'); },
    kill: () => child.kill('SIGTERM'),
  };
}

// ------------------------------------------------------------------ 客户端
function get(p, headers = {}, port = GW) {
  return new Promise((resolve, reject) => {
    const req = http.request({ host: '127.0.0.1', port, path: p, agent: false, headers }, (res) => {
      let body = '';
      res.on('data', (d) => (body += d));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body }));
    });
    req.on('error', reject);
    req.end();
  });
}

function send(method, p, obj, port = GW) {
  return new Promise((resolve, reject) => {
    const data = JSON.stringify(obj ?? {});
    const req = http.request({ host: '127.0.0.1', port, path: p, method, agent: false,
      headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(data) } }, (res) => {
      let body = '';
      res.on('data', (d) => (body += d));
      res.on('end', () => resolve({ status: res.statusCode, body }));
    });
    req.on('error', reject);
    req.end(data);
  });
}

/** 打开一条 SSE。resolve 为 {status, retryAfter, closed(Promise<ms>), close()}；建连失败 status=0。 */
function openSse(headers = {}, p = '/sse/stream') {
  return new Promise((resolve) => {
    const req = http.request({ host: '127.0.0.1', port: GW, path: p, agent: false,
      headers: { Accept: 'text/event-stream', ...headers } }, (res) => {
      const c = { status: res.statusCode, retryAfter: Number(res.headers['retry-after']), events: 0 };
      c.closed = new Promise((r) => {
        let done = false;
        const fin = () => { if (!done) { done = true; c.closedAt = Date.now(); r(c.closedAt); } };
        res.on('data', (d) => (c.events += String(d).split('\n\n').length - 1));
        res.on('end', fin); res.on('close', fin); res.on('error', fin); res.on('aborted', fin);
      });
      c.close = () => req.destroy();
      if (c.status !== 200) res.resume();
      resolve(c);
    });
    req.on('error', (e) => resolve({ status: 0, error: e.message, close() {}, closed: Promise.resolve(Date.now()) }));
    req.end();
  });
}

function maskedFrame(op, payload) {
  const mask = crypto.randomBytes(4);
  const body = Buffer.from(payload);
  for (let i = 0; i < body.length; i++) body[i] ^= mask[i % 4];
  return Buffer.concat([Buffer.from([0x80 | op, 0x80 | body.length]), mask, body]);
}

/** 打开一条 WS。101 → {status, closed(Promise), code, send(), close()}；否则 {status, retryAfter}。 */
function openWs(headers = {}, p = '/ws/echo') {
  return new Promise((resolve) => {
    const req = http.request({ host: '127.0.0.1', port: GW, path: p, agent: false, headers: {
      Connection: 'Upgrade', Upgrade: 'websocket', 'Sec-WebSocket-Version': '13',
      'Sec-WebSocket-Key': crypto.randomBytes(16).toString('base64'), ...headers } });
    req.on('upgrade', (res, socket, head) => {
      const c = { status: 101, code: null, last: null };
      c.closed = new Promise((r) => {
        let buf = head;
        socket.on('data', (d) => {
          buf = Buffer.concat([buf, d]);
          for (let f; (f = readFrame(buf)); ) {
            buf = buf.subarray(f.size);
            if (f.op === 0x8) c.code = f.payload.length >= 2 ? f.payload.readUInt16BE(0) : 1005;
            if (f.op === 0x1) c.last = f.payload.toString();
          }
        });
        socket.on('error', () => {});
        socket.on('close', () => { c.closedAt = Date.now(); r(c.closedAt); });
      });
      c.send = (t) => socket.write(maskedFrame(0x1, Buffer.from(t)));
      c.close = () => socket.destroy();
      resolve(c);
    });
    req.on('response', (res) => { res.resume(); resolve({ status: res.statusCode, retryAfter: Number(res.headers['retry-after']), close() {} }); });
    req.on('error', (e) => resolve({ status: 0, error: e.message, close() {} }));
    req.end();
  });
}

const upStats = async () => JSON.parse((await get('/_ctl/stats', {}, UP)).body);
const metric = async (re) => {
  const m = (await get('/_manage/prometheus')).body.match(re);
  return m ? Number(m[1]) : 0;
};
async function until(fn, ms = 5000, step = 100) {
  const end = Date.now() + ms;
  while (Date.now() < end) { if (await fn()) return true; await sleep(step); }
  return false;
}

// ------------------------------------------------------------------ 断言
let failures = 0;
function check(name, ok, detail = '') {
  if (!ok) failures++;
  console.log(`  ${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? `  (${detail})` : ''}`);
}
const closeAll = (...cs) => cs.flat().forEach((c) => c?.close?.());

// ------------------------------------------------------------------ 场景
const scenarios = {
  // 单 IP 并发上限；XFF 不可信时伪造无效；SSE 与 WS 共享额度；关闭后额度归还
  async 'per-ip'() {
    const gw = await startGateway({}, { maxStreamsPerIp: 3 });
    try {
      const held = [await openSse(), await openSse(), await openSse()];
      check('前 3 条 SSE 放行', held.every((c) => c.status === 200), held.map((c) => c.status).join(','));
      const over = await openSse();
      check('第 4 条 SSE 被 429', over.status === 429, `status=${over.status}`);
      check('Retry-After 在 [5,10]', over.retryAfter >= 5 && over.retryAfter <= 10, `${over.retryAfter}`);
      const spoof = await openSse({ 'X-Forwarded-For': '9.9.9.9' });
      check('未配 trustedProxies 时伪造 XFF 无效（仍 429）', spoof.status === 429, `status=${spoof.status}`);
      const ws = await openWs();
      check('WS 与 SSE 共享额度（WS 被 429）', ws.status === 429, `status=${ws.status}`);
      held[0].close();
      await held[0].closed;
      await sleep(300);
      const again = await openSse();
      check('关闭一条后额度归还，新 SSE 放行', again.status === 200, `status=${again.status}`);
      const m = await metric(/rover_gateway_rejects_total\{[^}]*reason="stream_ip_limit"[^}]*\}\s+(\d+)/);
      check('指标 stream_ip_limit 计数 ≥ 3', m >= 3, `count=${m}`);
      closeAll(held, again);
    } finally { await gw.stop(); }
  },

  // 配了 trustedProxies 后按真实客户端 IP 计数；前置伪造无法逃逸
  async 'trusted-xff'() {
    const gw = await startGateway({}, { maxStreamsPerIp: 2, trustedProxies: ['127.0.0.1'] });
    try {
      const a = [await openSse({ 'X-Forwarded-For': '10.0.0.1' }), await openSse({ 'X-Forwarded-For': '10.0.0.1' })];
      const a3 = await openSse({ 'X-Forwarded-For': '10.0.0.1' });
      check('客户端 A 前 2 条放行、第 3 条 429', a.every((c) => c.status === 200) && a3.status === 429, `${a.map((c) => c.status)},${a3.status}`);
      const b = await openSse({ 'X-Forwarded-For': '10.0.0.2' });
      check('客户端 B 不受 A 影响', b.status === 200, `status=${b.status}`);
      const forged = await openSse({ 'X-Forwarded-For': '6.6.6.6, 10.0.0.1' });
      check('在 XFF 前面塞假 IP 无法逃逸（按右起第一个非可信跳）', forged.status === 429, `status=${forged.status}`);
      closeAll(a, b);
    } finally { await gw.stop(); }
  },

  // 建连速率令牌桶：重连风暴只放过 burst 个，Retry-After 带抖动
  async 'rate'() {
    const gw = await startGateway({}, { maxStreamsPerIp: 1000, streamConnectRatePerSecond: 5, streamConnectBurst: 5 });
    try {
      const rs = await Promise.all(Array.from({ length: 30 }, () => openSse()));
      const ok = rs.filter((c) => c.status === 200);
      const rej = rs.filter((c) => c.status === 503 || c.status === 429);
      check('30 并发建连只放过约 burst(5) 条', ok.length >= 5 && ok.length <= 8, `放行=${ok.length} 拒绝=${rej.length}`);
      check('其余全部被网关明确拒绝（无超时/断连）', ok.length + rej.length === 30, `status=${[...new Set(rs.map((c) => c.status))]}`);
      const ra = new Set(rej.map((c) => c.retryAfter));
      check('Retry-After 带抖动（≥3 个不同值，均在 [5,10]）',
        ra.size >= 3 && [...ra].every((v) => v >= 5 && v <= 10), [...ra].sort().join(','));
      check('指标 stream_rate_limit 有计数', (await metric(/reason="stream_rate_limit"[^}]*\}\s+(\d+)/)) > 0);
      closeAll(rs);
    } finally { await gw.stop(); }
  },

  // 熔断：HALF_OPEN 探针是长 SSE，握手成功就应判健康，不能卡到流结束
  async 'breaker'() {
    const gw = await startGateway({ circuitBreaker: { enabled: true, failureThreshold: 2, openSeconds: 2, recovery: 'half' } });
    try {
      await send('POST', '/_ctl/mode?v=down', {}, UP);
      const codes = [];
      for (let i = 0; i < 6; i++) codes.push((await get('/sse/plain')).status);
      check('后端宕机后熔断打开（出现 503 熔断）', codes.includes(503), `statuses=${codes}`);
      await send('POST', '/_ctl/mode?v=ok', {}, UP);
      await sleep(2500);
      const probe = await openSse();
      check('open 期满后长 SSE 作为探针放行', probe.status === 200, `status=${probe.status}`);
      const other = await get('/sse/plain');
      check('探针流还挂着时，其他请求已恢复（握手成功即判健康，非流结束）', other.status === 200, `status=${other.status}`);
      probe.close();
    } finally { await gw.stop(); }
  },

  // 路由被移除：存量 SSE/WS 被抖动排空关闭，后端连接同步释放
  async 'drain'() {
    const gw = await startGateway();
    try {
      const sse = [await openSse(), await openSse(), await openSse()];
      const ws = [await openWs(), await openWs()];
      check('5 条长连接建立', sse.every((c) => c.status === 200) && ws.every((c) => c.status === 101));
      ws[0].send('hello');
      check('WS 回显正常', await until(() => ws[0].last === 'hello', 2000), `last=${ws[0].last}`);
      check('后端看到 3 SSE + 2 WS', await until(async () => { const s = await upStats(); return s.sseOpen === 3 && s.wsOpen === 2; }, 3000));

      const cur = JSON.parse((await get('/_manage/routes')).body);
      const keep = { ...cur.routes[0], id: 'other', businessPrefix: '/other' };
      delete keep.resourceUid; delete keep.generation;
      const t0 = Date.now();
      const put = await send('PUT', '/_manage/routes', { revision: cur.revision, operationId: `lab-${t0}`, routes: [keep] });
      check('移除 /sse /ws 路由的 PUT 成功', put.status === 200, `status=${put.status} ${put.status === 200 ? '' : put.body.slice(0, 200)}`);
      const times = await Promise.race([Promise.all([...sse, ...ws].map((c) => c.closed)), sleep(8000).then(() => null)]);
      check('路由移除后 8s 内全部长连接被关闭', times !== null, times ? `最慢 ${Math.max(...times) - t0}ms` : '超时');
      check('后端连接同步释放', await until(async () => { const s = await upStats(); return s.sseOpen === 0 && s.wsOpen === 0; }, 3000), JSON.stringify(await upStats()));
      console.log(`        WS 关闭码: ${ws.map((c) => c.code)}（1001=going away 为期望）`);
    } finally { await gw.stop(); }
  },

  // 优雅停机：长连接关闭时间被打散，而非同一毫秒全断
  async 'shutdown'() {
    const gw = await startGateway({}, { maxStreamsPerIp: 1000 });
    const streams = [];
    for (let i = 0; i < 20; i++) streams.push(await openSse());
    check('20 条 SSE 建立', streams.every((c) => c.status === 200));
    const t0 = Date.now();
    gw.kill();
    const times = await Promise.race([Promise.all(streams.map((c) => c.closed)), sleep(10000).then(() => null)]);
    check('停机后 10s 内全部断开', times !== null);
    if (times) {
      const spread = Math.max(...times) - Math.min(...times);
      check('断开时间被打散（最早到最晚相差 ≥ 150ms）', spread >= 150, `spread=${spread}ms 最慢=${Math.max(...times) - t0}ms`);
    }
    await Promise.race([gw.exited, sleep(8000)]);
    await gw.stop();
  },

  // 后端重启（所有长连接被踢）：网关不泄漏额度，新连接立即可用
  async 'leak'() {
    const gw = await startGateway({}, { maxStreamsPerIp: 3 });
    try {
      const first = [await openSse(), await openSse(), await openWs()];
      check('占满 3 个额度', first.map((c) => c.status).join() === '200,200,101');
      await send('POST', '/_ctl/kick', {}, UP);
      await Promise.race([Promise.all(first.map((c) => c.closed)), sleep(5000)]);
      check('后端断开后客户端侧连接全部关闭', first.every((c) => c.closedAt));
      await sleep(500);
      const second = [await openSse(), await openSse(), await openWs()];
      check('额度已归还：3 条新连接全部放行（无泄漏）', second.map((c) => c.status).join() === '200,200,101', second.map((c) => c.status).join());
      closeAll(second);
    } finally { await gw.stop(); }
  },
};

// ------------------------------------------------------------------ 入口
const args = process.argv.slice(2);
if (args.includes('--build')) {
  const r = spawnSync('mvn', ['-q', '-pl', 'rover-gateway-bootstrap', '-am', 'package', '-DskipTests'], { cwd: ROOT, stdio: 'inherit' });
  if (r.status !== 0) process.exit(r.status);
}
const names = args.filter((a) => !a.startsWith('--'));
const upstream = await startUpstream(UP);

if (names[0] === 'up') {
  const gw = await startGateway({}, { maxStreamsPerIp: 5, trustedProxies: ['127.0.0.1'] });
  console.log(`网关 http://127.0.0.1:${GW}  后端 http://127.0.0.1:${UP}  日志 ${RUN}/gateway.log
  SSE : curl -N -H 'Accept: text/event-stream' http://127.0.0.1:${GW}/sse/stream
  XFF : curl -N -H 'Accept: text/event-stream' -H 'X-Forwarded-For: 1.2.3.4' http://127.0.0.1:${GW}/sse/stream
  指标: curl -s http://127.0.0.1:${GW}/_manage/prometheus | grep -E 'stream|rejects'
  后端: curl -s http://127.0.0.1:${UP}/_ctl/stats   （/_ctl/mode?v=down 模拟宕机，/_ctl/kick 踢掉所有长连接）
  每 IP 上限 5，开 6 个终端各跑一次 SSE 即可看到 429。Ctrl+C 退出。`);
  process.on('SIGINT', async () => { await gw.stop(); upstream.close(); process.exit(0); });
} else {
  const run = names.length ? names : Object.keys(scenarios);
  for (const n of run) {
    if (!scenarios[n]) { console.log(`未知场景 ${n}，可选：${Object.keys(scenarios).join(' ')}`); failures++; continue; }
    console.log(`\n[${n}]`);
    try { await scenarios[n](); } catch (e) { failures++; console.log(`  FAIL  场景异常: ${e.stack || e}`); }
  }
  upstream.close();
  console.log(`\n${failures === 0 ? '全部通过' : `失败 ${failures} 项`}`);
  process.exit(failures === 0 ? 0 : 1);
}
