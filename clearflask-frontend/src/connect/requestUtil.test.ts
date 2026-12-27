/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { asyncHandler, getCertName, getHostname, getHstsPolicy, hostCacheControl, isMalformedUrl, isUnframeable } from './requestUtil';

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

test('hostCacheControl forbids storing a response chosen by the forwarded host', () => {
  const custom = { host: 'feedback.customer.org', 'x-forwarded-host': 'other.example.com' };
  expect(hostCacheControl(custom, 'public, max-age=60', config, true)).toBe('private, no-store');
  expect(hostCacheControl(custom, undefined, config, true)).toBe('private, no-store');
  expect(hostCacheControl(custom, 'public, max-age=60', { ...config, trustForwardedHost: true }, false)).toBe('private, no-store');
  // Header absent, same as Host, or ignored
  expect(hostCacheControl({ host: custom.host }, 'public, max-age=60', config, true)).toBe('public, max-age=60');
  expect(hostCacheControl({ host: custom.host }, undefined, config, true)).toBe(undefined);
  expect(hostCacheControl({ host: 'Feedback.Customer.org:443', 'x-forwarded-host': custom.host }, 'public, max-age=60', config, true)).toBe('public, max-age=60');
  expect(hostCacheControl(custom, 'public, max-age=60', config, false)).toBe('public, max-age=60');
  expect(hostCacheControl(custom, 'public, max-age=60', { ...config, trustForwardedHost: false }, true)).toBe('public, max-age=60');
});

test('getCertName', () => {
  for (const name of ['foo.example.com', 'foo.example.com.', 'Foo.Example.com', 'foo.example.com..']) {
    expect(getCertName(name, 'example.com')).toBe('foo.example.com');
  }
  expect(getCertName('example.com.', 'example.com')).toBe('example.com');
  expect(getCertName('feedback.customer.org.', 'example.com')).toBe('feedback.customer.org');
  for (const name of ['foo.x.example.com', 'foo.x.example.com.', 'foo.x.example.com..', '.', '', 'a.'.repeat(200)]) {
    expect(getCertName(name, 'example.com')).toBeUndefined();
  }
  expect(getCertName('Foo.x.example.com.', 'example.com', true)).toBe('foo.x.example.com');
  expect(getCertName('.', 'example.com', true)).toBeUndefined();
});

test('getHstsPolicy covers subdomains of our own domain only', () => {
  const plain = 'max-age=31536000';
  const wide = 'max-age=31536000; includeSubDomains; preload';
  const hosted = { parentDomain: 'clearflask.com' };
  for (const hostname of ['clearflask.com', 'foo.clearflask.com', 'clearflask.com.', 'foo.clearflask.com.']) {
    expect(getHstsPolicy(hostname, hosted)).toBe(wide);
  }
  for (const hostname of ['customer.org', 'feedback.customer.org', 'feedback.customer.org.', 'notclearflask.com.', 'notclearflask.com', '']) {
    expect(getHstsPolicy(hostname, hosted)).toBe(plain);
  }
  expect(getHstsPolicy('example.com', config)).toBe(plain);
  expect(getHstsPolicy('foo.example.com', config)).toBe(plain);
});

test('asyncHandler passes on a rejection', async () => {
  const next = jest.fn();
  await asyncHandler(() => Promise.reject({ status: 400 }))({} as any, {} as any, next);
  expect(next).toHaveBeenCalledWith({ status: 400 });
  next.mockClear();
  await asyncHandler(async () => { })({} as any, {} as any, next);
  expect(next).not.toHaveBeenCalled();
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
