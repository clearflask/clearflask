import crypto from 'crypto';
import fs from 'fs';
import http from 'http';
import os from 'os';
import path from 'path';
import { PassThrough, Readable } from 'stream';
import { getClientKey } from './banlist';

const MB = 1024 * 1024;

export interface RequestBodyLimits {
  // Largest body accepted, the API server has its own and lower limits.
  maxBytes: number;
  // Same, for file uploads and imports.
  maxFileBytes: number;
  // Bodies up to this size are kept in memory, larger ones in a temporary file.
  memoryBytes: number;
  // Across all requests in this worker; above it, all bodies go to files.
  totalMemoryBytes: number;
  totalDiskBytes: number;
  diskBytesPerClient: number;
  // Time to receive the whole body.
  timeoutMs: number;
  fileTimeoutMs: number;
  // Time a client may keep sending after it has been refused.
  refusedTimeoutMs: number;
  // Imports the API server works on at once for this worker.
  maxImports: number;
  tmpDir: string;
}

const DEFAULT_LIMITS: RequestBodyLimits = {
  maxBytes: 5 * MB,
  maxFileBytes: 50 * MB,
  memoryBytes: 2 * MB,
  totalMemoryBytes: 32 * MB,
  totalDiskBytes: 512 * MB,
  diskBytesPerClient: 128 * MB,
  timeoutMs: 60 * 1000,
  fileTimeoutMs: 10 * 60 * 1000,
  refusedTimeoutMs: 5 * 1000,
  maxImports: 2,
  tmpDir: os.tmpdir(),
};

// Imports in progress across all workers. Each holds one of the API server's
// threads, of which there may be as few as 20, for as long as it takes to
// process the rows.
const MAX_IMPORTS = 8;

export function getRequestBodyLimits(workerCount: number, maxRequestBodyMb?: number): Partial<RequestBodyLimits> {
  const limits: Partial<RequestBodyLimits> = {
    maxImports: Math.max(1, Math.floor(MAX_IMPORTS / Math.max(1, workerCount))),
  };
  if (maxRequestBodyMb) {
    const maxBytes = maxRequestBodyMb * MB;
    limits.maxBytes = maxBytes;
    limits.maxFileBytes = maxBytes;
    limits.diskBytesPerClient = Math.max(DEFAULT_LIMITS.diskBytesPerClient, maxBytes);
    limits.totalDiskBytes = Math.max(DEFAULT_LIMITS.totalDiskBytes, 2 * maxBytes);
  }
  return limits;
}

const UPLOAD_PATH = /^\/api\/v1\/project\/[^/;]+\/(content\/upload|profilepic\/upload|admin\/content\/uploadAs|admin\/profilepic\/uploadAs)\/?$/;
const IMPORT_PATH = /^\/api\/v1\/project\/[^/;]+\/admin\/import\/post\/?$/;

export interface ReceivedBody {
  stream: Readable;
  length: number;
  // Let the API server finish even if the client leaves. It would anyway, with
  // what it has received so far, and it has to be known when it is done.
  isDetached: boolean;
  // To be called once the API server is done with the request.
  release: () => void;
}

/**
 * The API server dedicates a thread to a request for as long as its body is
 * being received, so a handful of clients that send slowly can take all of
 * them. Receive every body here in full first, where waiting is cheap.
 *
 * The timers cannot be replaced by the server's requestTimeout: the servers
 * behind httpx only ever adopt sockets, and Node does not enforce it then.
 */
export function createRequestBodyReceiver(overrides: Partial<RequestBodyLimits> = {}) {
  const limits: RequestBodyLimits = { ...DEFAULT_LIMITS, ...overrides };
  let totalMemory = 0;
  let totalDisk = 0;
  let imports = 0;
  const diskByClient = new Map<string, number>();

  // Files are deleted while open, so that none outlive this process.
  const openFile = () => {
    const file = path.join(limits.tmpDir, `connect-body-${crypto.randomBytes(16).toString('hex')}`);
    const writeFd = fs.openSync(file, 'wx', 0o600);
    try {
      const readFd = fs.openSync(file, 'r');
      return {
        writer: fs.createWriteStream(file, { fd: writeFd }),
        reader: fs.createReadStream(file, { fd: readFd }),
      };
    } catch (e) {
      fs.closeSync(writeFd);
      throw e;
    } finally {
      fs.unlinkSync(file);
    }
  };

  // Calls forward at most once, with the body unless there is none.
  return (req: http.IncomingMessage, res: http.ServerResponse, forward: (body?: ReceivedBody) => void) => {
    const contentLength = Number(req.headers['content-length'] || 0);
    if (!contentLength && req.headers['transfer-encoding'] === undefined) {
      forward();
      return;
    }

    const urlPath = ((req as any).originalUrl || req.url || '').split('?')[0];
    const isImport = IMPORT_PATH.test(urlPath);
    const isFile = isImport || UPLOAD_PATH.test(urlPath);
    const maxBytes = isFile ? limits.maxFileBytes : limits.maxBytes;

    let chunks: Buffer[] = [];
    let memory = 0;
    let disk = 0;
    let file: ReturnType<typeof openFile> | undefined;
    let isFileUnavailable = false;
    let clientKey: string | undefined;
    let received = 0;
    let isImporting = false;
    let isReceiving = true;
    let timer: NodeJS.Timeout | undefined;

    const releaseMemory = () => {
      totalMemory -= memory;
      memory = 0;
      chunks = [];
    };
    const release = () => {
      releaseMemory();
      totalDisk -= disk;
      if (clientKey !== undefined && disk) {
        const left = (diskByClient.get(clientKey) || 0) - disk;
        if (left > 0) diskByClient.set(clientKey, left);
        else diskByClient.delete(clientKey);
      }
      disk = 0;
      file?.writer.destroy();
      file?.reader.destroy();
      if (isImporting) imports--;
      isImporting = false;
    };
    const stopReceiving = () => {
      isReceiving = false;
      if (timer) clearTimeout(timer);
      timer = undefined;
      req.removeListener('data', onData);
      req.removeListener('end', onEnd);
      res.removeListener('close', onClose);
    };
    const onClose = () => {
      stopReceiving();
      release();
    };
    const refuse = (status: number, userFacingMessage: string) => {
      stopReceiving();
      release();
      const answer = Buffer.from(JSON.stringify({ userFacingMessage }));
      res.writeHead(status, { 'Content-Type': 'application/json', 'Content-Length': answer.length });
      if (req.complete) {
        res.end(answer);
        return;
      }
      // Closing the connection while the body is still arriving can discard the
      // answer before the client reads it, and ending the response may close
      // it. Leave the client a moment, but no longer than that.
      res.write(answer);
      const hangUp = setTimeout(() => req.destroy(), limits.refusedTimeoutMs);
      res.once('close', () => clearTimeout(hangUp));
      req.once('end', () => res.end());
      req.resume();
    };

    const writeToFile = (chunk: Buffer) => {
      disk += chunk.length;
      totalDisk += chunk.length;
      if (clientKey !== undefined) {
        diskByClient.set(clientKey, (diskByClient.get(clientKey) || 0) + chunk.length);
      }
      if (!file!.writer.write(chunk)) {
        req.pause();
        file!.writer.once('drain', () => req.resume());
      }
    };
    const switchToFile = () => {
      try {
        file = openFile();
      } catch (e) {
        console.error('Cannot create a temporary file for a request body, keeping it in memory', e);
        isFileUnavailable = true;
        return;
      }
      file.writer.on('error', e => {
        if (!isReceiving) return;
        console.error('Failed to write a request body to a temporary file', e);
        refuse(503, 'Server is busy, please try again later');
      });
      file.reader.on('error', e => {
        console.error('Failed to read a request body from a temporary file', e);
        res.destroy();
      });
      clientKey = getClientKey(req.socket.remoteAddress, req.headers['x-forwarded-for'] as string | undefined, process.env.CLEARFLASK_TRUSTED_PROXY_COUNT);
      const buffered = chunks;
      releaseMemory();
      buffered.forEach(writeToFile);
    };

    const onData = (chunk: Buffer) => {
      received += chunk.length;
      if (received > maxBytes) {
        refuse(413, 'Request is too large');
        return;
      }
      if (file) {
        writeToFile(chunk);
      } else {
        chunks.push(chunk);
        memory += chunk.length;
        totalMemory += chunk.length;
        const isMemoryExceeded = totalMemory > limits.totalMemoryBytes;
        if (!isFileUnavailable && (isMemoryExceeded || memory > limits.memoryBytes)) {
          switchToFile();
        }
        if (isFileUnavailable && isMemoryExceeded) {
          refuse(503, 'Server is busy, please try again later');
          return;
        }
      }
      if (clientKey !== undefined && (diskByClient.get(clientKey) || 0) > limits.diskBytesPerClient) {
        refuse(429, 'Too many uploads at once, please try again later');
      } else if (totalDisk > limits.totalDiskBytes) {
        refuse(503, 'Server is busy, please try again later');
      }
    };
    const onReceived = () => {
      if (!isReceiving) return;
      if (isImport) {
        if (imports >= limits.maxImports) {
          refuse(429, 'Another import is in progress, please try again later');
          return;
        }
        imports++;
        isImporting = true;
      }
      stopReceiving();
      let stream: Readable;
      if (file) {
        stream = file.reader;
      } else {
        const body = new PassThrough();
        chunks.forEach(chunk => body.write(chunk));
        body.end();
        stream = body;
      }
      forward({ stream, length: received, isDetached: isImport, release });
    };
    const onEnd = () => {
      if (timer) clearTimeout(timer);
      timer = undefined;
      if (file) file.writer.end(onReceived);
      else onReceived();
    };

    if (contentLength > maxBytes) {
      refuse(413, 'Request is too large');
      return;
    }
    timer = setTimeout(() => {
      refuse(408, 'Request took too long to send, please try again');
    }, isFile ? limits.fileTimeoutMs : limits.timeoutMs);
    res.once('close', onClose);
    req.on('data', onData);
    req.once('end', onEnd);
  };
}
