/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import fs from 'fs';
import os from 'os';
import path from 'path';

jest.mock('./config', () => ({ __esModule: true, default: {} }));
jest.mock('../index-ssr', () => ({
  // Backend that never answers, so renders pile up
  renderIndexSsr: ({ awaitPromises }) => { awaitPromises.push(new Promise(() => { })); return ''; },
}));

const RAW_HTML = '<html><head><title>x</title><script defer="defer" src="https://clearflask.com/main.js"></script></head><body></body></html>';
const previousEnv = process.env.ENV;
let publicPath: string;

beforeEach(() => {
  jest.resetModules();
  jest.useFakeTimers();
  jest.spyOn(console, 'warn').mockImplementation(() => { });
  publicPath = fs.mkdtempSync(path.join(os.tmpdir(), 'connect-'));
  fs.writeFileSync(path.join(publicPath, 'index.html'), RAW_HTML);
  fs.writeFileSync(path.join(publicPath, 'loadable-stats.json'), JSON.stringify({
    namedChunkGroups: { main: { assets: [], chunks: [], childAssets: {} } }, chunks: [], publicPath: '/', assetsByChunkName: {},
  }));
});

afterEach(() => {
  jest.useRealTimers();
  jest.restoreAllMocks();
  process.env.ENV = previousEnv;
  fs.readdirSync(publicPath).forEach(file => fs.unlinkSync(path.join(publicPath, file)));
  fs.rmdirSync(publicPath);
});

const requestOverCapacity = async (env: string, parentDomain: string) => {
  process.env.ENV = env;
  Object.assign(require('./config').default, { publicPath, parentDomain, slackClientId: 'slack' });
  const handler = require('./renderer').default();
  const req = { app: { settings: {} }, protocol: 'http', headers: { host: parentDomain }, socket: { remoteAddress: '127.0.0.1' }, path: '/', url: '/', i18n: {} };
  for (let i = 0; i < 16; i++) handler(req, {}, jest.fn());
  return new Promise<{ status: number; html: string }>((resolve, reject) => {
    const res: any = { header: jest.fn(), status: jest.fn(), send: html => resolve({ status: res.status.mock.calls[0][0], html }) };
    handler(req, res, reject);
  });
};

test.each(['selfhost', 'platform'])('over capacity page on %s identifies the deployment before the application starts', async env => {
  const { status, html } = await requestOverCapacity(env, 'feedback.example.com');
  expect(status).toBe(503);
  const app = html.indexOf('/main.js');
  [`window.ENV='${env}'`, "window.parentDomain='feedback.example.com'", '"slackClientId":"slack"'].forEach(expected => {
    expect(html).toContain(expected);
    expect(html.indexOf(expected)).toBeLessThan(app);
  });
  expect(html).not.toContain('https://clearflask.com');
});

test('over capacity page on the hosted service keeps the defaults', async () => {
  const { html } = await requestOverCapacity('production', 'clearflask.com');
  expect(html).not.toContain('window.ENV');
  expect(html).not.toContain('window.parentDomain');
  expect(html).toContain('https://clearflask.com/main.js');
});
