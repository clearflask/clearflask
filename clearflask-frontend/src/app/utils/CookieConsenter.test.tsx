// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { createMuiTheme } from '@material-ui/core';
import { ThemeProvider } from '@material-ui/styles';
import { Provider } from 'react-redux';
import { createStore } from 'redux';

jest.mock('../../common/util/detectEnv', () => ({ ...jest.requireActual('../../common/util/detectEnv'), isProd: () => true }));

let container: HTMLDivElement;
const builtIn = { title: 'Cookies', description: 'd', accept: 'Yes', reject: 'No' };
const setup = (conf?: object) => {
  let tracking: any;
  let CookieConsenter: any;
  jest.isolateModules(() => {
    // Consent is remembered for as long as the page is open
    jest.doMock('react', () => React);
    jest.doMock('@material-ui/styles', () => jest.requireActual('@material-ui/styles'));
    jest.doMock('react-redux', () => jest.requireActual('react-redux'));
    tracking = require('../../common/util/trackingDelay');
    CookieConsenter = require('./CookieConsenter').CookieConsenter;
  });
  const tracker = jest.fn();
  tracking.trackingBlock(tracker);
  const store = createStore((state: any = { conf: { conf } }, action: any) => action.type === 'set' ? { conf: { conf: action.conf } } : state);
  act(() => { ReactDOM.render(<Provider store={store}><ThemeProvider theme={createMuiTheme()}><CookieConsenter /></ThemeProvider></Provider>, container); });
  return { tracker, tracking, load: (loaded: object) => act(() => { store.dispatch({ type: 'set', conf: loaded }); }) };
};
const button = (label: string) => Array.from(document.querySelectorAll('button')).find(b => b.textContent === label);

beforeEach(() => {
  container = document.createElement('div');
  document.body.appendChild(container);
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
  document.cookie = 'cookie-user-consent=; Path=/; Expires=Thu, 01 Jan 1970 00:00:01 GMT;';
});

test('private portal asks for consent once its config arrives', () => {
  const { tracker, load } = setup();
  expect(tracker).not.toHaveBeenCalled();
  load({ cookieConsent: { builtIn } });
  expect(button('Yes')).toBeDefined();
  expect(tracker).not.toHaveBeenCalled();
  act(() => { button('Yes')!.click(); });
  expect(tracker).toHaveBeenCalledTimes(1);
});

test('no consent is needed without a consent setting', () => {
  const { tracker, load } = setup();
  load({});
  expect(tracker).toHaveBeenCalledTimes(1);
});

test('an earlier rejection is kept', () => {
  document.cookie = 'cookie-user-consent=rejected; Path=/';
  const { tracker, tracking } = setup({});
  expect(tracker).not.toHaveBeenCalled();
  expect(tracking.trackingIsConsented()).toBe(false);
});
