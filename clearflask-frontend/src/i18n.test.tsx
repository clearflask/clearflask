// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { act } from 'react-dom/test-utils';

const COOKIE = 'x-cf-lang';
const setCookie = (name: string, value?: string) => {
  document.cookie = `${name}=${value || ''}; path=/${value ? '' : '; expires=Thu, 01 Jan 1970 00:00:00 GMT'}`;
};
const load = async (serverLanguage: string) => {
  jest.resetModules();
  jest.doMock('./common/util/htmlData', () => ({
    htmlDataRetrieve: (id: string) => id === '__SSR_I18N_INIT_LNG__' ? serverLanguage : undefined,
  }));
  const i18n = require('./i18n-csr').getI18n();
  if (!i18n.isInitialized) await new Promise<void>(resolve => i18n.on('initialized', () => resolve()));
  await i18n.loadLanguages(['en', 'de', 'fr', 'ar']);
  return i18n;
};
const renderPortal = async (i18n: any, langDefault: string) => {
  const React = require('react');
  const ReactDOM = require('react-dom');
  const { Provider } = require('react-redux');
  const { I18nextProvider } = require('react-i18next');
  const { ProjectForcedLanguageDetection } = require('./i18n');
  const state = { conf: { conf: { langDefault } } };
  const store = { getState: () => state, subscribe: () => () => { }, dispatch: () => { } };
  const container = document.createElement('div');
  await act(async () => {
    ReactDOM.render(
      <Provider store={store}><I18nextProvider i18n={i18n}><React.Suspense fallback=''><ProjectForcedLanguageDetection /></React.Suspense></I18nextProvider></Provider>,
      container);
  });
  ReactDOM.unmountComponentAtNode(container);
};

afterEach(() => { [COOKIE, `${COOKIE}-other`].forEach(name => setCookie(name)); });

test('text of the customer is shown as is', async () => {
  const i18n = await load('de');
  ['Roadmap: Q3', 'v2.0 is out. Read more', 'Hi {{name}}', 'See $t(save) and $t(a, b)', 'a:b.c', ''].forEach(text =>
    expect(i18n.t(text)).toBe(text));
  expect(i18n.t('new-category', { category: 'Bug: a.b' })).toContain('Bug: a.b');
  expect(i18n.t('missing', { defaultValue: 'Default {{a}}', a: 1 })).toBe('Default 1');
});

describe('default language of a project', () => {
  test('is used, but not remembered as the choice of the visitor', async () => {
    const i18n = await load('en');
    await renderPortal(i18n, 'de');
    expect(i18n.language).toBe('de');
    expect(document.documentElement.lang).toBe('de');
    expect(document.cookie).not.toContain(COOKIE);
  });
  test('does not override what the visitor selected', async () => {
    setCookie(`${COOKIE}-other`, 'es');
    setCookie(COOKIE, 'fr');
    const i18n = await load('fr');
    await renderPortal(i18n, 'de');
    expect(i18n.language).toBe('fr');
    expect(document.cookie).toContain(`${COOKIE}=fr`);
  });
  test('does not override what the visitor selects later', async () => {
    const i18n = await load('en');
    await i18n.changeLanguage('ar');
    expect(document.cookie).toContain(`${COOKIE}=ar`);
    expect(document.documentElement.lang).toBe('ar');
    expect(i18n.dir()).toBe('rtl');
    await renderPortal(i18n, 'de');
    expect(i18n.language).toBe('ar');
  });
});
