import http from 'http';
import fetch from 'node-fetch';

/**
 * Fetch for API calls made while rendering a page for a visitor. Forwards the
 * visitor's address the same way the API proxy does, so the API server applies
 * its rate limit to the visitor rather than to all rendered pages together.
 * Create one per request and never share it between visitors.
 */
export function createVisitorFetch(req: http.IncomingMessage) {
  const remoteAddress = req.socket.remoteAddress;
  // Without our own entry, the last one would be whatever the visitor sent
  const forwardedFor = remoteAddress && [req.headers['x-forwarded-for'], remoteAddress].filter(Boolean).join(',');
  return (url: string, init: any = {}) => fetch(url, forwardedFor
    ? { ...init, headers: { ...init.headers, 'x-forwarded-for': forwardedFor } }
    : init);
}
