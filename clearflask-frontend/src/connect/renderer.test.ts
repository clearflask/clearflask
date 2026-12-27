/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import fs from 'fs';
import os from 'os';
import path from 'path';

jest.mock('./config', () => ({ __esModule: true, default: {} }));
// Backend that never answers, so renders pile up
const mockPileUp = ({ awaitPromises }) => { awaitPromises.push(new Promise(() => { })); return ''; };
let mockRenderIndexSsr: (props: any) => string = mockPileUp;
jest.mock('../index-ssr', () => ({ renderIndexSsr: props => mockRenderIndexSsr(props) }));

const RAW_HTML = '<html lang="en"><head><title>x</title><script defer="defer" src="https://clearflask.com/main.js"></script></head><body></body></html>';
const previousEnv = process.env.ENV;
let publicPath: string;
const publicPaths: string[] = [];

beforeEach(() => {
  jest.resetModules();
  jest.useFakeTimers();
  jest.spyOn(console, 'warn').mockImplementation(() => { });
  publicPath = fs.mkdtempSync(path.join(os.tmpdir(), 'connect-'));
  publicPaths.push(publicPath);
  fs.writeFileSync(path.join(publicPath, 'index.html'), RAW_HTML);
  fs.writeFileSync(path.join(publicPath, 'loadable-stats.json'), JSON.stringify({
    namedChunkGroups: { main: { assets: [], chunks: [], childAssets: {} } }, chunks: [], publicPath: '/', assetsByChunkName: {},
  }));
});

afterEach(() => {
  jest.useRealTimers();
  jest.restoreAllMocks();
  process.env.ENV = previousEnv;
});

// Not after each test, as the renderer may still be reading
afterAll(() => publicPaths.forEach(dir => {
  fs.readdirSync(dir).forEach(file => fs.unlinkSync(path.join(dir, file)));
  fs.rmdirSync(dir);
}));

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

test.each<[string, () => string]>([
  ['throws', () => { throw new Error('Render failed'); }],
  ['keeps asking for more', () => ''],
])('a failed call is not left unhandled when the render %s', async (name, finish) => {
  jest.useRealTimers();
  jest.spyOn(console, 'error').mockImplementation(() => { });
  jest.spyOn(console, 'info').mockImplementation(() => { });
  const added: Promise<any>[] = [];
  const claimed = new Set<Promise<any>>();
  mockRenderIndexSsr = ({ awaitPromises }) => {
    const call = new Promise((_, reject) => setTimeout(() => reject({ status: 400 }), 5));
    const originalThen = call.then;
    call.then = function (this: any, ...args: any[]) { claimed.add(call); return originalThen.apply(this, args as any); } as any;
    added.push(call);
    awaitPromises.push(call);
    return finish();
  };
  try {
    process.env.ENV = 'selfhost';
    Object.assign(require('./config').default, { publicPath, parentDomain: 'example.com' });
    const req = { app: { settings: {} }, protocol: 'http', headers: { host: 'example.com' }, socket: { remoteAddress: '127.0.0.1' }, path: '/', url: '/', i18n: { language: 'en', services: { resourceStore: { data: {} } } } };
    await new Promise<void>((resolve, reject) => {
      const res: any = { locals: {}, header: jest.fn(), vary: jest.fn(), status: jest.fn(), writeHead: jest.fn(), end: () => resolve() };
      require('./renderer').default()(req, res, reject);
    });
    expect(added.length).toBeGreaterThan(0);
    expect(claimed.size).toBe(added.length);
  } finally {
    mockRenderIndexSsr = mockPileUp;
  }
});

test('page is served in the language of the visitor', async () => {
  jest.useRealTimers();
  mockRenderIndexSsr = () => '';
  try {
    process.env.ENV = 'selfhost';
    Object.assign(require('./config').default, { publicPath, parentDomain: 'example.com', githubAppName: 'my-app' });
    const request = async () => {
      const i18n = { language: 'ar', services: { resourceStore: { data: {} } } };
      const req = { app: { settings: {} }, protocol: 'http', headers: { host: 'example.com' }, socket: { remoteAddress: '127.0.0.1' }, path: '/', url: '/', i18n };
      return await new Promise<string>((resolve, reject) => {
        const res: any = { locals: {}, header: jest.fn(), vary: jest.fn(), status: jest.fn(), writeHead: jest.fn(), end: resolve };
        require('./renderer').default()(req, res, reject);
      });
    };
    const html = await request();
    expect(html).toContain('<html lang="ar">');
    expect(html).toContain('"githubAppName":"my-app"');
  } finally {
    mockRenderIndexSsr = mockPileUp;
  }
});

test('user content that looks like a template placeholder is left as is', async () => {
  jest.useRealTimers();
  jest.spyOn(console, 'info').mockImplementation(() => { });
  mockRenderIndexSsr = ({ renderResult, storesState }) => {
    renderResult.title = '%SCRIPT_TAGS% $& | Project';
    renderResult.extractor.getScriptTags = () => '<script src="/main.js"></script>';
    storesState.serverStores = { project: { getState: () => ({ name: '%I18N_INIT_LNG%' }) } };
    return '<img alt="%STORE_CONTENT%">';
  };
  try {
    process.env.ENV = 'selfhost';
    Object.assign(require('./config').default, { publicPath, parentDomain: 'example.com' });
    fs.writeFileSync(path.join(publicPath, 'index.html'), '<html><head><title>x</title><link id="favicon"></head><body><div id="mainScreen"></div></body></html>');
    const req = { app: { settings: {} }, protocol: 'http', headers: { host: 'example.com' }, socket: { remoteAddress: '127.0.0.1' }, path: '/', url: '/', i18n: { language: 'en', services: { resourceStore: { data: {} } } } };
    const html = await new Promise<string>((resolve, reject) => {
      const res: any = { locals: {}, header: jest.fn(), vary: jest.fn(), status: jest.fn(), writeHead: jest.fn(), end: resolve };
      require('./renderer').default()(req, res, reject);
    });
    expect(html).toContain('<title>%SCRIPT_TAGS% $&amp; | Project</title>');
    expect(html).toContain('<img alt="%STORE_CONTENT%">');
    expect(html.split('<script src="/main.js"></script>')).toHaveLength(2);
    expect(html.split('id="__SSR_STORE_INITIAL_STATE__"')).toHaveLength(2);
    expect(html.split('id="__SSR_I18N_INIT_LNG__"')).toHaveLength(2);
  } finally {
    mockRenderIndexSsr = mockPileUp;
  }
});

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

describe('rendered page', () => {
  const requestPage = async (host: string, renderIndexSsr: (props: any) => string, parentDomain = 'example.com') => {
    jest.useRealTimers();
    jest.spyOn(console, 'info').mockImplementation(() => { });
    mockRenderIndexSsr = renderIndexSsr;
    try {
      process.env.ENV = 'selfhost';
      Object.assign(require('./config').default, { publicPath, parentDomain });
      const req = { app: { settings: {} }, protocol: 'https', headers: { host }, socket: { remoteAddress: '127.0.0.1' }, path: '/post/x', url: '/post/x?a=b', i18n: { language: 'en', services: { resourceStore: { data: {} } } } };
      return await new Promise<any>((resolve, reject) => {
        const res: any = { locals: {}, header: jest.fn(), vary: jest.fn(), status: jest.fn(), writeHead: jest.fn(), end: () => resolve(res) };
        require('./renderer').default()(req, res, reject);
      });
    } finally {
      mockRenderIndexSsr = mockPileUp;
    }
  };
  const notFound = ({ staticRouterContext }) => { Object.assign(staticRouterContext, { statusCode: 404, projectNotFound: true }); return ''; };

  test('is not reused for another language', async () => {
    const res = await requestPage('feedback.example.com', () => '');
    expect(res.vary.mock.calls).toEqual([['Cookie'], ['Accept-Language']]);
  });
  test('without a project leads from www to the bare domain', async () => {
    const res = await requestPage('www.acme.com', notFound);
    expect(res.writeHead).toHaveBeenCalledWith(302, { Location: 'https://acme.com/post/x?a=b', 'Cache-Control': 'no-store' });
  });
  test.each<[string, (props: any) => string, string]>([
    ['www.acme.com', () => '', 'example.com'],
    ['acme.com', notFound, 'example.com'],
    ['www.example.com', notFound, 'www.example.com'],
  ])('is served on %s', async (host, renderIndexSsr, parentDomain) => {
    const res = await requestPage(host, renderIndexSsr, parentDomain);
    expect(res.writeHead.mock.calls[0][1]).not.toHaveProperty('Location');
  });
});
