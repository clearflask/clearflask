import http from 'http';
import httpp from 'http-proxy';
import { Socket } from 'net';
import { createRequestBodyReceiver, ReceivedBody, RequestBodyLimits } from './requestBody';

export const connectTokenHeader = 'x-cf-connect-token';

function removeHeaders(req: http.IncomingMessage) {
  delete req.headers[connectTokenHeader];
  // Node throws, in part asynchronously, on an outgoing request that announces
  // trailers without being chunked. Trailers are not forwarded in any case.
  delete req.headers.trailer;
  // Already answered by Node
  delete req.headers.expect;
}

export function createApiProxy(apiBasePath: string, limits?: Partial<RequestBodyLimits>) {
  const apiBasePathWs = apiBasePath.replace(/[a-z]+:\/\//i, 'ws://');
  const serverHttpp = httpp.createProxyServer({
    xfwd: true,
    preserveHeaderKeyCase: true,
  } as httpp.ServerOptions);
  const receiveBody = createRequestBodyReceiver(limits);

  serverHttpp.on('proxyReq', (proxyReq, req, res, options) => {
    if (req.headers.accept === 'text/event-stream') {
      res.setHeader('Cache-Control', 'no-cache');
      res.setHeader('Connection', 'keep-alive');
    }
    const body = (options as { body?: ReceivedBody }).body;
    if (body) {
      proxyReq.once('close', body.release);
      if (!body.isDetached) res.once('close', () => proxyReq.destroy());
    }
  });

  const onError = (err: Error, res: any) => {
    console.error(err);
    // This also fires for WebSocket upgrades, where the last argument is a raw
    // socket rather than a response, and for requests whose headers have already
    // gone out — a client that resets mid-response reaches here. Writing a reply
    // in either case throws, and an uncaught throw kills the worker, which by
    // the cluster policy in connect.ts takes the whole site down with it.
    if (!res || typeof res.writeHead !== 'function' || res.headersSent) {
      res?.destroy?.();
      return;
    }
    res.writeHead(500, { 'Content-Type': 'text/javascript' });
    res.end(JSON.stringify({
      userFacingMessage: 'Oops, something went wrong',
    }));
  };
  serverHttpp.on('error', (err, req, res) => onError(err, res));

  return {
    web: (req: http.IncomingMessage, res: http.ServerResponse) => {
      removeHeaders(req);
      receiveBody(req, res, body => {
        // Usually called from an event handler, where nothing else would catch
        try {
          serverHttpp.web(req, res, { target: apiBasePath, buffer: body?.stream, body } as httpp.ServerOptions);
        } catch (e: any) {
          body?.release();
          onError(e, res);
        }
      });
    },
    ws: (req: http.IncomingMessage, socket: Socket, head: Buffer) => {
      removeHeaders(req);
      try {
        serverHttpp.ws(req, socket, head, { ws: true, target: apiBasePathWs });
      } catch (e: any) {
        onError(e, socket);
      }
    },
  };
}
