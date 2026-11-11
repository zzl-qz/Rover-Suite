// 长连接测试用 mock 后端：SSE + WebSocket(echo) + 控制接口。零依赖，Node 18+。
//   GET  /sse/stream          持续 SSE，每 500ms 一条 tick
//   GET  /sse/plain           普通 200（对照）
//   WS   /ws/echo             文本回显，支持 ping/close
//   GET  /_ctl/stats          {sseOpen, wsOpen, total}
//   POST /_ctl/mode?v=ok|down down = 对所有业务请求直接断开 TCP（模拟后端崩溃/抖动）
//   POST /_ctl/kick           主动断开所有已建立的 SSE/WS（模拟后端重启）
import http from 'node:http';
import crypto from 'node:crypto';

export function startUpstream(port = 19001) {
  const state = { sseOpen: 0, wsOpen: 0, total: 0, mode: 'ok' };
  const live = new Set(); // 所有长连接的 socket，kick 用

  const server = http.createServer((req, res) => {
    const url = new URL(req.url, 'http://x');
    if (url.pathname.startsWith('/_ctl/')) return control(url, req, res);
    state.total++;
    if (state.mode === 'down') return req.socket.destroy();
    if (url.pathname === '/sse/stream') {
      res.writeHead(200, { 'Content-Type': 'text/event-stream', 'Cache-Control': 'no-cache' });
      res.write(': open\n\n');
      state.sseOpen++;
      live.add(req.socket);
      let n = 0;
      const timer = setInterval(() => res.write(`data: tick ${++n}\n\n`), 500);
      const done = () => { if (timer._done) return; timer._done = true; clearInterval(timer); state.sseOpen--; live.delete(req.socket); };
      req.on('close', done); res.on('close', done);
      return;
    }
    res.writeHead(200, { 'Content-Type': 'text/plain' });
    res.end('ok');
  });

  server.on('upgrade', (req, socket) => {
    state.total++;
    if (state.mode === 'down') return socket.destroy();
    const key = req.headers['sec-websocket-key'];
    if (!key) return socket.destroy();
    const accept = crypto.createHash('sha1').update(key + '258EAFA5-E914-47DA-95CA-C5AB0DC85B11').digest('base64');
    socket.write('HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n'
      + `Sec-WebSocket-Accept: ${accept}\r\n\r\n`);
    state.wsOpen++;
    live.add(socket);
    let buf = Buffer.alloc(0);
    socket.on('data', (chunk) => {
      buf = Buffer.concat([buf, chunk]);
      for (;;) {
        const f = readFrame(buf);
        if (!f) break;
        buf = buf.subarray(f.size);
        if (f.op === 0x8) { socket.end(frame(0x8, f.payload)); }
        else if (f.op === 0x9) socket.write(frame(0xA, f.payload));
        else if (f.op === 0x1) socket.write(frame(0x1, f.payload));
      }
    });
    const done = () => { if (socket._done) return; socket._done = true; state.wsOpen--; live.delete(socket); };
    socket.on('close', done); socket.on('error', done);
  });

  function control(url, req, res) {
    if (url.pathname === '/_ctl/stats') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      return res.end(JSON.stringify(state));
    }
    if (url.pathname === '/_ctl/mode') { state.mode = url.searchParams.get('v') === 'down' ? 'down' : 'ok'; }
    if (url.pathname === '/_ctl/kick') { for (const s of [...live]) s.destroy(); }
    res.writeHead(200); res.end('done');
  }

  return new Promise((resolve) => server.listen(port, '127.0.0.1', () => resolve({
    state,
    close: () => { for (const s of live) s.destroy(); server.closeAllConnections?.(); server.close(); },
  })));
}

// ---- 最小 WebSocket 帧编解码（服务端：读客户端掩码帧，写不掩码帧；仅支持 <64KB） ----
export function readFrame(buf) {
  if (buf.length < 2) return null;
  const op = buf[0] & 0x0f;
  const masked = (buf[1] & 0x80) !== 0;
  let len = buf[1] & 0x7f;
  let off = 2;
  if (len === 126) { if (buf.length < 4) return null; len = buf.readUInt16BE(2); off = 4; }
  else if (len === 127) { if (buf.length < 10) return null; len = Number(buf.readBigUInt64BE(2)); off = 10; }
  const total = off + (masked ? 4 : 0) + len;
  if (buf.length < total) return null;
  const payload = Buffer.from(buf.subarray(off + (masked ? 4 : 0), total));
  if (masked) { const m = buf.subarray(off, off + 4); for (let i = 0; i < len; i++) payload[i] ^= m[i % 4]; }
  return { op, payload, size: total };
}

export function frame(op, payload) {
  const len = payload.length;
  const head = len < 126 ? Buffer.from([0x80 | op, len]) : Buffer.from([0x80 | op, 126, len >> 8, len & 0xff]);
  return Buffer.concat([head, payload]);
}

// 直接运行：node upstream.mjs [port]
if (import.meta.url === `file://${process.argv[1]}`) {
  const port = Number(process.argv[2] || 19001);
  await startUpstream(port);
  console.log(`mock upstream listening on 127.0.0.1:${port}`);
}
