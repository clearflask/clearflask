// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import type { Event } from '@sentry/react';
import windowIso from '../windowIso';

type UrlToken = 'auth' | 'sso' | 'resetPassword' | 'verifyEmail';

const captured: { [token in UrlToken]?: string } = {};

/**
 * Moves login and reset tokens out of the address bar into memory. Must run before any error
 * reporting or analytics start, as those record the URL on load and on every navigation.
 */
export function captureUrlTokens() {
  // The www redirect in Main.tsx carries the query over to the bare domain
  if (windowIso.isSsr || windowIso.location.hostname.startsWith('www.')) return;

  const url = new URL(windowIso.location.href);
  const fragment = new URLSearchParams(url.hash.replace(/^#/, ''));
  var isChanged = false;
  const capture = (token: UrlToken, params: URLSearchParams, paramName: string) => {
    const value = params.get(paramName);
    if (!value) return;
    captured[token] = value;
    params.delete(paramName);
    isChanged = true;
    if (params === fragment) url.hash = fragment.toString();
  };

  const page = url.pathname.replace(/\/$/, '');
  if (page === '/reset-password') {
    capture('resetPassword', url.searchParams, 'token');
    capture('resetPassword', fragment, 'token');
  } else if (page === '/verify-email') {
    capture('verifyEmail', fragment, 'token');
  } else {
    capture('auth', url.searchParams, 'authToken');
    capture('sso', url.searchParams, 'token');
  }
  // OAuth code and state are left for OAuthFlow.checkResult

  if (isChanged) windowIso.history.replaceState(windowIso.history.state, '', url.toString());
}

export function peekUrlToken(token: UrlToken): string | undefined {
  return captured[token];
}

export function takeUrlToken(token: UrlToken): string | undefined {
  const value = captured[token];
  delete captured[token];
  return value;
}

// No boundary before the name: Sentry joins path and fragment without a separator
const SecretParam = /(token|code|state|client_secret)=[^&#\s"'<>]+/gi;

export function redactUrlSecrets(text: string): string {
  return text.replace(SecretParam, '$1=redacted');
}

function redactDeep<T>(value: T, depth: number = 0): T {
  if (typeof value === 'string') return redactUrlSecrets(value) as any;
  if (depth > 10 || !value || typeof value !== 'object') return value;
  if (Array.isArray(value)) return value.map(v => redactDeep(v, depth + 1)) as any;
  const result: any = {};
  Object.entries(value).forEach(([k, v]) => result[k] = redactDeep(v, depth + 1));
  return result;
}

/** For both beforeSend and beforeSendTransaction */
export function redactSentryEvent<T extends Event>(event: T): T {
  // Spans are class instances referencing each other, so they are edited in place
  event.spans?.forEach(span => {
    if (span.description) span.description = redactUrlSecrets(span.description);
    if (span.data) span.data = redactDeep(span.data);
  });
  return {
    ...event,
    message: redactDeep(event.message),
    transaction: redactDeep(event.transaction),
    request: redactDeep(event.request),
    exception: redactDeep(event.exception),
    breadcrumbs: redactDeep(event.breadcrumbs),
    contexts: redactDeep(event.contexts),
    extra: redactDeep(event.extra),
    tags: redactDeep(event.tags),
  };
}
