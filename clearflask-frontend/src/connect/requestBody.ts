import http from 'http';
import { PassThrough, Readable } from 'stream';
import { getBanClient } from './banlist';

const MB = 1024 * 1024;

export interface RequestBodyLimits {
  // Bodies up to this size are received in full before the API server is
  // contacted. Covers everything but file uploads.
  bufferBytes: number;
  // Across all requests in this worker; above it, bodies are streamed instead.
  totalBufferBytes: number;
  // Time to receive the whole body.
  timeoutMs: number;
  uploadTimeoutMs: number;
  // Time a client may keep sending after it has been answered.
  answeredTimeoutMs: number;
  // Streamed bodies one client can have in progress at once in this worker.
  maxStreamedPerClient: number;
}

const DEFAULT_LIMITS: RequestBodyLimits = {
  bufferBytes: 2 * MB,
  totalBufferBytes: 32 * MB,
  timeoutMs: 60 * 1000,
  uploadTimeoutMs: 10 * 60 * 1000,
  answeredTimeoutMs: 5 * 1000,
  maxStreamedPerClient: 10,
};

const UPLOAD_PATH = /^\/api\/v1\/project\/[^/;]+\/(content\/upload|profilepic\/upload|admin\/content\/uploadAs|admin\/profilepic\/uploadAs)\/?$/;
const IMPORT_PATH = /^\/api\/v1\/project\/[^/;]+\/admin\/import\/post\/?$/;

/**
 * The API server dedicates a thread to a request for as long as its body is
 * being received, so a handful of clients that send slowly can take all of
 * them. Receive the body here first, where waiting is cheap, and bound the
 * bodies that are too large for that.
 *
 * The timers cannot be replaced by the server's requestTimeout: the servers
 * behind httpx only ever adopt sockets, and Node does not enforce it then.
 */
export function createRequestBodyReceiver(limits: RequestBodyLimits = DEFAULT_LIMITS) {
  let totalBuffered = 0;
  const streamedByClient = new Map<string, number>();

  // Calls forward once, with the body to send if it was already taken off req.
  return (req: http.IncomingMessage, res: http.ServerResponse, forward: (body?: Readable) => void) => {
    const contentLength = Number(req.headers['content-length'] || 0);
    if (!contentLength && req.headers['transfer-encoding'] === undefined) {
      forward();
      return;
    }

    const path = ((req as any).originalUrl || req.url || '').split('?')[0];
    const isImport = IMPORT_PATH.test(path);
    const isUpload = UPLOAD_PATH.test(path);

    let chunks: Buffer[] = [];
    let buffered = 0;
    let timer: NodeJS.Timeout | undefined;
    let streamedClient: string | undefined;

    const releaseBuffer = () => {
      totalBuffered -= buffered;
      buffered = 0;
      chunks = [];
    };
    // The body has been received or never will be
    const settle = () => {
      if (timer) clearTimeout(timer);
      timer = undefined;
      if (streamedClient !== undefined) {
        const count = (streamedByClient.get(streamedClient) || 1) - 1;
        if (count > 0) streamedByClient.set(streamedClient, count);
        else streamedByClient.delete(streamedClient);
        streamedClient = undefined;
      }
    };
    const reject = (status: number, userFacingMessage: string) => {
      res.writeHead(status, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ userFacingMessage }));
    };
    // An answer does not end the request while its body is still arriving.
    // Leave the client a moment to read the answer before hanging up.
    const hangUpOnceAnswered = () => {
      res.once('finish', () => {
        if (req.complete) return;
        setTimeout(() => !req.complete && req.destroy(), limits.answeredTimeoutMs).unref();
      });
    };

    const stream = () => {
      const client = getBanClient(req.socket.remoteAddress, req.headers['x-forwarded-for'] as string | undefined, process.env.CLEARFLASK_TRUSTED_PROXY_COUNT);
      if (client) {
        const key = `${client.ip} ${client.forwardedFor || ''}`;
        const count = streamedByClient.get(key) || 0;
        if (count >= limits.maxStreamedPerClient) {
          releaseBuffer();
          settle();
          hangUpOnceAnswered();
          req.resume();
          reject(429, 'Too many uploads at once, please try again later');
          return;
        }
        streamedByClient.set(key, count + 1);
        streamedClient = key;
      }
      // The API server answers before reading the body if access is denied, but
      // then keeps discarding what still arrives.
      hangUpOnceAnswered();
      if (!chunks.length) {
        forward();
        return;
      }
      const body = new PassThrough();
      chunks.forEach(chunk => body.write(chunk));
      releaseBuffer();
      req.pipe(body);
      forward(body);
    };

    const onData = (chunk: Buffer) => {
      chunks.push(chunk);
      buffered += chunk.length;
      totalBuffered += chunk.length;
      if (buffered > limits.bufferBytes || totalBuffered > limits.totalBufferBytes) {
        req.removeListener('data', onData);
        req.removeListener('end', onEnd);
        req.pause();
        stream();
      }
    };
    const onEnd = () => {
      const body = new PassThrough();
      chunks.forEach(chunk => body.write(chunk));
      body.end();
      releaseBuffer();
      forward(body);
    };

    req.once('end', settle);
    req.once('aborted', () => { releaseBuffer(); settle(); });
    res.once('close', () => { releaseBuffer(); settle(); });

    // The API server reads an import only as fast as it processes the rows
    if (!isImport) {
      timer = setTimeout(() => {
        req.removeListener('data', onData);
        req.removeListener('end', onEnd);
        releaseBuffer();
        settle();
        if (res.headersSent) {
          req.destroy();
          return;
        }
        // Also aborts the request to the API server, if there is one already
        res.once('finish', () => req.destroy());
        reject(408, 'Request took too long to send, please try again');
      }, isUpload ? limits.uploadTimeoutMs : limits.timeoutMs);
    }

    if (isImport || isUpload || contentLength > limits.bufferBytes) {
      stream();
      return;
    }

    req.on('data', onData);
    req.once('end', onEnd);
  };
}
