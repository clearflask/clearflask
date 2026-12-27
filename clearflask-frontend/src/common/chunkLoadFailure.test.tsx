// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import loadable from '@loadable/component';
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { failedModule, reloadForNewChunks } from './chunkLoadFailure';

let reload: jest.Mock;
const originalLocation = window.location;
beforeEach(() => {
  reload = jest.fn();
  delete (window as any).location;
  (window as any).location = { reload };
  sessionStorage.clear();
});
afterEach(() => {
  (window as any).location = originalLocation;
  jest.restoreAllMocks();
});

test.each<[string, any]>([
  ['default', undefined],
  ['named', { resolveComponent: module => module.Landing }],
])('a failed %s component is replaced with a way to refresh', async (name, options) => {
  const Page = loadable(() => Promise.reject(new Error('Loading chunk failed')).catch(() => failedModule), options);
  const container = document.createElement('div');
  await act(async () => { ReactDOM.render(<Page />, container); });
  expect(container.textContent).toContain('Failed to load');
  document.body.appendChild(container);
  act(() => { container.querySelector('button')!.dispatchEvent(new MouseEvent('click', { bubbles: true })); });
  expect(reload).toHaveBeenCalled();
  ReactDOM.unmountComponentAtNode(container);
  container.remove();
});

test('page is reloaded once and again only much later', () => {
  const now = jest.spyOn(Date, 'now').mockReturnValue(1e12);
  expect(reloadForNewChunks()).toBe(true);
  expect(reloadForNewChunks()).toBe(false);
  now.mockReturnValue(1e12 + 60 * 60 * 1000);
  expect(reloadForNewChunks()).toBe(true);
  expect(reload).toHaveBeenCalledTimes(2);
});

test('page is not reloaded while offline or when that cannot be remembered', () => {
  const online = jest.spyOn(navigator, 'onLine', 'get').mockReturnValue(false);
  expect(reloadForNewChunks()).toBe(false);
  online.mockReturnValue(true);
  jest.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new Error('Denied'); });
  expect(reloadForNewChunks()).toBe(false);
  expect(reload).not.toHaveBeenCalled();
});
