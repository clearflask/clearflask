// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { shareInFlight } from './inFlight';

const MAX_HOSTNAME_LENGTH = 253;
const MAX_HOSTS = 10000;
const HOST_TTL_MS = 60 * 1000;
const MAX_CLIENTS = 10000;
const CLIENT_WINDOW_MS = 60 * 1000;
const MAX_LOOKUPS_PER_CLIENT = 120;

/** Entries have the same lifetime, hence the oldest is first */
function setBounded<T>(map: Map<string, T>, key: string, value: T, max: number) {
  map.delete(key);
  if (map.size >= max) map.delete(map.keys().next().value);
  map.set(key, value);
}

/**
 * Decides whether a host may be indexed. Lookups are cached and limited per client, since any host name may be asked for.
 */
export function createRobotsCheck(
  lookup: (hostname: string) => Promise<boolean>,
  now: () => number = Date.now,
): (hostname: string, clientKey?: string) => Promise<'allow' | 'deny' | 'limited'> {
  const hosts = new Map<string, { doIndex: boolean, expiresAt: number }>();
  const clients = new Map<string, { lookups: number, resetsAt: number }>();
  const load = shareInFlight(async (hostname: string) => {
    const doIndex = await lookup(hostname);
    setBounded(hosts, hostname, { doIndex, expiresAt: now() + HOST_TTL_MS }, MAX_HOSTS);
    return doIndex;
  });

  const isLimited = (clientKey: string): boolean => {
    let client = clients.get(clientKey);
    if (!client || now() >= client.resetsAt) {
      client = { lookups: 0, resetsAt: now() + CLIENT_WINDOW_MS };
      setBounded(clients, clientKey, client, MAX_CLIENTS);
    }
    return ++client.lookups > MAX_LOOKUPS_PER_CLIENT;
  };

  return async (hostname, clientKey) => {
    if (hostname.length > MAX_HOSTNAME_LENGTH) return 'deny';
    const cached = hosts.get(hostname);
    if (cached && now() < cached.expiresAt) return cached.doIndex ? 'allow' : 'deny';
    if (clientKey !== undefined && isLimited(clientKey)) return 'limited';
    try {
      return await load(hostname) ? 'allow' : 'deny';
    } catch (er) {
      console.log('Failed to check robots connect for slug', hostname, er);
      return 'allow';
    }
  };
}
