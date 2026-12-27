// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
jest.mock('react-i18next', () => ({
  withTranslation: () => (C) => (props) => <C {...props} i18n={{ language: 'fr' }} />,
}));

let container: HTMLDivElement, ChatwootWrapper: any, chatwoot: any;
const userData = { identity: 'hash', email: 'me@example.com', name: 'Me', basePlanId: 'standard2', subscriptionStatus: 'ActiveTrial' };
const render = (props: any) => act(() => { ReactDOM.render(<ChatwootWrapper websiteToken="token" {...props} />, container); });
const ready = () => act(() => { (window as any).$chatwoot = chatwoot; window.dispatchEvent(new Event('chatwoot:ready')); });
beforeEach(() => {
  document.head.appendChild(document.createElement('script'));
  jest.isolateModules(() => { jest.doMock('react', () => React); ChatwootWrapper = require('./ChatwootWrapper').default; });
  chatwoot = { setUser: jest.fn(), setCustomAttributes: jest.fn(), setLocale: jest.fn(), reset: jest.fn(), toggleBubbleVisibility: jest.fn() };
  container = document.createElement('div');
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); });

test('account loaded before the widget is identified once it is ready', () => {
  render({ userData });
  ready();
  expect(chatwoot.setLocale).toHaveBeenCalledWith('fr');
  expect(chatwoot.setUser).toHaveBeenCalledWith('me@example.com', { email: 'me@example.com', name: 'Me', identifier_hash: 'hash' });
  expect(chatwoot.setCustomAttributes).toHaveBeenCalledWith({ pricingPlan: 'standard2', subscriptionStatus: 'ActiveTrial' });
  render({ userData });
  expect(chatwoot.setUser).toHaveBeenCalledTimes(1);
});
test('account is identified by the instance that is mounted once the widget is ready', () => {
  render({ key: 'site', userData });
  render({ key: 'dashboard', userData });
  ready();
  expect(chatwoot.setLocale).toHaveBeenCalledWith('fr');
  expect(chatwoot.setUser).toHaveBeenCalledTimes(1);
});
test('widget disabled while loading is hidden once it is ready', () => {
  render({});
  render({ disabled: true });
  ready();
  expect(chatwoot.toggleBubbleVisibility).toHaveBeenCalledWith('hide');
});
