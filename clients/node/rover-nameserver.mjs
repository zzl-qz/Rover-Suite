/**
 * Zero-dependency Node.js 18+ ESM client for Rover Nameserver HTTP Client API (/v1/client/*).
 */
import crypto from 'node:crypto';

export class RoverNameserverError extends Error {
    constructor(status, code, message, payload = {}) {
        super(`HTTP ${status} (${code}): ${message}`);
        this.name = 'RoverNameserverError';
        this.status = status;
        this.code = code;
        this.payload = payload;
    }
}

export class RoverNameserverClient {
    constructor(baseUrl, options = {}) {
        this.baseUrl = String(baseUrl || '').replace(/\/+$/, '');
        this.token = options.token || '';
        this.timeoutMillis = Number(options.timeoutMillis) || 5000;
        this.sessionId = options.sessionId || crypto.randomUUID();
        this._registration = null;
        this._timer = null;
        this._etagCache = new Map();
    }

    async register(opts) {
        const payload = {
            serviceName: opts.serviceName,
            instanceId: opts.instanceId || `${opts.serviceName}-${opts.host}:${opts.port}`,
            sessionId: this.sessionId,
            host: opts.host,
            port: Number(opts.port),
            weight: Number(opts.weight) > 0 ? Number(opts.weight) : 100,
            group: opts.group || null,
            zone: opts.zone || null,
            metadata: opts.metadata || {},
        };
        const result = await this._request('POST', '/v1/client/instances/register', payload);
        this._registration = payload;
        if (opts.autoHeartbeat !== false) {
            const intervalMs = Math.max(500, Number(result.heartbeatIntervalMs) || 5000);
            this._startHeartbeat(intervalMs);
        }
        return result;
    }

    async heartbeat(serviceName, instanceId) {
        const svc = serviceName || (this._registration && this._registration.serviceName);
        const inst = instanceId || (this._registration && this._registration.instanceId);
        if (!svc || !inst) {
            throw new Error('serviceName and instanceId are required before heartbeat');
        }
        return this._request('POST', '/v1/client/instances/heartbeat', {
            serviceName: svc,
            instanceId: inst,
            sessionId: this.sessionId,
        });
    }

    async unregister(serviceName, instanceId) {
        this._stopHeartbeat();
        const svc = serviceName || (this._registration && this._registration.serviceName);
        const inst = instanceId || (this._registration && this._registration.instanceId);
        if (!svc || !inst) {
            return { code: 'SKIPPED' };
        }
        try {
            return await this._request('POST', '/v1/client/instances/unregister', {
                serviceName: svc,
                instanceId: inst,
                sessionId: this.sessionId,
            });
        } finally {
            this._registration = null;
        }
    }

    async discover(serviceName, options = {}) {
        const params = new URLSearchParams({
            serviceName,
            healthyOnly: options.healthyOnly === false ? 'false' : 'true',
        });
        if (options.group) {
            params.set('group', options.group);
        }
        const path = `/v1/client/instances?${params.toString()}`;
        const cached = this._etagCache.get(path);
        const extraHeaders = cached ? { 'If-None-Match': cached.etag } : undefined;
        const result = await this._requestWithMeta('GET', path, undefined, extraHeaders);
        if (result.status === 304 && cached) {
            return cached.body;
        }
        if (result.etag) {
            this._etagCache.set(path, { etag: result.etag, body: result.body });
        }
        return result.body;
    }

    async close() {
        if (this._registration) {
            try {
                await this.unregister();
            } catch {
                // Ignore shutdown errors
            }
        } else {
            this._stopHeartbeat();
        }
    }

    _startHeartbeat(intervalMs) {
        this._stopHeartbeat();
        this._timer = setInterval(async () => {
            const reg = this._registration;
            if (!reg) return;
            try {
                await this.heartbeat(reg.serviceName, reg.instanceId);
            } catch (err) {
                if (err instanceof RoverNameserverError && (err.status === 404 || err.status === 409)) {
                    try {
                        await this._request('POST', '/v1/client/instances/register', reg);
                    } catch {
                        // Retry on next tick
                    }
                }
            }
        }, intervalMs);
        if (typeof this._timer.unref === 'function') {
            this._timer.unref();
        }
    }

    _stopHeartbeat() {
        if (this._timer) {
            clearInterval(this._timer);
            this._timer = null;
        }
    }

    async _request(method, path, body) {
        const result = await this._requestWithMeta(method, path, body);
        return result.body;
    }

    async _requestWithMeta(method, path, body, extraHeaders = undefined) {
        const headers = { Accept: 'application/json', ...(extraHeaders || {}) };
        if (body !== undefined) {
            headers['Content-Type'] = 'application/json; charset=utf-8';
        }
        if (this.token) {
            headers.Authorization = `Bearer ${this.token}`;
        }
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), this.timeoutMillis);
        try {
            const resp = await fetch(this.baseUrl + path, {
                method,
                headers,
                body: body !== undefined ? JSON.stringify(body) : undefined,
                signal: controller.signal,
            });
            if (resp.status === 304) {
                return { status: 304, etag: resp.headers.get('etag') || '', body: null };
            }
            const text = await resp.text();
            let parsed = {};
            if (text) {
                try {
                    parsed = JSON.parse(text);
                } catch {
                    parsed = { code: 'HTTP_ERROR', message: text };
                }
            }
            if (!resp.ok) {
                throw new RoverNameserverError(
                    resp.status,
                    parsed.code || 'HTTP_ERROR',
                    parsed.message || resp.statusText,
                    parsed,
                );
            }
            return { status: resp.status, etag: resp.headers.get('etag') || '', body: parsed };
        } finally {
            clearTimeout(timer);
        }
    }
}
