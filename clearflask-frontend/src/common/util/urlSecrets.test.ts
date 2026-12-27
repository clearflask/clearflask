// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Sentry from '@sentry/react';
import { captureUrlTokens, peekUrlToken, redactSentryEvent, redactUrlSecrets, takeUrlToken } from './urlSecrets';

const open = (url: string, state: any = null) => {
  window.history.replaceState(state, '', url);
  captureUrlTokens();
};
const currentUrl = () => window.location.pathname + window.location.search + window.location.hash;
afterEach(() => (['auth', 'sso', 'resetPassword', 'verifyEmail'] as const).forEach(takeUrlToken));

test('portal tokens leave the URL, everything else stays', () => {
  open('/post/x?authToken=a.b.c&token=d.e.f&embed=1#comment', { key: 'k' });
  expect(currentUrl()).toBe('/post/x?embed=1#comment');
  expect(window.history.state).toEqual({ key: 'k' });
  expect(takeUrlToken('auth')).toBe('a.b.c');
  expect(takeUrlToken('auth')).toBeUndefined();
  expect(takeUrlToken('sso')).toBe('d.e.f');
});

test('OAuth parameters are left for the OAuth flow', () => {
  open('/oauth?code=c&state=s');
  expect(currentUrl()).toBe('/oauth?code=c&state=s');
});

test.each(['/reset-password?token=acc%3Atok', '/reset-password#token=acc%3Atok'])('reset token of %s is not an SSO token', url => {
  open(url);
  expect(currentUrl()).toBe('/reset-password');
  expect(takeUrlToken('sso')).toBeUndefined();
  expect(peekUrlToken('resetPassword')).toBe('acc:tok');
  expect(peekUrlToken('resetPassword')).toBe('acc:tok');
});

test('email verification keeps the invitation', () => {
  open('/verify-email?invitation=i#token=acc%3Atok');
  expect(currentUrl()).toBe('/verify-email?invitation=i');
  expect(takeUrlToken('verifyEmail')).toBe('acc:tok');
});

test('redacts secrets wherever they are in the text', () => {
  expect(redactUrlSecrets('https://a.b/x?q=1&authToken=s1&code=s2#token=s3 failed')).toBe('https://a.b/x?q=1&authToken=redacted&code=redacted#token=redacted failed');
  expect(redactUrlSecrets('/verify-emailtoken=s1')).toBe('/verify-emailtoken=redacted');
});

test('reported errors and transactions do not contain URL secrets', async () => {
  const sent: string[] = [];
  window.history.replaceState(null, '', '/post/x?authToken=supersecret');
  Sentry.addTracingExtensions();
  Sentry.init({
    dsn: 'https://key@example.com/1',
    tracesSampleRate: 1,
    beforeSend: redactSentryEvent,
    beforeSendTransaction: redactSentryEvent,
    transport: () => ({
      send: envelope => { sent.push(JSON.stringify(envelope)); return Promise.resolve({}); },
      flush: () => Promise.resolve(true),
    }),
  });
  window.history.replaceState(null, '', '/post/x');
  window.history.replaceState(null, '', '/post/y?token=supersecret');
  Sentry.captureException(new Error('Failed at /z?token=supersecret'));
  const transaction = Sentry.startTransaction({ name: 'load' });
  transaction.startChild({ op: 'browser', description: 'http://localhost/?authToken=supersecret', data: { url: '/?token=supersecret' } }).finish();
  transaction.finish();
  await Sentry.flush(1000);
  await Sentry.close();

  const events = sent.filter(e => e.includes('"type":"event"') || e.includes('"type":"transaction"'));
  expect(events).toHaveLength(2);
  expect(events.join()).toContain('token=redacted');
  expect(events.join()).toContain('"category":"navigation"');
  expect(sent.join()).not.toContain('supersecret');
});
