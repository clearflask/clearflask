// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import * as Sentry from "@sentry/node";
import {Integrations} from "@sentry/tracing";
import cluster from 'cluster';
import compression from 'compression';
import cookieParser from 'cookie-parser';
import {constants} from 'crypto';
import express from 'express';
import fs from 'fs';
import http from 'http';
import https from 'https';
import path from 'path';
import process from 'process';
import serveStatic from 'serve-static';
import v8 from 'v8';
import {isSelfHostLike} from '../common/util/detectEnv';
import {createI18nHandler} from '../i18n-ssr';
import acmeChallenge from './acmeChallenge';
import { getClientKey } from './banlist';
import {injectClientGlobals} from './clientGlobals';
import connectConfig from './config';
import httpx from './httpx';
import reactRenderer, {replaceParentDomain} from './renderer';
import ServerConnect from './serverConnect';
import sniCallback from './sniCallback';
import {headerLimitOptions, onClientError} from './cookies';
import {connectTokenHeader, createApiProxy} from './apiProxy';
import {getRequestBodyLimits} from './requestBody';
import requestGuard from './requestGuard';
import {asyncHandler, getHostname, getHstsPolicy, hostCacheControl, isUnframeable} from './requestUtil';
import { createRobotsCheck } from './robots';

// Reports go to ClearFlask, so self-hosted installations do not send any
if (!isSelfHostLike()) {
  Sentry.init({
    dsn: "https://600460a790e34b3e884ebe25ed26944d@o934836.ingest.sentry.io/5884409",
    integrations: [new Integrations.Express()],
    tracesSampleRate: 0.1,
    environment: process.env.ENV,
  });
}

const urlsSkipCache = new Set([
  '/index.html',
  '/service-worker.js',
  '/sw.js',
  '/asset-manifest.json',
]);

const createConnectApiProxy = () => createApiProxy(
  connectConfig.apiBasePath,
  getRequestBodyLimits(connectConfig.workerCount, connectConfig.maxRequestBodyMb));

const cacheReplaceAndSend = {};
function replaceAndSend(res, filePath) {
  if (!!cacheReplaceAndSend[filePath]) {
    res.send(cacheReplaceAndSend[filePath]);
  } else {
    fs.readFile(path.resolve(connectConfig.publicPath, filePath), 'utf8', (err, data) => {
      if (err) {
        res.sendStatus(404);
      } else {
        const replaced = replaceParentDomain(data);
        cacheReplaceAndSend[filePath] = filePath === 'index.html' ? injectClientGlobals(replaced) : replaced;
        res.send(cacheReplaceAndSend[filePath]);
      }
    });
  }
}

const checkRobots = createRobotsCheck(async slug => !!(await ServerConnect.get().dispatch().robotsConnect({
  slug,
}, undefined, {
  [connectTokenHeader]: connectConfig.connectToken,
})).index);

function addHealthRoute(server: express.Express, serverApi: ReturnType<typeof createApiProxy>) {
  server.get('/api/health', function (req, res) {
    serverApi.web(req, res);
  });
}

function addAcmeRoute(server) {
  server.get('/.well-known/acme-challenge/:key', asyncHandler(acmeChallenge));
}

/**
 * Baseline response headers. The Java side sets HSTS and nosniff on /api already; the pages Connect renders
 * had none, which left the dashboard and billing pages clickjackable and let browsers sniff content types.
 */
function securityHeaders(req, res, next) {
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Referrer-Policy', 'strict-origin-when-cross-origin');
  const hostname = getHostname(req.headers);
  // Browsers ignore HSTS over plain http, so http-only self-host installs are unaffected.
  res.setHeader('Strict-Transport-Security', getHstsPolicy(hostname));
  if (isUnframeable(hostname, req.path)) {
    res.setHeader('X-Frame-Options', 'SAMEORIGIN');
    res.setHeader('Content-Security-Policy', "frame-ancestors 'self'");
  }
  next();
}

function createApp(serverApi: ReturnType<typeof createApiProxy>) {
  const serverApp = express();
  const reactRender = reactRenderer();

  serverApp.use(requestGuard());
  serverApp.use(securityHeaders);
  serverApp.use(cookieParser());
  serverApp.use(compression({
    filter: (req, res) => {
      // Do not compress Server-Sent Events
      if (res.getHeader('Content-Type') === 'text/event-stream') {
        return false;
      }
      return compression.filter(req, res);
    }
  }));

  // Health check and acme challenge before http->https redirect
  addHealthRoute(serverApp, serverApi);
  addAcmeRoute(serverApp);

  // Redirect http to https
  if (connectConfig.forceRedirectHttpToHttps) {
    serverApp.set('trust proxy', true);
    serverApp.use((req, res, next) => {
      if (req.secure) return next();
      res.set('Cache-Control', 'no-store');
      res.redirect('https://' + req.headers.host + req.url);
    });
  }

  serverApp.get('/robots.txt', asyncHandler(async (req, res) => {
    res.header('Cache-Control', hostCacheControl(req.headers, 'public, max-age=0'));
    const hostname = getHostname(req.headers);
    const result = hostname === connectConfig.parentDomain.toLowerCase()
      ? 'allow'
      : await checkRobots(hostname, getClientKey(
        req.socket.remoteAddress,
        req.get('x-forwarded-for'),
        process.env.CLEARFLASK_TRUSTED_PROXY_COUNT));
    if (result === 'limited') {
      res.header('Retry-After', '60');
      res.sendStatus(429);
      return;
    }
    res.sendFile(path.resolve(connectConfig.publicPath,
      result === 'allow' ? 'robots.txt' : 'robots-deny.txt'));
  }));

  if (connectConfig.parentDomain !== 'clearflask.com') {
    ['asset-manifest.json', 'index.html', 'api/openapi.yaml'].forEach(file => {
      serverApp.get(`/${file}`, function (req, res) {
        replaceAndSend(res, file);
      });
    });
  } else {
    serverApp.get('/api/openapi.yaml', function (req, res) {
      res.header('Cache-Control', `public, max-age=${7 * 24 * 60 * 60}`);
      res.sendFile(path.resolve(connectConfig.publicPath, 'api', 'openapi.yaml'));
    });
  }

  serverApp.use(serveStatic(connectConfig.publicPath, {
    index: false,
    maxAge: '7d',
    setHeaders: (res, path, stat) => {
      if (urlsSkipCache.has(path)) {
        res.header('Cache-Control', 'public, max-age=0');
      }
    },
  }));

  // A file of another build, the page renderer would answer with a page instead
  serverApp.use(/^\/static\/(js|css|media)\//, (req, res) => {
    res.header('Cache-Control', 'no-store');
    res.sendStatus(404);
  });

  serverApp.all(/^\/api\/./, function (req, res) {
    serverApi.web(req, res);
  });

  serverApp.use(createI18nHandler());

  serverApp.all('/*', asyncHandler(reactRender));

  // Malformed percent-encoding in the path; Express already answers 400 but
  // would print a stack trace for every scanner request.
  serverApp.use((err, req, res, next) => {
    if (!(err instanceof URIError)) return next(err);
    res.status(400).send('Bad request');
  });

  serverApp.on('error', function (err) {
    console.error('Failed with', err);
  });

  return serverApp;
}

if (!connectConfig.disableAutoFetchCertificate) {
  // Spin up cluster
  if (cluster.isMaster) {
    // Cap each worker's heap. Without a cap a leaking worker grows until the
    // kernel swaps the whole host to a standstill and only then OOM-kills it;
    // the site is unreachable for the hour in between. With one, V8 aborts the
    // worker the moment it cannot free enough, and the master replaces it.
    cluster.setupMaster({
      execArgv: [...process.execArgv, `--max-old-space-size=${connectConfig.workerHeapMb}`],
    });

    // Liveness: ping every worker over IPC. A worker whose event loop has
    // stalled — GC thrash near its heap limit, a runaway render — still holds
    // its share of accepted connections, so every request routed to it hangs.
    // The process is alive as far as the cluster is concerned, which is why the
    // exit handler below never fires for it. Kill it and let that handler
    // replace it. The clock starts at fork, so a worker that never comes up
    // at all is caught too.
    const pingIntervalMs = 10 * 1000;
    const pingTimeoutMs = 60 * 1000;
    const lastSeen = new Map<number, number>();
    cluster.on('fork', worker => lastSeen.set(worker.id, Date.now()));
    cluster.on('exit', worker => lastSeen.delete(worker.id));

    // Fork workers
    for (let i = 0; i < Math.max(1, connectConfig.workerCount); i++) {
      cluster.fork();
    }

    setInterval(() => {
      const now = Date.now();
      Object.values(cluster.workers || {}).forEach(worker => {
        if (!worker || worker.isDead() || worker.exitedAfterDisconnect) return;
        const seen = lastSeen.get(worker.id);
        if (seen !== undefined && now - seen > pingTimeoutMs) {
          console.error(`worker ${worker.process.pid} unresponsive for ${Math.round((now - seen) / 1000)}s, killing it`);
          lastSeen.delete(worker.id);
          worker.process.kill('SIGKILL');
          return;
        }
        try {
          worker.send({ type: 'ping' });
        } catch (e) {
          // IPC channel already gone; the exit handler takes it from here.
        }
      });
    }, pingIntervalMs);

    // Rotation: a worker whose memory has crept up asks to be recycled before
    // it hits the cap. Start its replacement first and retire the old worker
    // only once the new one is listening, so capacity never drops. One
    // rotation at a time — under a flood every worker would ask at once, and
    // forking them all simultaneously is its own outage.
    let rotating = false;
    const rotate = (worker: cluster.Worker, reason: string) => {
      if (rotating || worker.isDead() || worker.exitedAfterDisconnect) return;
      rotating = true;
      console.warn(`worker ${worker.process.pid} asked to be recycled (${reason}), starting replacement`);
      const replacement = cluster.fork();
      const finish = (ok: boolean) => {
        replacement.removeListener('listening', onListening);
        replacement.removeListener('exit', onExit);
        rotating = false;
        if (!ok) return;
        console.warn(`worker ${replacement.process.pid} is listening, retiring worker ${worker.process.pid}`);
        if (!worker.isDead()) worker.disconnect();
      };
      const onListening = () => finish(true);
      const onExit = () => finish(false);
      replacement.once('listening', onListening);
      replacement.once('exit', onExit);
    };

    cluster.on('message', (worker, message) => {
      if (message?.type === 'pong') {
        lastSeen.set(worker.id, Date.now());
      } else if (message?.type === 'recycle') {
        rotate(worker, message.reason);
      }
    });

    // Replace a dead worker instead of taking the site down with it. Whatever
    // killed one worker — an unlucky socket, a single bad request — usually has
    // nothing to do with the others, and the connections they are serving do
    // not deserve to be dropped for it.
    //
    // A worker that dies immediately and repeatedly is a different problem: the
    // process cannot start at all (bad config, port already bound), and
    // reforking would spin. Past that point, stop and let the service manager
    // restart the whole thing cleanly.
    const crashWindowMs = 60 * 1000;
    const crashLimit = 10;
    const recentDeaths: number[] = [];

    cluster.on('exit', (worker, code, signal) => {
      if (worker.exitedAfterDisconnect) {
        // Asked to stop, not a fault.
        return;
      }

      const now = Date.now();
      while (recentDeaths.length > 0 && now - recentDeaths[0] > crashWindowMs) {
        recentDeaths.shift();
      }
      recentDeaths.push(now);

      if (recentDeaths.length >= crashLimit) {
        console.error(`worker ${worker.process.pid} died (${signal || code});`
          + ` ${recentDeaths.length} deaths within ${crashWindowMs / 1000}s, giving up`);
        process.exit(42);
      }

      console.warn(`worker ${worker.process.pid} died (${signal || code}), replacing it`);
      cluster.fork();
    });
    console.log(`Master started (${process.env.ENV})`);
  }
  if (cluster.isWorker || process.env.ENV === 'test') {

    // API proxy
    const serverApi = createConnectApiProxy();

    // App
    const serverApp = createApp(serverApi);

    // Http Listener
    const serverHttpListener = express();
    addHealthRoute(serverHttpListener, serverApi)
    addAcmeRoute(serverHttpListener);
    serverHttpListener.use(serverApp);

    // Http
    const serverHttp = http.createServer(headerLimitOptions, serverHttpListener);

    // Https
    const serverHttps = https.createServer({
      ...headerLimitOptions,
      SNICallback: sniCallback,
      // No browser renegotiates, and it has been a way to crash the process.
      secureOptions: constants.SSL_OP_NO_RENEGOTIATION,
    }, serverApp);

    // Http(s)
    const serverHttpx = httpx.createServer(serverHttp, serverHttps);

    // A client vanishing mid-connection — an abandoned TLS handshake, a closed
    // tab, a scanner hanging up — surfaces as an 'error' on the socket. Node
    // throws any 'error' event that has no listener, so a single reset would
    // otherwise take the worker, and with it every other connection this
    // process is serving. These are routine, so drop them silently; faults on
    // the listeners themselves stay visible.
    [serverHttp, serverHttps, serverHttpx].forEach(server => {
      server.on('connection', socket => socket.on('error', () => { }));
      server.on('secureConnection', socket => socket.on('error', () => { }));
      server.on('tlsClientError', () => { });
      server.on('clientError', (err, socket) => onClientError(err, socket));
      server.on('error', err => console.error('Listener error', err));
    });
    serverHttpx.listen(connectConfig.listenPort, () => {
      console.info("Http(s) on", connectConfig.listenPort);
    });

    // WebSockets
    serverHttpx.on('upgrade', function (req, socket, head) {
      serverApi.ws(req, socket, head);
    });

    // Servers
    serverHttp.listen(9080, "0.0.0.0", function () {
      console.info("Http on", (serverHttp as any).address?.()?.port);
    });
    serverHttps.listen(9443, "0.0.0.0", function () {
      console.info("Https on", (serverHttps as any).address?.()?.port);
    });

    if (cluster.isWorker) {
      process.on('message', message => {
        if (message?.type === 'ping') process.send?.({ type: 'pong' });
      });

      // Once the master retires this worker, the servers stop accepting and the
      // process exits when its last connection closes — but idle keep-alive
      // sockets and event streams never close on their own. Give in-flight
      // work a grace period, then go.
      cluster.worker.on('disconnect', () => {
        setTimeout(() => process.exit(0), 30 * 1000).unref();
      });

      // Ask for a rotation when the heap has grown into the top quarter of its
      // limit on two consecutive samples (one spike of concurrent renders
      // should not count), or when non-heap memory has ballooned past it.
      // heap_size_limit reflects --max-old-space-size, or V8's default without it.
      const heapLimit = v8.getHeapStatistics().heap_size_limit;
      const recycleHeapAt = heapLimit * 0.75;
      const recycleRssAt = heapLimit * 1.25;
      // The master serves one rotation at a time and drops requests that
      // arrive during another, so keep asking once a minute until retired.
      const sampleIntervalMs = 15 * 1000;
      const minAgeMs = 2 * 60 * 1000;
      const reaskMs = 60 * 1000;
      const startedAt = Date.now();
      const toMb = (bytes: number) => Math.round(bytes / 1024 / 1024);
      let samplesOver = 0;
      let samples = 0;
      let lastRecycleRequestAt = 0;
      setInterval(() => {
        const now = Date.now();
        const { heapUsed, rss } = process.memoryUsage();
        const summary = `heap ${toMb(heapUsed)}MB of ${toMb(heapLimit)}MB, rss ${toMb(rss)}MB`;
        if (++samples % 40 === 0) console.info(`Worker #${cluster.worker.id} memory: ${summary}`);
        samplesOver = (heapUsed > recycleHeapAt || rss > recycleRssAt) ? samplesOver + 1 : 0;
        if (samplesOver >= 2 && now - startedAt > minAgeMs && now - lastRecycleRequestAt > reaskMs) {
          lastRecycleRequestAt = now;
          process.send?.({ type: 'recycle', reason: summary });
        }
      }, sampleIntervalMs).unref();
    }

    console.log(`Worker started #${cluster.isWorker ? cluster.worker.id : 'test'}`);
  }
} else {
  http.createServer(headerLimitOptions, createApp(createConnectApiProxy())).listen(9080, "0.0.0.0", function () {
    console.info(`App on 9080 (${process.env.ENV})`);
  });
}