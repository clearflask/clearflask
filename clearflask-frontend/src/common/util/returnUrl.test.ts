// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import windowIso from '../windowIso';
import { isProd } from './detectEnv';
import { addTokenToReturnUrl, isOwnReturnUrl } from './returnUrl';

jest.mock('../windowIso', () => ({ __esModule: true, default: { location: {} } }));
jest.mock('./detectEnv', () => ({ isProd: jest.fn() }));

const setLocation = (protocol: string, host: string) => { (windowIso as any).location = { protocol, host }; };
beforeEach(() => {
  setLocation('https:', 'clearflask.com');
  (isProd as jest.Mock).mockReturnValue(true);
});

test.each([
  'https://clearflask.com/dashboard',
  'https://product.clearflask.com/sso',
])('accepts %s', url => {
  expect(isOwnReturnUrl(url)).toBe(true);
});

test.each([
  'https://customer.clearflask.com/',
  'https://customer.clearflask.com/#',
  'https://a.product.clearflask.com/',
  'https://evilproduct.clearflask.com/',
  'https://product.clearflask.com.example.com/',
  'https://notclearflask.com/',
  'https://user@product.clearflask.com/',
  'https://product.clearflask.com@example.com/',
  'https://product.clearflask.com:8443/',
  'http://product.clearflask.com/',
  // eslint-disable-next-line no-script-url
  'javascript:alert(1)//product.clearflask.com',
  '/dashboard',
])('rejects %s', url => {
  expect(isOwnReturnUrl(url)).toBe(false);
});

test('mock projects on localhost subdomains work only outside production', () => {
  setLocation('http:', 'localhost:3000');
  expect(isOwnReturnUrl('http://greatproduct.localhost:3000/sso')).toBe(false);
  expect(isOwnReturnUrl('http://product.localhost:3000/sso')).toBe(true);
  (isProd as jest.Mock).mockReturnValue(false);
  expect(isOwnReturnUrl('http://greatproduct.localhost:3000/sso')).toBe(true);
});

test.each([
  ['https://product.clearflask.com/sso', 'https://product.clearflask.com/sso?token=jwt'],
  ['https://product.clearflask.com/#', 'https://product.clearflask.com/?token=jwt'],
  ['https://product.clearflask.com/?x=', 'https://product.clearflask.com/?x=&token=jwt'],
  ['https://product.clearflask.com/?token=a&token=b', 'https://product.clearflask.com/?token=jwt'],
])('adds a single top level token to %s', (url, expected) => {
  expect(addTokenToReturnUrl(url, 'token', 'jwt')).toBe(expected);
});
