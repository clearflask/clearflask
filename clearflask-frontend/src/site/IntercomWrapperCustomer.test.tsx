// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import * as ReactRedux from 'react-redux';

jest.mock('../api/serverAdmin', () => ({ __esModule: true, default: { get: () => ({ isSuperAdminLoggedIn: () => false }) } }));
let container: HTMLDivElement, intercom: jest.Mock, tracking: any;
const boots = () => intercom.mock.calls.filter(([method]) => method === 'boot').length;
const render = async () => {
  const state = { conf: { conf: { integrations: { intercom: { appId: 'app' } } } }, users: { loggedIn: {} } };
  let IntercomWrapperCustomer: any;
  jest.isolateModules(() => {
    // Shares the hooks of the renderer
    jest.doMock('react', () => React);
    jest.doMock('react-redux', () => ReactRedux);
    tracking = require('../common/util/trackingDelay');
    IntercomWrapperCustomer = require('./IntercomWrapperCustomer').default;
  });
  await act(async () => {
    ReactDOM.render(<ReactRedux.Provider store={{ getState: () => state, subscribe: () => () => { }, dispatch: () => { } } as any}><IntercomWrapperCustomer /></ReactRedux.Provider>, container);
  });
};
beforeEach(() => {
  document.cookie = 'cookie-user-consent=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  intercom = (window as any).Intercom = jest.fn();
  container = document.createElement('div');
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); });

test('starts only once cookies are accepted', async () => {
  await render();
  expect(intercom).not.toHaveBeenCalled();
  await act(async () => { tracking.trackingConsent(); });
  expect(boots()).toBe(1);
});
test('stays off after cookies are rejected', async () => {
  await render();
  await act(async () => { tracking.trackingReject(); });
  await render();
  expect(intercom).not.toHaveBeenCalled();
});
test('starts right away when no consent is required', async () => {
  await render();
  await act(async () => { tracking.trackingImplicitConsent(); });
  expect(boots()).toBe(1);
});
