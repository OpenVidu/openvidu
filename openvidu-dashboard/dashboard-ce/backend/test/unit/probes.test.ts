import type { Abortable, Db } from 'mongodb';
import request from 'supertest';
import { afterEach, describe, expect, it, vi } from 'vitest';

import { READY_PING_TIMEOUT_MS, readiness, registerProbes } from '../../src/api/probes.js';
import { RouteRegistry } from '../../src/api/route-registry.js';
import { createHttpApp } from '../../src/http/app.js';
import { silentLogger } from '../support/silent-logger.js';

const unreachable = {
	command: () => Promise.reject(new Error('connection timed out'))
} as unknown as Db;

describe('probes without MongoDB', () => {
	const registry = new RouteRegistry('ce');

	registerProbes(registry, '3.10.0', unreachable);

	const app = createHttpApp({
		logger: silentLogger(),
		appRoot: '/nonexistent',
		trustProxy: false,
		apiRouter: registry.router(() => Promise.resolve())
	});

	it('reports not ready when the ping fails', async () => {
		const response = await request(app).get('/api/v1/ready');

		expect(response.status).toBe(503);
		expect(response.body).toEqual({
			error: { code: 'NOT_READY', message: 'The dashboard is not ready', details: { checks: { mongo: 'error' } } }
		});
	});

	it('keeps liveness and the legacy health check up', async () => {
		expect((await request(app).get('/api/v1/health')).body).toEqual({ status: 'ok', version: '3.10.0' });
		expect((await request(app).get('/api/healthcheck')).status).toBe(200);
	});
});

describe('readiness', () => {
	afterEach(() => {
		vi.restoreAllMocks();
	});

	it('gives up on a ping that does not answer within the timeout', async () => {
		// A ping that only ends when its signal aborts, as the driver does with a MongoDB that never answers.
		const hanging = {
			command: (_command: unknown, options?: Abortable) =>
				new Promise((_resolve, reject) => {
					options?.signal?.addEventListener('abort', () => {
						reject(new Error('aborted'));
					});
				})
		} as unknown as Db;
		const timeout = AbortSignal.timeout.bind(AbortSignal);
		const spy = vi.spyOn(AbortSignal, 'timeout').mockImplementation(() => timeout(10));

		await expect(readiness(hanging)).resolves.toEqual({ ready: false, checks: { mongo: 'error' } });
		expect(spy).toHaveBeenCalledWith(READY_PING_TIMEOUT_MS);
	});
});
