import assert from 'node:assert/strict';
import http from 'node:http';
import test from 'node:test';
import { RoverNameserverClient, RoverNameserverError } from './rover-nameserver.mjs';

test('Node client registers, discovers, heartbeats, and unregisters cleanly', async () => {
    const store = new Map();
    let revision = 0;
    const server = http.createServer(async (req, res) => {
        if (req.headers.authorization !== 'Bearer dev-secret') {
            res.writeHead(401, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ code: 'UNAUTHORIZED', message: 'bad token' }));
            return;
        }
        const url = new URL(req.url, 'http://127.0.0.1');
        if (req.method === 'GET' && url.pathname === '/v1/client/instances') {
            const svc = url.searchParams.get('serviceName');
            const group = url.searchParams.get('group');
            const etag = `"epoch-1:${revision}:${group || ''}"`;
            if (req.headers['if-none-match'] === etag) {
                res.writeHead(304, { ETag: etag });
                res.end();
                return;
            }
            const instances = [...store.values()].filter(
                (i) => i.serviceName === svc && (!group || i.group === group),
            );
            res.writeHead(200, { 'Content-Type': 'application/json', ETag: etag });
            res.end(JSON.stringify({ code: 'OK', revision, instances }));
            return;
        }
        const chunks = [];
        for await (const chunk of req) chunks.push(chunk);
        const body = JSON.parse(Buffer.concat(chunks).toString('utf8'));
        const key = `${body.serviceName}:${body.instanceId}`;
        if (url.pathname === '/v1/client/instances/register') {
            revision += 1;
            store.set(key, body);
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ code: 'OK', revision, heartbeatIntervalMs: 5000 }));
            return;
        }
        if (url.pathname === '/v1/client/instances/heartbeat') {
            res.writeHead(store.has(key) ? 200 : 404, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ code: store.has(key) ? 'OK' : 'INSTANCE_NOT_FOUND', revision }));
            return;
        }
        if (url.pathname === '/v1/client/instances/unregister') {
            store.delete(key);
            revision += 1;
            res.writeHead(200, { 'Content-Type': 'application/json' });
            res.end(JSON.stringify({ code: 'OK', revision }));
            return;
        }
        res.writeHead(404);
        res.end();
    });

    await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve));
    const { port } = server.address();
    const base = `http://127.0.0.1:${port}`;
    try {
        const client = new RoverNameserverClient(base, { token: 'dev-secret' });
        const reg = await client.register({
            serviceName: 'node-svc',
            host: '10.0.0.9',
            port: 3000,
            group: 'v1',
            autoHeartbeat: false,
        });
        assert.equal(reg.code, 'OK');
        const discovered = await client.discover('node-svc', { group: 'v1' });
        assert.equal(discovered.instances.length, 1);
        assert.equal(discovered.instances[0].host, '10.0.0.9');
        const cached = await client.discover('node-svc', { group: 'v1' });
        assert.equal(cached.instances.length, 1);
        assert.equal(cached.instances[0].host, '10.0.0.9');
        const hb = await client.heartbeat();
        assert.equal(hb.code, 'OK');
        await client.close();
        const after = await client.discover('node-svc');
        assert.equal(after.instances.length, 0);

        const badClient = new RoverNameserverClient(base, { token: 'wrong' });
        await assert.rejects(() => badClient.discover('node-svc'), (err) => {
            assert.ok(err instanceof RoverNameserverError);
            assert.equal(err.status, 401);
            return true;
        });
    } finally {
        server.close();
    }
});
