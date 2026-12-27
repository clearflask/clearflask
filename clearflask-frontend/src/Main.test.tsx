// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import i18next from 'i18next';
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { closeLoadingScreen } from './common/loadingScreen';
import { isProd, isSelfHostLike } from './common/util/detectEnv';
import { trackingImplicitConsent } from './common/util/trackingDelay';
import windowIso from './common/windowIso';
import Main from './Main';

let mockLocation: any;
jest.mock('./common/windowIso', () => ({
  __esModule: true,
  default: new Proxy(jest.requireActual('./common/windowIso').default, {
    get: (target, key) => {
      if (key === 'location' && mockLocation) return mockLocation;
      const value = target[key];
      return typeof value === 'function' && !value.prototype ? value.bind(target) : value;
    },
    set: (target, key, value) => { target[key] = value; return true; },
  }),
}));
jest.mock('./common/loadingScreen', () => ({ closeLoadingScreen: jest.fn() }));
jest.mock('./common/util/detectEnv', () => ({ ...jest.requireActual('./common/util/detectEnv'), isProd: jest.fn(), isSelfHostLike: jest.fn() }));
jest.mock('./common/util/trackingDelay', () => ({ trackingBlock: jest.fn(), trackingImplicitConsent: jest.fn() }));
jest.mock('./app/App', () => ({ __esModule: true, default: () => <div>portal</div> }));
jest.mock('./site/Site', () => ({ __esModule: true, default: () => <div>site</div> }));
jest.mock('./site/EmailVerificationPage', () => ({ __esModule: true, default: () => <div>verification</div> }));
jest.mock('./site/ChatwootWrapperMain', () => () => null);
jest.mock('./site/HotjarWrapperMain', () => () => null);
jest.mock('./app/utils/CaptchaChallenger', () => () => null);

let container: HTMLDivElement;
const parentDomain = windowIso.parentDomain;
beforeEach(() => {
  (isProd as jest.Mock).mockReturnValue(true);
  (isSelfHostLike as jest.Mock).mockReturnValue(false);
  (trackingImplicitConsent as jest.Mock).mockClear();
  (closeLoadingScreen as jest.Mock).mockClear();
  container = document.createElement('div');
  document.body.appendChild(container);
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
  windowIso.parentDomain = parentDomain;
  mockLocation = undefined;
  window.history.replaceState(null, '', '/');
});
const render = async () => {
  const i18n = i18next.createInstance({ lng: 'en', resources: {} });
  await i18n.init();
  await act(async () => {
    ReactDOM.render(<Main i18n={i18n} />, container);
    for (let i = 0; i < 10; i++) await new Promise(resolve => setTimeout(resolve, 0));
  });
};

test.each([
  ['www.clearflask.com', 'https://clearflask.com/x?a=b'],
  ['www.acme.com', undefined],
])('%s redirects to %s', (hostname, expected) => {
  const replace = jest.fn();
  mockLocation = { hostname, origin: `https://${hostname}`, pathname: '/x', search: '?a=b', replace };
  const element = new Main({ i18n: i18next.createInstance() }).render();
  expect(element === null).toBe(!!expected);
  expect(replace.mock.calls).toEqual(expected ? [[expected]] : []);
});

test('consent is implied on our own site', async () => {
  windowIso.parentDomain = window.location.hostname;
  await render();
  expect(container.textContent).toContain('site');
  expect(trackingImplicitConsent).toHaveBeenCalled();
});

test.each([true, false])('consent is left to the project on a portal (self-host: %s)', async isSelfHost => {
  (isSelfHostLike as jest.Mock).mockReturnValue(isSelfHost);
  await render();
  expect(container.textContent).toContain('portal');
  expect(trackingImplicitConsent).not.toHaveBeenCalled();
});

test('verification page closes the loading screen', async () => {
  windowIso.parentDomain = window.location.hostname;
  window.history.replaceState(null, '', '/verify-email');
  await render();
  expect(container.textContent).toContain('verification');
  expect(closeLoadingScreen).toHaveBeenCalled();
});
