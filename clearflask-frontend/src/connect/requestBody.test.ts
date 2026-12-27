import * as assert from 'assert';
import fs from 'fs';
import http from 'http';
import https from 'https';
import net, { AddressInfo } from 'net';
import os from 'os';
import path from 'path';
import { Writable } from 'stream';
import vm from 'vm';
import { createApiProxy } from './apiProxy';
import { headerLimitOptions, onClientError } from './cookies';
import httpx from './httpx';
import { getClientKey } from './banlist';
import { getRequestBodyLimits, RequestBodyLimits } from './requestBody';
import { createVisitorFetch } from './visitorFetch';

const UPLOAD = '/api/v1/project/p/content/upload';
const IMPORT = '/api/v1/project/p/admin/import/post';
const LOGIN = '/api/v1/admin/account/login';
const WEBHOOK = '/api/v1/webhook/github/project/p';

const sleep = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));
const listen = (server: any) => new Promise<number>(resolve =>
  server.listen(0, '127.0.0.1', () => resolve((server.address() as AddressInfo).port)));

let failures = 0;
async function run(name: string, fn: () => Promise<void>) {
  try {
    await fn();
    console.log(`  PASS  ${name}`);
  } catch (e) {
    failures++;
    console.error(`  FAIL  ${name}`);
    console.error(e);
  }
}

// The proxy as used in connect.ts, in front of an API server that echoes the
// size of the body, or denies access without reading it
async function setup(overrides: Partial<RequestBodyLimits> = {}) {
  const api = { started: 0, open: 0, headers: {} as http.IncomingHttpHeaders, isPaused: false, resume: [] as (() => void)[] };
  const apiServer = http.createServer((req, res) => {
    api.started++;
    api.open++;
    api.headers = req.headers;
    req.socket.once('close', () => api.open--);
    if (req.url === '/aborted') {
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      res.write('data: 1\n\n', () => req.socket.destroy());
      return;
    }
    if (req.url === '/events') {
      res.writeHead(200, { 'Content-Type': 'text/event-stream' });
      res.write('data: 1\n\n');
      setTimeout(() => res.end('data: 2\n\n'), 600);
      return;
    }
    if (req.headers['x-denied']) {
      res.writeHead(401);
      res.end('denied');
      return;
    }
    let size = 0;
    const read = () => {
      req.on('data', chunk => size += chunk.length);
      req.on('end', () => res.end(`${req.method} ${size}`));
    };
    if (api.isPaused) api.resume.push(read);
    else read();
  });
  const apiPort = await listen(apiServer);

  const tmpDir = fs.mkdtempSync(path.join(os.tmpdir(), 'request-body-test-'));
  const proxy = createApiProxy(`http://127.0.0.1:${apiPort}`, {
    maxBytes: 600000,
    maxFileBytes: 2000000,
    memoryBytes: 1000,
    totalMemoryBytes: 1500,
    totalDiskBytes: 5000000,
    diskBytesPerClient: 3000000,
    timeoutMs: 400,
    fileTimeoutMs: 1500,
    refusedTimeoutMs: 200,
    maxImports: 1,
    tmpDir,
    ...overrides,
  });
  const httpServer = http.createServer(headerLimitOptions, proxy.web);
  httpServer.on('upgrade', proxy.ws);
  const server = httpx.createServer(httpServer, https.createServer(proxy.web));
  const port = await listen(server);
  return {
    api, port, tmpDir, close: () => {
      server.close();
      apiServer.close();
      assert.deepStrictEqual(fs.readdirSync(tmpDir), []);
      fs.rmdirSync(tmpDir);
    }
  };
}

// Loopback is treated as a reverse proxy, which has to say who the client is
const CLIENT = '203.0.113.9';

const post = (port: number, path: string, body: string, chunked = false, method = 'POST', headers = {}) => new Promise<string>((resolve, reject) => {
  const req = http.request({
    port, path, method, host: '127.0.0.1', agent: false,
    headers: {
      'X-Forwarded-For': CLIENT,
      ...(chunked ? { 'Transfer-Encoding': 'chunked' } : { 'Content-Length': body.length }),
      ...headers,
    },
  }, res => {
    let text = '';
    res.on('data', chunk => text += chunk);
    res.on('end', () => resolve(`${res.statusCode} ${text}`));
  });
  req.on('error', reject);
  req.end(body);
});

// Sends the start of a body, then a byte at a time without ever finishing
function drip(port: number, path: string, start: string = '', headers: string = '', contentLength = 900) {
  const socket = net.connect(port, '127.0.0.1');
  const state = { response: '', closed: false, socket };
  socket.on('error', () => { });
  socket.on('data', data => state.response += data);
  socket.write(`POST ${path} HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-For: ${CLIENT}\r\n${headers}Content-Length: ${contentLength}\r\n\r\n${start}`);
  let left = contentLength - start.length;
  const interval = setInterval(() => left-- > 0 && socket.write('a'), 50);
  socket.on('close', () => { state.closed = true; clearInterval(interval); });
  return state;
}

(async () => {
  await run('bodies arrive intact', async () => {
    const { port, close } = await setup();
    for (const chunked of [false, true]) {
      assert.strictEqual(await post(port, LOGIN, 'a'.repeat(1000), chunked), '200 POST 1000');
      assert.strictEqual(await post(port, LOGIN, 'a'.repeat(500000), chunked), '200 POST 500000');
      assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(500000), chunked), '200 POST 500000');
    }
    assert.strictEqual(await post(port, LOGIN, 'a'.repeat(10), false, 'DELETE'), '200 DELETE 10');
    assert.strictEqual(await post(port, LOGIN, ''), '200 POST 0');
    close();
  });

  await run('a slow body never reaches the API server', async () => {
    const { api, port, close } = await setup();
    const slow = [
      drip(port, LOGIN, '{"email":"'),
      drip(port, LOGIN, 'a'.repeat(5000), '', 400000),
      drip(port, WEBHOOK, 'a'.repeat(5000), '', 400000),
    ];
    const slowFiles = [UPLOAD, IMPORT].map(path => drip(port, path, 'a'.repeat(5000), '', 400000));
    await sleep(250);
    [...slow, ...slowFiles].forEach(s => assert.strictEqual(s.closed, false));
    await sleep(550);
    slow.forEach(s => {
      assert.ok(s.response.startsWith('HTTP/1.1 408'), s.response);
      assert.strictEqual(s.closed, true);
    });
    slowFiles.forEach(s => assert.strictEqual(s.closed, false));
    await sleep(1100);
    slowFiles.forEach(s => {
      assert.ok(s.response.startsWith('HTTP/1.1 408'), s.response);
      assert.strictEqual(s.closed, true);
    });
    assert.strictEqual(api.started, 0);
    close();
  });

  await run('a body that is too large is refused', async () => {
    const { api, port, close } = await setup();
    const announced = drip(port, WEBHOOK, '', '', 600001);
    await sleep(100);
    assert.ok(announced.response.startsWith('HTTP/1.1 413'), announced.response);
    await sleep(300);
    assert.strictEqual(announced.closed, true);
    assert.ok((await post(port, LOGIN, 'a'.repeat(600001), true)).startsWith('413 '));
    assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(600001), true), '200 POST 600001');
    assert.strictEqual(api.started, 1);
    close();
  });

  await run('disk use is limited per client and released', async () => {
    const { api, port, close } = await setup();
    const big = 'a'.repeat(1400000);
    const other = { 'X-Forwarded-For': '203.0.113.10' };
    const held = [drip(port, UPLOAD, big, '', 1900000), drip(port, UPLOAD, big, '', 1900000)];
    await sleep(100);
    assert.ok((await post(port, UPLOAD, big)).startsWith('429 '));
    // A made up hop does not make it another client
    assert.ok((await post(port, UPLOAD, big, false, 'POST', { 'X-Forwarded-For': `1.2.3.4, ${CLIENT}` })).startsWith('429 '));
    assert.strictEqual(await post(port, LOGIN, 'a'), '200 POST 1');
    assert.strictEqual(await post(port, UPLOAD, big, false, 'POST', other), '200 POST 1400000');
    held.forEach(s => s.socket.destroy());
    await sleep(100);
    for (let i = 0; i < 5; i++) assert.strictEqual(await post(port, UPLOAD, big), '200 POST 1400000');
    assert.strictEqual(api.started, 7);
    close();
  });

  await run('total disk use is limited', async () => {
    const { port, close } = await setup({ totalDiskBytes: 2000000 });
    const held = drip(port, UPLOAD, 'a'.repeat(1400000), '', 1900000);
    await sleep(100);
    const other = { 'X-Forwarded-For': '203.0.113.10' };
    assert.ok((await post(port, UPLOAD, 'a'.repeat(1400000), false, 'POST', other)).startsWith('503 '));
    held.socket.destroy();
    await sleep(100);
    assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(1400000), false, 'POST', other), '200 POST 1400000');
    close();
  });

  await run('small bodies are still served when memory is used up', async () => {
    const { api, port, close } = await setup();
    const held = [drip(port, LOGIN, 'a'.repeat(800)), drip(port, LOGIN, 'a'.repeat(600))];
    await sleep(100);
    assert.strictEqual(await post(port, LOGIN, 'a'.repeat(900)), '200 POST 900');
    assert.strictEqual(api.started, 1);
    held.forEach(s => s.socket.destroy());
    close();
  });

  await run('without a temporary folder bodies are kept in memory', async () => {
    const { port, close } = await setup({ tmpDir: '/nonexistent', totalMemoryBytes: 100000 });
    assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(90000)), '200 POST 90000');
    assert.ok((await post(port, UPLOAD, 'a'.repeat(110000))).startsWith('503 '));
    assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(90000)), '200 POST 90000');
    close();
  });

  await run('a full disk is answered', async () => {
    const { api, port, close } = await setup();
    const createWriteStream = fs.createWriteStream;
    (fs as any).createWriteStream = (file: string, options: { fd: number }) => {
      fs.closeSync(options.fd);
      return new Writable({ write: (chunk, encoding, callback) => callback(new Error('ENOSPC')) });
    };
    try {
      assert.ok((await post(port, UPLOAD, 'a'.repeat(90000))).startsWith('503 '));
    } finally {
      (fs as any).createWriteStream = createWriteStream;
    }
    assert.strictEqual(await post(port, UPLOAD, 'a'.repeat(90000)), '200 POST 90000');
    assert.strictEqual(api.started, 1);
    close();
  });

  await run('imports in progress are limited until the API server is done', async () => {
    const { api, port, close } = await setup();
    api.isPaused = true;
    const left = drip(port, IMPORT, 'a'.repeat(900));
    await sleep(100);
    assert.strictEqual(api.open, 1);
    left.socket.destroy();
    await sleep(100);
    assert.strictEqual(api.open, 1);
    assert.ok((await post(port, IMPORT, 'a')).startsWith('429 '));
    api.isPaused = false;
    api.resume.forEach(resume => resume());
    await sleep(100);
    assert.strictEqual(api.open, 0);
    for (let i = 0; i < 3; i++) assert.strictEqual(await post(port, IMPORT, 'a'.repeat(500000)), '200 POST 500000');
    assert.strictEqual((await post(port, IMPORT, 'a', false, 'POST', { 'X-Denied': '1' })), '401 denied');
    assert.strictEqual(await post(port, IMPORT, 'a'), '200 POST 1');
    close();
  });

  await run('large files arrive intact', async () => {
    const { port, close } = await setup(getRequestBodyLimits(1, 50));
    assert.strictEqual(await post(port, IMPORT, 'a'.repeat(45000000), true), '200 POST 45000000');
    close();
  });

  await run('a client that leaves is not kept waiting for', async () => {
    const { api, port, close } = await setup();
    api.isPaused = true;
    const left = drip(port, LOGIN, 'a'.repeat(900));
    await sleep(100);
    assert.strictEqual(api.open, 1);
    left.socket.destroy();
    await sleep(100);
    assert.strictEqual(api.open, 0);
    close();
  });

  await run('trailer and expect headers are not forwarded', async () => {
    const { api, port, close } = await setup();
    const raw = async (request: string) => {
      const socket = net.connect(port, '127.0.0.1');
      let response = '';
      socket.on('error', () => { });
      socket.on('data', data => response += data);
      socket.write(request);
      await sleep(150);
      socket.destroy();
      return response;
    };
    assert.ok((await raw('GET /api/v1/x HTTP/1.1\r\nHost: a\r\nTrailer: q\r\n\r\n')).includes(' 200 OK'));
    assert.ok((await raw('POST /api/v1/x HTTP/1.1\r\nHost: a\r\nTrailer: q\r\nContent-Length: 2\r\n\r\nhi')).includes(' 200 OK'));
    assert.ok((await raw('POST /api/v1/x HTTP/1.1\r\nHost: a\r\nTrailer: q\r\nExpect: 100-continue\r\nContent-Length: 2\r\n\r\nhi')).includes(' 200 OK'));
    assert.strictEqual(api.started, 3);
    assert.strictEqual(api.headers.trailer, undefined);
    assert.strictEqual(api.headers.expect, undefined);
    await raw('GET /api/v1/x HTTP/1.1\r\nHost: a\r\nTrailer: q\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n\r\n');
    assert.strictEqual(api.started, 4);
    assert.strictEqual(await post(port, LOGIN, 'a'), '200 POST 1');
    close();
  });

  await run('a body is never taken for another request', async () => {
    const inner = 'POST /api/v1/inner HTTP/1.1\r\nHost: a\r\nContent-Length: 0\r\n\r\n';
    // Accepts connections and shows what was sent over each
    const received: string[] = [];
    const upstream = net.createServer(socket => {
      const index = received.push('') - 1;
      socket.on('error', () => { });
      socket.on('data', data => received[index] += data);
      setTimeout(() => socket.end('HTTP/1.1 200 OK\r\nContent-Length: 0\r\n\r\n'), 100);
    });
    const proxy = createApiProxy(`http://127.0.0.1:${await listen(upstream)}`);
    const server = http.createServer(proxy.web);
    server.on('upgrade', proxy.ws);
    const port = await listen(server);
    const send = async (request: string) => {
      received.length = 0;
      const socket = net.connect(port, '127.0.0.1');
      let response = '';
      socket.on('error', () => { });
      socket.on('data', data => response += data);
      socket.write(request);
      await sleep(200);
      socket.destroy();
      assert.ok(response.includes(' 200 OK'), response);
      assert.strictEqual(received.length, 1);
      const [head, ...rest] = received[0].split('\r\n\r\n');
      return { head: head.toLowerCase(), body: rest.join('\r\n\r\n') };
    };
    const chunked = `Transfer-Encoding: chunked\r\n\r\n${inner.length.toString(16)}\r\n${inner}\r\n0\r\n\r\n`;
    const plain = `Content-Length: ${inner.length}\r\n\r\n${inner}`;
    for (const method of ['DELETE', 'OPTIONS', 'GET', 'POST']) {
      for (const connection of ['', 'Connection: upgrade\r\n', 'Connection: keep-alive, Upgrade\r\n', 'Upgrade: h2c\r\n']) {
        for (const framed of [chunked, plain]) {
          const { head, body } = await send(`${method} /api/v1/x HTTP/1.1\r\nHost: a\r\n${connection}${framed}`);
          assert.strictEqual(body, inner);
          assert.ok(head.includes(`\r\ncontent-length: ${inner.length}`), head);
          assert.ok(!head.includes('transfer-encoding'), head);
          assert.ok(head.includes('\r\nconnection: close'), head);
          assert.ok(!head.includes('upgrade'), head);
        }
      }
      assert.ok((await send(`${method} /api/v1/x HTTP/1.1\r\nHost: a\r\nConnection: upgrade\r\n\r\n`)).head.includes('\r\nconnection: close'));
    }
    const upgrade = await send(`GET /api/v1/x HTTP/1.1\r\nHost: a\r\nConnection: Upgrade\r\nUpgrade: websocket\r\n${chunked}`);
    assert.strictEqual(upgrade.body, '');
    assert.ok(!/transfer-encoding|content-length/.test(upgrade.head), upgrade.head);
    server.close();
    upstream.close();
  });

  await run('the https policy already set wins over that of the API server', async () => {
    const upstream = http.createServer((req, res) => {
      res.setHeader('Strict-Transport-Security', 'max-age=1');
      res.end();
    });
    const proxy = createApiProxy(`http://127.0.0.1:${await listen(upstream)}`);
    const server = http.createServer((req, res) => {
      if (req.url === '/set') res.setHeader('Strict-Transport-Security', 'max-age=2');
      proxy.web(req, res);
    });
    const port = await listen(server);
    const getPolicy = (path: string) => new Promise(resolve => http.get({ port, host: '127.0.0.1', path, agent: false }, res => {
      res.resume();
      resolve(res.headers['strict-transport-security']);
    }));
    assert.strictEqual(await getPolicy('/set'), 'max-age=2');
    assert.strictEqual(await getPolicy('/unset'), 'max-age=1');
    server.close();
    upstream.close();
  });

  await run('a request that cannot be forwarded is answered', async () => {
    const proxy = createApiProxy('http://127.0.0.1:99999999');
    const server = http.createServer(proxy.web);
    const port = await listen(server);
    assert.ok((await post(port, LOGIN, 'a')).startsWith('500 '));
    assert.ok((await post(port, LOGIN, '')).startsWith('500 '));
    server.close();
  });

  await run('limits and client keys', async () => {
    assert.strictEqual(getRequestBodyLimits(2).maxImports, 4);
    assert.strictEqual(getRequestBodyLimits(64).maxImports, 1);
    assert.strictEqual(getRequestBodyLimits(2, 100).maxFileBytes, 100 * 1024 * 1024);
    assert.strictEqual(getClientKey('203.0.113.5', '1.2.3.4'), '203.0.113.5');
    assert.strictEqual(getClientKey('10.0.0.1', undefined), undefined);
    assert.strictEqual(getClientKey('10.0.0.1', '1.2.3.4, 203.0.113.5'), '203.0.113.5');
    assert.strictEqual(getClientKey('10.0.0.1', '1.2.3.4, 203.0.113.5, 10.0.0.2', '3'), '203.0.113.5');
    assert.strictEqual(getClientKey('2001:db8:1:2:3::4', undefined), getClientKey('2001:db8:1:2:ffff::9', undefined));
  });

  await run('event streams outlast the body timeout', async () => {
    const { port, close } = await setup();
    const res = await new Promise<string>((resolve, reject) => http.get({ port, host: '127.0.0.1', path: '/events', agent: false }, res => {
      let text = '';
      res.on('data', chunk => text += chunk);
      res.on('end', () => resolve(text));
    }).on('error', reject));
    assert.strictEqual(res, 'data: 1\n\ndata: 2\n\n');
    close();
  });

  await run('a response cut off by the API server is cut off for the client', async () => {
    const { port, close } = await setup();
    const isComplete = await Promise.race([
      new Promise<boolean>((resolve, reject) => http.get({ port, host: '127.0.0.1', path: '/aborted', agent: false }, res => {
        res.on('error', () => { });
        res.once('aborted', () => resolve(false));
        res.once('close', () => resolve(res.complete));
        res.resume();
      }).on('error', reject)),
      sleep(2000).then(() => { throw new Error('Left open'); }),
    ]);
    assert.strictEqual(isComplete, false);
    close();
  });

  await run('only cookies of the API are forwarded', async () => {
    const { api, port, close } = await setup();
    const big = 'a'.repeat(4000);
    const received = async (cookie: string) => {
      assert.strictEqual(await post(port, LOGIN, 'a', false, 'POST', { Cookie: cookie }), '200 POST 1');
      return api.headers.cookie;
    };
    assert.strictEqual(await received(`x=${big}; cf_act_auth=1; x-cf-lang=de; y=${big}; __Host-cf_usr_auth_p=2; cf_usr_auth_q=3`),
      '__Host-cf_usr_auth_p=2; cf_act_auth=1; cf_usr_auth_q=3');
    // Planted under a name that looks like one of ours
    assert.strictEqual(await received(`cf_usr_auth_a=${big}; cf_usr_auth_b=${big}; __Host-cf_act_auth=1`),
      `__Host-cf_act_auth=1; cf_usr_auth_a=${big}`);
    assert.strictEqual(await received('x=1'), undefined);
    // More than Node accepts by default
    const planted = ['a', 'b', 'c', 'd', 'e'].map(name => `${name}=${big}`).join('; ');
    assert.strictEqual(await received(`${planted}; __Host-cf_act_auth=1`), '__Host-cf_act_auth=1');
    // An account with many projects that signed in again last
    for (const prefix of ['__Host-', '']) {
      const projects = Array.from({ length: 100 }, (_, i) => `${prefix}cf_usr_auth_project-${i}-${'b'.repeat(18)}=${'c'.repeat(32)}`);
      const forwarded = (await received([...projects, `${prefix}cf_sup_auth=1`, `${prefix}cf_act_auth=2`].join('; ')))!.split('; ');
      assert.deepStrictEqual(forwarded.slice(0, 3), [`${prefix}cf_sup_auth=1`, `${prefix}cf_act_auth=2`, projects[0]]);
      assert.ok(forwarded.length > 60);
    }
    // Only spaces and tabs are not part of a name
    assert.strictEqual(await received('\u00a0__Host-cf_act_auth=1'), undefined);
    close();
  });

  await run('a page on our domain with too many cookies can recover', async () => {
    const request = async (servername: string, parentDomain = 'clearflask.com') => {
      const server = http.createServer(headerLimitOptions, (req, res) => res.end('ok'));
      server.on('connection', socket => { (socket as any).servername = servername; socket.on('error', () => { }); });
      server.on('clientError', (err, socket) => onClientError(err, socket as any, { parentDomain }));
      const port = await listen(server);
      const response = await new Promise<string>(resolve => {
        const socket = net.connect(port, '127.0.0.1');
        let text = '';
        socket.on('data', data => text += data);
        socket.on('error', () => { });
        socket.on('close', () => resolve(text));
        socket.on('end', () => socket.destroy());
        socket.write(`GET /dashboard HTTP/1.1\r\nHost: x\r\nCookie: x=${'a'.repeat(300000)}\r\n\r\n`);
      });
      server.close();
      return response;
    };
    const page = await request('portal.clearflask.com');
    assert.ok(page.startsWith('HTTP/1.1 431 '));
    assert.ok(page.endsWith('</html>'));

    const jar = { x: 'a'.repeat(9000), y: '1' } as { [name: string]: string };
    let reloads = 0;
    const messages: string[] = [];
    const runScript = () => vm.runInNewContext(page.match(/<script>([^]*)<\/script>/)![1], {
      document: {
        get cookie() { return Object.entries(jar).map(([name, value]) => `${name}=${value}`).join('; '); },
        set cookie(cookie: string) { if (/; Max-Age=0; Domain=clearflask.com; Path=\/api; Secure; SameSite=None$/.test(cookie)) delete jar[cookie.split('=')[0]]; },
      },
      window: { parent: { postMessage: message => messages.push(message) } },
      location: { pathname: '/api/v1/project', reload: () => reloads++ },
    });
    runScript();
    assert.deepStrictEqual([jar, reloads, messages], [{}, 1, ['cf-cookies-cleared']]);
    jar.z = '1';
    runScript();
    assert.deepStrictEqual([jar, reloads, messages.length], [{ z: '1' }, 1, 1]);

    assert.strictEqual(await request('feedback.customer.com'), '');
    assert.strictEqual(await request('example.com', 'example.com'), '');
  });

  await run('page renders forward the visitor address like the proxy does', async () => {
    let received: http.IncomingHttpHeaders = {};
    const server = http.createServer((req, res) => { received = req.headers; res.end(); });
    const url = `http://127.0.0.1:${await listen(server)}/`;
    const visitor = (remoteAddress?: string, forwardedFor?: string): any =>
      ({ socket: { remoteAddress }, headers: { 'x-forwarded-for': forwardedFor } });

    await createVisitorFetch(visitor('203.0.113.9'))(url, { headers: { accept: 'text/plain' } });
    assert.strictEqual(received['x-forwarded-for'], '203.0.113.9');
    assert.strictEqual(received['accept'], 'text/plain');
    await createVisitorFetch(visitor('203.0.113.9', '1.2.3.4'))(url);
    assert.strictEqual(received['x-forwarded-for'], '1.2.3.4,203.0.113.9');
    await createVisitorFetch(visitor(undefined, '1.2.3.4'))(url);
    assert.strictEqual(received['x-forwarded-for'], undefined);
    server.close();
  });

  if (failures > 0) {
    console.error(`\n${failures} test(s) failed`);
    process.exit(1);
  }
  console.log('\nAll request body tests passed');
  process.exit(0);
})();
