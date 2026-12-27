// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import * as ReactRedux from 'react-redux';
import { createStore } from 'redux';
jest.mock('react-i18next', () => ({ useTranslation: () => ({ t: k => k }) }));

let container: HTMLDivElement, tracking: any, store: any;
const render = () => {
  let CookieConsenter: any, styles: any;
  jest.isolateModules(() => {
    // Shares the hooks of the renderer
    jest.doMock('react', () => React);
    jest.doMock('react-redux', () => ReactRedux);
    tracking = require('../../common/util/trackingDelay');
    styles = require('@material-ui/core/styles');
    CookieConsenter = require('./CookieConsenter').CookieConsenter;
  });
  // Private project before login
  store = createStore((state: any = { conf: { status: 'FULFILLED', onboardBefore: {} } }, action: any) => action.conf ? { conf: { conf: action.conf } } : state);
  act(() => {
    ReactDOM.render((
      <ReactRedux.Provider store={store}>
        <styles.ThemeProvider theme={styles.createMuiTheme()}><CookieConsenter /></styles.ThemeProvider>
      </ReactRedux.Provider>
    ), container);
  });
};
const logIn = (conf: any) => act(() => { store.dispatch({ type: 'conf', conf }); });
const builtIn = { cookieConsent: { builtIn: { title: 'cookies' } } };
beforeEach(() => {
  document.cookie = 'cookie-user-consent=; expires=Thu, 01 Jan 1970 00:00:00 GMT; path=/';
  container = document.createElement('div'); document.body.appendChild(container);
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); });

test('private project asks for consent after login', () => {
  render();
  expect(tracking.trackingIsConsented()).toBeUndefined();
  logIn(builtIn);
  expect(tracking.trackingIsConsented()).toBeUndefined();
  expect(container.textContent).toContain('cookies');
});
test('private project keeps cookies rejected', () => {
  document.cookie = 'cookie-user-consent=rejected; path=/';
  render();
  expect(tracking.trackingIsConsented()).toBe(false);
  logIn(builtIn);
  expect(tracking.trackingIsConsented()).toBe(false);
});
test('no consent is needed once the config does not ask for it', () => {
  render();
  logIn({});
  expect(tracking.trackingIsConsented()).toBe(true);
});
