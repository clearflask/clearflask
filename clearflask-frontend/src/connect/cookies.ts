// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import type http from 'http';
import type { Socket } from 'net';
import connectConfig, { ConnectConfig } from './config';
import { isHostedDomain } from './requestUtil';

// Tomcat refuses all headers of a request together above 8 KB
const MAX_API_COOKIE_LENGTH = 6144;
const API_COOKIE_NAME = /^[ \t]*(__Host-)?cf_((?:act|sup)_auth=)?/;

/** Well above the default of Node, as cookies that are not forwarded do no harm. */
export const headerLimitOptions: http.ServerOptions & { maxHeaderSize: number } = { maxHeaderSize: 64 * 1024 };

/**
 * Keeps only the cookies the API server reads. A sibling portal can set any number of others for the whole parent
 * domain, and the API server refuses requests with large headers. Cookies named __Host- cannot be set that way, so
 * they are the last to go. There is a cookie for every project a visitor signed into, so the account goes first.
 */
export function getApiCookieHeader(cookieHeader: string): string | undefined {
  const cookies = cookieHeader.split(';')
    .map(cookie => ({ cookie, match: cookie.match(API_COOKIE_NAME) }))
    .filter(({ match }) => !!match);
  const select = (isHost: boolean, isAccount: boolean) => cookies
    .filter(({ match }) => !!match?.[1] === isHost && !!match?.[2] === isAccount);
  let remaining = MAX_API_COOKIE_LENGTH;
  return [
    ...select(true, true),
    ...select(true, false),
    ...select(false, true),
    ...select(false, false),
  ].filter(({ cookie }) => {
    if (cookie.length + 1 > remaining) return false;
    remaining -= cookie.length + 1;
    return true;
  }).map(({ cookie }) => cookie.replace(/^[ \t]+/, '')).join('; ') || undefined;
}

// Expires the cookies shared by all subdomains, which is all that a script on another portal could have set. Session
// cookies are not visible to scripts. A request may also be too large for another reason, then nothing is removed.
// index.html opens this page in a frame if an API call or a script fails, as cookies may be limited to such a path. The
// attributes allow removal from within another site, and of cookies stored separately for each embedding site.
const getOverflowPage = (domain: string): string => `<!doctype html><html><head><meta charset="utf-8"><title>Too many cookies</title></head><body>
<p>Your browser sent too many cookies. Please clear the cookies of ${domain} and try again.</p>
<script>
(function () {
  var before = document.cookie.length;
  if (before < 8192) return;
  var paths = ['/'], path = '';
  location.pathname.split('/').forEach(function (part) {
    if (part) { path += '/' + part; paths.push(path, path + '/'); }
  });
  document.cookie.split(/; */).forEach(function (cookie) {
    var name = cookie.split('=')[0];
    paths.forEach(function (path) {
      ['', '; Partitioned'].forEach(function (partitioned) {
        document.cookie = name + '=; Max-Age=0; Domain=${domain}; Path=' + path + '; Secure; SameSite=None' + partitioned;
      });
    });
  });
  if (document.cookie.length < before) {
    if (window.parent !== window) window.parent.postMessage('cf-cookies-cleared', '*');
    location.reload();
  }
})();
</script></body></html>`;

/** Answers requests that Node could not parse, for which there is no request object. */
export function onClientError(err: Error & { code?: string }, socket: Socket & { servername?: string | false }, config: Pick<ConnectConfig, 'parentDomain'> = connectConfig): void {
  if (err.code !== 'HPE_HEADER_OVERFLOW'
    || !socket.writable
    || (socket as any)._httpMessage
    || !socket.servername
    || !isHostedDomain(socket.servername, config)) {
    socket.destroy();
    return;
  }
  // Discard the rest, it would raise the same error again while the response may still be on its way
  socket.removeAllListeners('data');
  socket.on('data', () => { });
  const page = getOverflowPage(config.parentDomain);
  socket.end('HTTP/1.1 431 Request Header Fields Too Large\r\n'
    + 'Content-Type: text/html; charset=utf-8\r\n'
    + `Content-Length: ${Buffer.byteLength(page)}\r\n`
    + 'Cache-Control: no-store\r\n'
    + 'Connection: close\r\n\r\n'
    + page);
  setTimeout(() => socket.destroy(), 5000).unref();
}
