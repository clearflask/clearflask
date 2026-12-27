// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import fs from 'fs';
import path from 'path';
import { fetchWithCookieRecovery } from './cookieRecovery';

const html = fs.readFileSync(path.resolve(process.cwd(), 'public/index.html'), 'utf8');
const API_URL = 'https://clearflask.com/api/v1/account/bindadmin';
const SCRIPT_URL = 'https://clearflask.com/static/js/main.js';
const originalLocation = window.location;
let reload: jest.Mock;

beforeAll(() => {
  // eslint-disable-next-line no-new-func
  new Function(new DOMParser().parseFromString(html, 'text/html').getElementById('cookie-recovery')!.textContent!)();
});
beforeEach(() => {
  jest.useFakeTimers();
  reload = jest.fn();
  delete (window as any).location;
  (window as any).location = { reload };
});
afterEach(() => {
  jest.useRealTimers();
  (window as any).location = originalLocation;
  document.body.innerHTML = '';
});

const getFrame = () => document.querySelector('iframe');
const sendCleared = (source: any) => window.dispatchEvent(new MessageEvent('message', { data: 'cf-cookies-cleared', source }));
const failScript = (src: string) => {
  const script = document.createElement('script');
  script.type = 'text/plain';
  script.src = src;
  document.body.appendChild(script);
  script.dispatchEvent(new Event('error'));
};

test('refused call is repeated once after opening its path', async () => {
  const fetchApi = jest.fn().mockResolvedValueOnce({ status: 431 }).mockResolvedValueOnce({ status: 200 });
  const init = { method: 'POST', body: '{}' };
  const result = fetchWithCookieRecovery(fetchApi)(API_URL, init);
  for (let i = 0; i < 10; i++) await Promise.resolve();
  expect(getFrame()!.src).toBe(API_URL);
  sendCleared(window);
  expect(getFrame()).not.toBeNull();
  sendCleared(getFrame()!.contentWindow);
  expect(getFrame()).toBeNull();
  expect((await result).status).toBe(200);
  expect(fetchApi.mock.calls).toEqual([[API_URL, init], [API_URL, init]]);
});

test('other failures are returned as they are', async () => {
  const fetchApi = jest.fn().mockResolvedValue({ status: 500 });
  expect((await fetchWithCookieRecovery(fetchApi)(API_URL)).status).toBe(500);
  expect(fetchApi).toHaveBeenCalledTimes(1);
  expect(getFrame()).toBeNull();
});

test('page reloads if cookies kept one of our scripts from loading', () => {
  failScript('https://example.com/static/js/main.js');
  expect(getFrame()).toBeNull();

  failScript(SCRIPT_URL);
  expect(getFrame()!.src).toBe(SCRIPT_URL);
  getFrame()!.onload!(new Event('load'));
  jest.advanceTimersByTime(1000);
  expect(getFrame()).toBeNull();
  expect(reload).not.toHaveBeenCalled();

  failScript(SCRIPT_URL);
  sendCleared(getFrame()!.contentWindow);
  expect(reload).toHaveBeenCalledTimes(1);
});
