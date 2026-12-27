/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { getHostname, isMalformedUrl, isUnframeable } from './requestUtil';

const config = { parentDomain: 'example.com', forceRedirectHttpToHttps: true };

describe('getHostname', () => {
  test('strips port and case', () => {
    expect(getHostname({ host: 'Foo.Example.com:9080' }, config, false)).toBe('foo.example.com');
    expect(getHostname({ host: '[::1]:9080' }, config, false)).toBe('[::1]');
    expect(getHostname({ host: '[::1]' }, config, false)).toBe('[::1]');
    expect(getHostname({}, config, false)).toBe('');
  });

  test('ignores the forwarded host on the cloud', () => {
    for (const host of ['foo.example.com', 'example.com', 'feedback.customer.org']) {
      expect(getHostname({ host, 'x-forwarded-host': 'www.other.org' }, config, false)).toBe(host);
    }
  });

  test('self-host only uses the forwarded host if a proxy replaced the host', () => {
    const forwarded = { 'x-forwarded-host': 'foo.example.com, proxy' };
    expect(getHostname({ host: 'clearflask-connect:9080', ...forwarded }, config, true)).toBe('foo.example.com');
    expect(getHostname({ host: 'clearflask-connect:9080' }, config, true)).toBe('clearflask-connect');
    expect(getHostname({ host: 'example.com', ...forwarded }, config, true)).toBe('example.com');
    expect(getHostname({ host: 'bar.example.com', ...forwarded }, config, true)).toBe('bar.example.com');
    expect(getHostname({ host: 'connect', ...forwarded }, { ...config, forceRedirectHttpToHttps: false }, true)).toBe('connect');
  });

  test('explicit setting wins', () => {
    const headers = { host: 'bar.example.com', 'x-forwarded-host': 'foo.example.com:443' };
    expect(getHostname(headers, { ...config, trustForwardedHost: true }, false)).toBe('foo.example.com');
    expect(getHostname({ ...headers, host: 'connect' }, { ...config, trustForwardedHost: false }, true)).toBe('connect');
  });
});

test('isMalformedUrl', () => {
  for (const url of ['/', '/post/a-b?x=1&y=%20#z', '/%C2%A0', '*', '/a|b\\"<>']) {
    expect(isMalformedUrl(url)).toBe(false);
  }
  for (const url of ['/\u00a0', '/\t', '/\f', '/ ', '/caf\u00e9', '/\n', '/\u007f']) {
    expect(isMalformedUrl(url)).toBe(true);
  }
});

describe('isUnframeable', () => {
  test('cloud parent domain is never frameable', () => {
    for (const path of ['/', '/dashboard', '/Dashboard/settings', '/%64ashboard', '/%zz', '/pricing', '/verify-email', '/api']) {
      expect(isUnframeable('example.com', path, config, false)).toBe(true);
    }
    expect(isUnframeable('example.com', '/api/v1/x', config, false)).toBe(false);
  });

  test('cloud projects stay frameable', () => {
    for (const path of ['/', '/embed/x', '/embed-status/post/x', '/dashboard']) {
      expect(isUnframeable('foo.example.com', path, config, false)).toBe(false);
      expect(isUnframeable('feedback.customer.org', path, config, false)).toBe(false);
    }
  });

  test('self-host only protects account pages, on every host', () => {
    for (const hostname of ['example.com', 'foo.example.com']) {
      for (const path of ['/', '/embed/x', '/embed-status/post/x', '/post/dashboard', '/dashboards']) {
        expect(isUnframeable(hostname, path, config, true)).toBe(false);
      }
      for (const path of ['/dashboard', '/Dashboard/settings', '/DASHBOARD', '/%64ashboard/x', '/%zz', '/verify-email', '/login']) {
        expect(isUnframeable(hostname, path, config, true)).toBe(true);
      }
    }
  });
});
