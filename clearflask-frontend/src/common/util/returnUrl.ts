// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';
import { isProd } from './detectEnv';

/**
 * The return URL receives the account's SSO token, so it must only ever point at this
 * deployment or its own feedback portal. All other subdomains belong to customers.
 */
export function isOwnReturnUrl(url: string): boolean {
  try {
    const target = new URL(url);
    const ownHost = windowIso.location.host;
    const ownProtocol = windowIso.location.protocol;
    if (target.protocol !== ownProtocol && target.protocol !== 'https:') return false;
    if (target.username || target.password) return false;
    return target.host === ownHost
      || target.host === 'product.' + ownHost
      // Mock projects live on arbitrary subdomains, see mocker.ts
      || (!isProd() && target.host.endsWith('.' + ownHost));
  } catch (er) {
    return false;
  }
}

/** Keeps the token a top-level parameter, that is the only place the portal removes it from. */
export function addTokenToReturnUrl(url: string, paramName: string, token: string): string {
  const target = new URL(url);
  target.hash = '';
  target.searchParams.set(paramName, token);
  return target.toString();
}
