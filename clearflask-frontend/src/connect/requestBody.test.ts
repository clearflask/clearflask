import * as assert from 'assert';
import http from 'http';
import httpp from 'http-proxy';
import https from 'https';
import net, { AddressInfo } from 'net';
import httpx from './httpx';
import { createRequestBodyReceiver } from './requestBody';
import { createVisitorFetch } from './visitorFetch';

const UPLOAD = '/api/v1/project/p/content/upload';
const LOGIN = '/api/v1/admin/account/login';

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

// Same wiring as in connect.ts, in front of an API server that echoes the size
// of the body, or denies access without reading it
async function setup() {
  const api = { started: 0, open: 0 };
  const apiServer = http.createServer((req, res) => {
    api.started++;
    api.open++;
    req.socket.once('close', () => api.open--);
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
    req.on('data', chunk => size += chunk.length);
    req.on('end', () => res.end(`${req.method} ${size}`));
  });
  const apiPort = await listen(apiServer);

  const proxy = httpp.createProxyServer({ xfwd: true });
  proxy.on('error', (err, req, res: any) => res.destroy());
  const receiveBody = createRequestBodyReceiver({
    bufferBytes: 1000,
    totalBufferBytes: 1500,
    timeoutMs: 400,
    uploadTimeoutMs: 1500,
    answeredTimeoutMs: 200,
    maxStreamedPerClient: 2,
  });
  const listener: http.RequestListener = (req, res) => receiveBody(req, res, buffer =>
    proxy.web(req, res, { target: `http://127.0.0.1:${apiPort}`, buffer }));
  const server = httpx.createServer(http.createServer(listener), https.createServer(listener));
  const port = await listen(server);
  return { api, port, close: () => { server.close(); apiServer.close(); } };
}

// Loopback is treated as a reverse proxy, which has to say who the client is
const CLIENT = '203.0.113.9';

const post = (port: number, path: string, body: string, chunked = false, method = 'POST') => new Promise<string>((resolve, reject) => {
  const req = http.request({
    port, path, method, host: '127.0.0.1', agent: false,
    headers: {
      'X-Forwarded-For': CLIENT,
      ...(chunked ? { 'Transfer-Encoding': 'chunked' } : { 'Content-Length': body.length }),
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
function drip(port: number, path: string, start: string = '', headers: string = '') {
  const socket = net.connect(port, '127.0.0.1');
  const state = { response: '', closed: false, socket };
  socket.on('error', () => { });
  socket.on('data', data => state.response += data);
  socket.write(`POST ${path} HTTP/1.1\r\nHost: localhost\r\nX-Forwarded-For: ${CLIENT}\r\n${headers}Content-Length: 900\r\n\r\n${start}`);
  const interval = setInterval(() => socket.write('a'), 50);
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
    const slow = drip(port, LOGIN, '{"email":"');
    await sleep(250);
    assert.strictEqual(slow.closed, false);
    await sleep(400);
    assert.ok(slow.response.startsWith('HTTP/1.1 408'), slow.response);
    assert.strictEqual(slow.closed, true);
    assert.strictEqual(api.started, 0);
    close();
  });

  await run('a slow upload is cut off and freed on the API server', async () => {
    const { api, port, close } = await setup();
    const slow = drip(port, UPLOAD);
    await sleep(700);
    assert.strictEqual(slow.closed, false);
    assert.strictEqual(api.open, 1);
    await sleep(1200);
    assert.ok(slow.response.startsWith('HTTP/1.1 408'), slow.response);
    assert.strictEqual(slow.closed, true);
    assert.strictEqual(api.open, 0);
    close();
  });

  await run('a client that keeps sending after being answered is hung up on', async () => {
    const { api, port, close } = await setup();
    const slow = drip(port, UPLOAD, '', 'x-denied: 1\r\n');
    await sleep(600);
    assert.ok(slow.response.startsWith('HTTP/1.1 401'), slow.response);
    assert.strictEqual(slow.closed, true);
    assert.strictEqual(api.open, 0);
    close();
  });

  await run('unfinished uploads per client are limited and released', async () => {
    const { api, port, close } = await setup();
    const first = drip(port, UPLOAD);
    const second = drip(port, UPLOAD);
    await sleep(100);
    assert.ok((await post(port, UPLOAD, 'a')).startsWith('429 '));
    assert.strictEqual(api.started, 2);
    // Everything else is still served
    assert.strictEqual(await post(port, LOGIN, 'a'), '200 POST 1');
    first.socket.destroy();
    second.socket.destroy();
    await sleep(100);
    assert.strictEqual(await post(port, UPLOAD, 'a'), '200 POST 1');
    assert.strictEqual(await post(port, UPLOAD, 'a'), '200 POST 1');
    assert.strictEqual(await post(port, UPLOAD, 'a'), '200 POST 1');
    close();
  });

  await run('buffering is bounded in total and released', async () => {
    const { api, port, close } = await setup();
    const first = drip(port, LOGIN, 'a'.repeat(800));
    const second = drip(port, LOGIN, 'a'.repeat(800));
    await sleep(100);
    assert.strictEqual(api.started, 1);
    first.socket.destroy();
    second.socket.destroy();
    await sleep(100);
    const third = drip(port, LOGIN, 'a'.repeat(800));
    await sleep(100);
    assert.strictEqual(api.started, 1);
    third.socket.destroy();
    close();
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
