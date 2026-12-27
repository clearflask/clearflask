// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import type { Handler } from 'express';
import type { IncomingHttpHeaders } from 'http';
import connectConfig, { ConnectConfig } from './config';

type HostConfig = Pick<ConnectConfig, 'parentDomain' | 'forceRedirectHttpToHttps' | 'trustForwardedHost'>;

export function isSelfHost(): boolean {
  return process.env.ENV === 'selfhost' || process.env.ENV === 'platform';
}

/** Express 4 ignores the promise returned by a handler, and an unhandled rejection ends the process. */
export function asyncHandler(handler: (...args: Parameters<Handler>) => unknown): Handler {
  return async (req, res, next) => {
    try {
      await handler(req, res, next);
    } catch (e) {
      next(e || new Error('Request failed'));
    }
  };
}

/**
 * Name to look up the certificate of a TLS client under, or undefined if there cannot be one. Letter case and a
 * trailing dot do not make it another host.
 */
export function getCertName(servername: string, parentDomain: string = connectConfig.parentDomain, selfHost: boolean = isSelfHost()): string | undefined {
  if (servername.length > 254) return undefined;
  const name = servername.toLowerCase().replace(/\.+$/, '');
  // The parent domain's wildcard cert covers a single label (foo.clearflask.com),
  // so a deeper name (a.b.clearflask.com) can never be served — only subdomain
  // scanners ask for those. Reject before involving the backend. Self-host installs
  // get a cert per host instead and may use a deeper name as a custom domain.
  const parentSuffix = '.' + parentDomain;
  if (!selfHost && name.endsWith(parentSuffix) && name.slice(0, -parentSuffix.length).includes('.')) return undefined;
  return name || undefined;
}

const HOSTED_DOMAIN = 'clearflask.com';

/** Whether this is our own domain or a project portal below it. */
export function isHostedDomain(hostname: string, config: Pick<ConnectConfig, 'parentDomain'> = connectConfig): boolean {
  // Letter case and a trailing dot do not make it another host
  const name = hostname.toLowerCase().replace(/\.+$/, '');
  return config.parentDomain === HOSTED_DOMAIN
    && (name === HOSTED_DOMAIN || name.endsWith('.' + HOSTED_DOMAIN));
}

/**
 * Only our own domain may commit all of its subdomains to https. Others may run unrelated http-only hosts below the
 * one we serve. The policy without includeSubDomains is still sent, as it replaces a wider one stored earlier.
 */
export function getHstsPolicy(hostname: string, config: Pick<ConnectConfig, 'parentDomain'> = connectConfig): string {
  return isHostedDomain(hostname, config) ? 'max-age=31536000; includeSubDomains; preload' : 'max-age=31536000';
}

function parseHostname(host: string | undefined): string {
  const value = (host || '').trim().toLowerCase();
  // Colons inside the brackets of an IPv6 literal are not a port separator
  const portIndex = value.indexOf(':', value.startsWith('[') ? value.indexOf(']') + 1 : 0);
  return portIndex === -1 ? value : value.substring(0, portIndex);
}

/**
 * Hostname that decides which project a request is for. Use this and not Express' req.hostname, which returns
 * X-Forwarded-Host from any client once 'trust proxy' is on: a shared cache keyed on Host would then store one
 * host's page under another.
 *
 * Self-host installs may sit behind a proxy that replaces Host with its upstream name, so there the forwarded
 * header is still used when Host is not already a name under the parent domain.
 */
export function getHostname(headers: IncomingHttpHeaders, config: HostConfig = connectConfig, selfHost: boolean = isSelfHost()): string {
  const hostname = parseHostname(headers.host);
  const parentDomain = config.parentDomain.toLowerCase();
  const trustForwardedHost = config.trustForwardedHost
    ?? (selfHost
      && !!config.forceRedirectHttpToHttps
      && hostname !== parentDomain
      && !hostname.endsWith('.' + parentDomain));
  if (!trustForwardedHost) return hostname;
  const forwardedHost = headers['x-forwarded-host'];
  return parseHostname(String(forwardedHost || '').split(',')[0]) || hostname;
}

/**
 * Cache-Control for a response that depends on the hostname. Shared caches store by Host and may pass the forwarded
 * header through without keying on it, so a response chosen by that header must not be stored.
 */
export function hostCacheControl<T extends string | undefined>(headers: IncomingHttpHeaders, cacheControl: T, config: HostConfig = connectConfig, selfHost: boolean = isSelfHost()): T | string {
  return getHostname(headers, config, selfHost) === parseHostname(headers.host) ? cacheControl : 'private, no-store';
}

/**
 * Clients must percent-encode anything outside of printable ASCII. URL parsers trim or ignore raw control and
 * non-ASCII characters differently, so Express and React Router could each see a different path.
 */
export function isMalformedUrl(url: string): boolean {
  return !/^[\x21-\x7e]*$/.test(url);
}

// Paths that are never meant to be embedded on self-host, where the portal shares a host with the dashboard.
// React Router matches these ignoring case.
const UNFRAMEABLE_PATH = /^\/(dashboard|login|signup|invitation|coupon|forgot-password|reset-password|verify-email|invoice)(\/|$)/i;

/**
 * Project portals, /embed and /embed-status must stay frameable: customers put them in iframes on their own sites.
 */
export function isUnframeable(hostname: string, path: string, config: HostConfig = connectConfig, selfHost: boolean = isSelfHost()): boolean {
  if (!selfHost) {
    // Every page here can navigate to the dashboard without another document request, so protecting only the
    // dashboard's own path is not enough. API responses have their own policy set by the server.
    return hostname === config.parentDomain.toLowerCase() && !/^\/api\/./.test(path);
  }
  try {
    return UNFRAMEABLE_PATH.test(decodeURIComponent(path));
  } catch (e) {
    return true;
  }
}
