// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0

// Per-worker threshold. Connect runs as a cluster (one worker per CPU) so the
// effective per-/24 limit is THRESHOLD * workerCount in the worst case where
// requests round-robin across workers.
// Strikes count UNIQUE 404 targets (host+path), not raw hits: a human
// refreshing one dead link a hundred times is 1 strike, while a scanner
// enumerating hostnames or paths bans just as fast as before.
const THRESHOLD = 20;
const WINDOW_MS = 10 * 60 * 1000;
const BAN_DURATION_MS = 60 * 60 * 1000;
const MAX_TRACKED_KEYS = 10000;

// subnet key -> (404'd target -> time first seen in this window)
const strikes = new Map<string, Map<string, number>>();
const bans = new Map<string, number>();

// Hosts for which the backend has no project behind the hostname,
// so every path 404s and there is no reason to spend a full SSR render on any
// of them. Subdomain-enumeration scanners request the same garbage hostname
// hundreds of times; this cache turns all but the first into a cheap 404.
// TTL keeps a freshly-created project reachable within minutes.
const HOST_NOT_FOUND_TTL_MS = 5 * 60 * 1000;
const MAX_NOT_FOUND_HOSTS = 5000;
const notFoundHosts = new Map<string, number>();

export function isHostNotFound(host: string, now: number = Date.now()): boolean {
  const expiresAt = notFoundHosts.get(host);
  if (expiresAt === undefined) return false;
  if (now >= expiresAt) {
    notFoundHosts.delete(host);
    return false;
  }
  return true;
}

export function recordHostNotFound(host: string, now: number = Date.now()): void {
  if (notFoundHosts.size >= MAX_NOT_FOUND_HOSTS && !notFoundHosts.has(host)) {
    for (const [h, expiresAt] of notFoundHosts) {
      if (now >= expiresAt) notFoundHosts.delete(h);
    }
    if (notFoundHosts.size >= MAX_NOT_FOUND_HOSTS) return;
  }
  notFoundHosts.set(host, now + HOST_NOT_FOUND_TTL_MS);
}

// Paths no ClearFlask page can have, requested only by exploit scanners
// (/.env, /wp-config.php, /WEB-INF/web.xml, ...). Without this each probe is a
// full SSR of the 404 page, and a scanner sweeping customer subdomains this way
// has saturated every worker. Post and page slugs are [a-z0-9-], so dot
// segments and file extensions never collide with a real route.
const PROBE_PATH = new RegExp([
  /\/\.(?!well-known\/)/,
  /\.(php\d?|phtml|asp|aspx|jsp|jspx|cgi|cfm|env|ini|bak|old|save|orig|swp|sql|log|xml|yml|yaml|conf|config)(\/|$)/,
  /^\/(wp-admin|wp-content|wp-includes|wp-json|wordpress|cgi-bin)(\/|$)/,
  /(^|\/)(web-inf|meta-inf)(\/|$)/,
].map(r => r.source).join('|'));

export function isProbePath(path: string): boolean {
  return PROBE_PATH.test(path.toLowerCase());
}

export function normalizeIp(raw: string | undefined): string | undefined {
  if (!raw) return undefined;
  return raw.replace(/^::ffff:/, '');
}

// Key bans/strikes by /24 for IPv4 so botnets cycling within a subnet
// (e.g. 93.123.109.163, .180, .214) all contribute to the same counter.
// For IPv6, bucket by /64 — the standard residential allocation — so a single
// subscriber can't burn through 2^64 addresses to evade the per-address limit.
function toKey(ip: string): string {
  const v4 = /^(\d{1,3}\.\d{1,3}\.\d{1,3})\.\d{1,3}$/.exec(ip);
  if (v4) return `${v4[1]}.0/24`;
  const prefix = ipv6Prefix64(ip);
  if (prefix) return `${prefix}::/64`;
  return ip;
}

// Returns the first 4 hextets of an IPv6 address (the /64 prefix), normalized to
// lowercase with leading zeros stripped. Returns undefined if the input is not an
// IPv6 address we can parse.
function ipv6Prefix64(raw: string): string | undefined {
  if (!raw || raw.indexOf(':') === -1) return undefined;
  // Strip a zone id (e.g. fe80::1%eth0) before parsing.
  const ip = raw.split('%')[0].toLowerCase();
  // Reject embedded IPv4 (e.g. ::ffff:1.2.3.4) — normalizeIp already strips the
  // common ::ffff: prefix; anything else with a dot we treat as unknown.
  if (ip.indexOf('.') !== -1) return undefined;

  const doubleColonIdx = ip.indexOf('::');
  let parts: string[];
  if (doubleColonIdx === -1) {
    parts = ip.split(':');
    if (parts.length !== 8) return undefined;
  } else {
    const head = ip.slice(0, doubleColonIdx);
    const tail = ip.slice(doubleColonIdx + 2);
    const headParts = head.length ? head.split(':') : [];
    const tailParts = tail.length ? tail.split(':') : [];
    const missing = 8 - headParts.length - tailParts.length;
    if (missing < 0) return undefined;
    parts = [...headParts, ...new Array(missing).fill('0'), ...tailParts];
  }

  const prefix = parts.slice(0, 4);
  for (const hextet of prefix) {
    if (!/^[0-9a-f]{1,4}$/.test(hextet)) return undefined;
  }
  return prefix.map(h => h.replace(/^0+(?=.)/, '')).join(':');
}

const PRIVATE_IP = /^(10\.|127\.|192\.168\.|169\.254\.|172\.(1[6-9]|2\d|3[01])\.|100\.(6[4-9]|[7-9]\d|1[01]\d|12[0-7])\.|::1$|f[cd][0-9a-f]{2}:|fe[89ab][0-9a-f]:)/i;

// Who a strike or ban applies to, or undefined if visitors cannot be told apart.
// Behind a reverse proxy the socket address is shared by every visitor, so one
// scanner would lock all of them out. The forwarded address is only considered
// when there is a proxy: on a direct connection it is whatever the client made up
// and a scanner could change it on every request to avoid a ban.
// trustedProxyCount includes Connect itself, same as for the server.
export function getBanClient(remoteAddress: string | undefined, forwardedFor: string | undefined, trustedProxyCount?: string):
  { ip: string, forwardedFor?: string } | undefined {
  const ip = normalizeIp(remoteAddress);
  if (!ip) return undefined;
  if (!PRIVATE_IP.test(ip) && !(Number(trustedProxyCount) > 1)) return { ip };
  return forwardedFor ? { ip, forwardedFor } : undefined;
}

// A forwarded address narrows the ban but never replaces the socket address, so a
// client that makes one up can only affect its own bucket.
function toClientKey(ip: string, forwardedFor?: string): string {
  const key = toKey(ip);
  if (!forwardedFor) return key;
  const hops = forwardedFor.slice(0, 200).split(',').map(hop => toKey(normalizeIp(hop.trim()) || ''));
  return `${key} via ${hops.join(',')}`;
}

// One key per visitor, or undefined if visitors cannot be told apart. Unlike the
// ban key, it leaves out the hops a client may have made up, since a different
// key on every request would evade a limit.
export function getClientKey(remoteAddress: string | undefined, forwardedFor: string | undefined, trustedProxyCount?: string): string | undefined {
  const client = getBanClient(remoteAddress, forwardedFor, trustedProxyCount);
  if (!client) return undefined;
  let ip = client.ip;
  if (client.forwardedFor) {
    const hops = client.forwardedFor.split(',');
    const proxiesInFront = Math.max(1, Math.floor(Number(trustedProxyCount) || 0) - 1);
    ip = normalizeIp(hops[Math.max(0, hops.length - proxiesInFront)].trim()) || ip;
  }
  return ipv6Prefix64(ip) || ip.slice(0, 64);
}

// Only count a 404 against a visitor that went to the page themselves. A page,
// including a portal running its owner's scripts, can load dead links in iframes,
// popups or its own tab to get its visitors banned from every host; browsers
// label those requests and page scripts cannot change it.
// Scanners rarely send these headers and are counted.
export function isStrikeable(headers: { [name: string]: string | string[] | undefined }): boolean {
  if (!String(headers['accept'] || '').includes('text/html')) return false;
  const dest = headers['sec-fetch-dest'];
  if (dest !== undefined && dest !== 'document') return false;
  const site = headers['sec-fetch-site'];
  return site === undefined || site === 'none';
}

export function isBanned(ip: string, forwardedFor?: string): boolean {
  const key = toClientKey(ip, forwardedFor);
  const unbanAt = bans.get(key);
  if (unbanAt === undefined) return false;
  if (Date.now() >= unbanAt) {
    bans.delete(key);
    return false;
  }
  return true;
}

export function recordStrike(ip: string, target: string, forwardedFor?: string): void {
  const key = toClientKey(ip, forwardedFor);
  const now = Date.now();
  const targets = strikes.get(key) || new Map<string, number>();
  for (const [t, firstSeen] of targets) {
    if (now - firstSeen >= WINDOW_MS) targets.delete(t);
  }
  if (!targets.has(target)) targets.set(target, now);

  if (targets.size >= THRESHOLD) {
    const unbanAt = now + BAN_DURATION_MS;
    bans.set(key, unbanAt);
    evictOldest(bans);
    strikes.delete(key);
    console.log(`[banlist] Banned ${key} until ${new Date(unbanAt).toISOString()} (${targets.size} unique 404 targets in ${Math.round(WINDOW_MS / 60000)}m)`);
    return;
  }

  strikes.set(key, targets);

  if (strikes.size > MAX_TRACKED_KEYS) {
    for (const [k, targetMap] of strikes) {
      let newest = 0;
      for (const firstSeen of targetMap.values()) {
        if (firstSeen > newest) newest = firstSeen;
      }
      if (now - newest >= WINDOW_MS) strikes.delete(k);
    }
    evictOldest(strikes);
  }
}

// Keys include a client-supplied header, so expiry alone does not bound the maps.
// Dropping a tenth at a time keeps the cost of a flood of made up keys low.
function evictOldest(map: Map<string, unknown>): void {
  if (map.size <= MAX_TRACKED_KEYS) return;
  let excess = map.size - Math.floor(MAX_TRACKED_KEYS * 0.9);
  for (const k of map.keys()) {
    if (excess-- <= 0) break;
    map.delete(k);
  }
}
