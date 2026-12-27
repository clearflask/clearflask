// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import type { Handler } from 'express';
import { getBanClient, isBanned, isHostNotFound, isProbePath, isStrikeable, recordHostNotFound, recordStrike } from './banlist';
import connectConfig, { ConnectConfig } from './config';
import { getHostname, hostCacheControl, isMalformedUrl, isSelfHost } from './requestUtil';

/**
 * Answers banned clients, malformed requests, scanner probes and hosts without a project before any rendering.
 */
export default function requestGuard(config: ConnectConfig = connectConfig, selfHost: boolean = isSelfHost()): Handler {
  return (req, res, next) => {
    const client = getBanClient(req.socket.remoteAddress, req.get('x-forwarded-for'), process.env.CLEARFLASK_TRUSTED_PROXY_COUNT);
    if (client && isBanned(client.ip, client.forwardedFor)) {
      res.status(429).set('Retry-After', '3600').send('Too Many Requests');
      return;
    }
    const hostname = getHostname(req.headers, config, selfHost);
    const isSubdomain = !!hostname && hostname !== config.parentDomain.toLowerCase();
    // Exempt /api/ and ACME challenges: they must keep working while a custom
    // domain is being onboarded, before its project is reachable.
    const isExemptPath = req.path.startsWith('/api/') || req.path.startsWith('/.well-known/');
    if (!isExemptPath && isMalformedUrl(req.url)) {
      res.status(400).send('Bad request');
      return;
    }
    if (isSubdomain && !isExemptPath) {
      const strikeable = isStrikeable(req.headers);
      res.on('finish', () => {
        if (res.statusCode !== 404) return;
        if (client && strikeable) recordStrike(client.ip, hostname + req.path, client.forwardedFor);
        // No project answers for this hostname, so it is safe to short-circuit
        // the whole host, since every path 404s anyway. Only the renderer knows:
        // a 404 status alone may just as well be a missing page.
        // Not on self-host, which serves the dashboard and login on every host,
        // with or without a project.
        if (!selfHost && res.locals.projectNotFound) recordHostNotFound(hostname);
      });
      if (isHostNotFound(hostname)) {
        res.status(404).set('Cache-Control', hostCacheControl(req.headers, 'public, max-age=60', config, selfHost)).send('Not found');
        return;
      }
    }
    if (!isExemptPath && isProbePath(req.path)) {
      res.status(404).set('Cache-Control', 'public, max-age=3600').send('Not found');
      return;
    }
    next();
  };
}
