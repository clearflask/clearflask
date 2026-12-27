/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import express from 'express';
import http from 'http';
import { AddressInfo } from 'net';
import { recordHostNotFound } from './banlist';
import connectConfig from './config';
import requestGuard from './requestGuard';

const config = { ...connectConfig, parentDomain: 'example.com', forceRedirectHttpToHttps: true, trustForwardedHost: undefined };
const servers: http.Server[] = [];

// Stands in for the renderer: no host has a project, and only the dashboard renders without one
async function start(selfHost: boolean) {
  const app = express();
  app.use(requestGuard(config, selfHost));
  app.use((req, res) => {
    if (req.path === '/dashboard') {
      res.send('dashboard');
      return;
    }
    res.locals.projectNotFound = true;
    res.status(404).send('rendered');
  });
  const server = http.createServer(app);
  servers.push(server);
  await new Promise<void>(resolve => server.listen(0, '127.0.0.1', () => resolve()));
  return (path: string, headers: http.OutgoingHttpHeaders) => new Promise<{ status?: number, body: string, cacheControl?: string }>((resolve, reject) => {
    http.get({ host: '127.0.0.1', port: (server.address() as AddressInfo).port, path, headers, agent: false }, res => {
      let body = '';
      res.on('data', chunk => body += chunk);
      res.on('end', () => resolve({ status: res.statusCode, body, cacheControl: res.headers['cache-control'] }));
    }).on('error', reject);
  });
}

afterAll(() => Promise.all(servers.map(server => new Promise(resolve => server.close(resolve)))));

test('cloud short-circuits a host without a project', async () => {
  const get = await start(false);
  expect((await get('/embed-status/post/x', { host: 'cloud-missing.org' })).body).toBe('rendered');
  expect(await get('/dashboard', { host: 'cloud-missing.org' }))
    .toEqual({ status: 404, body: 'Not found', cacheControl: 'public, max-age=60' });
});

test('self-host keeps the dashboard reachable on a host without a project', async () => {
  const get = await start(true);
  for (const host of ['192.168.1.5', 'selfhost-missing.org', 'missing.example.com']) {
    expect((await get('/embed-status/post/x', { host })).status).toBe(404);
    expect(await get('/dashboard', { host })).toMatchObject({ status: 200, body: 'dashboard' });
  }
});

test('not found answer chosen by the forwarded host is not stored', async () => {
  const get = await start(true);
  recordHostNotFound('forwarded-missing.org');
  expect(await get('/', { host: 'feedback.customer.org', 'x-forwarded-host': 'forwarded-missing.org' }))
    .toEqual({ status: 404, body: 'Not found', cacheControl: 'private, no-store' });
});
