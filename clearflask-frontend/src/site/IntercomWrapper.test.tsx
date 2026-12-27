// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';

let container: HTMLDivElement, IntercomWrapper: any, intercom: jest.Mock;
const a = { user_hash: 'hash-a', email: 'a@example.com' };
const b = { user_hash: 'hash-b', email: 'b@example.com' };
const render = (userData?: any) => act(() => { ReactDOM.render(<IntercomWrapper appId="app" userData={userData} dontUseThisComponentDirectly />, container); });
const calls = () => intercom.mock.calls.filter(([method]) => ['boot', 'update', 'shutdown'].includes(method)).slice(1);
beforeEach(() => {
  jest.isolateModules(() => { IntercomWrapper = require('./IntercomWrapper').default; });
  intercom = (window as any).Intercom = jest.fn();
  container = document.createElement('div');
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); });

test('sign out ends the session and starts an anonymous one', () => {
  render(a); intercom.mock.calls.splice(0, intercom.mock.calls.length - 1);
  render();
  expect(calls()).toEqual([['shutdown', { app_id: 'app' }], ['boot', { app_id: 'app' }]]);
});
test('switching users starts a new session', () => {
  render(a); intercom.mock.calls.splice(0, intercom.mock.calls.length - 1);
  render(b);
  expect(calls()).toEqual([['shutdown', { app_id: 'app' }], ['boot', { app_id: 'app', ...b }]]);
});
test('anonymous chat carries over when signing in', () => {
  render(); intercom.mock.calls.splice(0, intercom.mock.calls.length - 1);
  render(a);
  expect(calls()).toEqual([['update', { app_id: 'app', ...a }]]);
});
