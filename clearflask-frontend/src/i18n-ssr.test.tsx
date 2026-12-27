/**
 * @jest-environment node
 */
// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import { renderToString } from 'react-dom/server';
import { I18nextProvider } from 'react-i18next';
import { Provider } from 'react-redux';
import { createStore } from 'redux';
import { ProjectForcedLanguageDetection } from './i18n';
import { createI18nHandler } from './i18n-ssr';

jest.spyOn(console, 'log').mockImplementation(() => { });
jest.spyOn(console, 'warn').mockImplementation(() => { });

const handler = createI18nHandler();

/** Language a page is rendered in for a project with a default language */
const pageLanguage = async (headers: { [name: string]: string }, cookies = {}, langDefault?: string): Promise<string> => {
  const req: any = { headers, cookies, header: name => headers[name], url: '/', query: {} };
  const res: any = { locals: {}, headers: {}, setHeader: () => { }, getHeader: () => undefined };
  await new Promise<void>(resolve => handler(req, res, () => resolve()));
  renderToString(
    <Provider store={createStore(() => ({ conf: { conf: { langDefault } } }) as any)}>
      <I18nextProvider i18n={req.i18n}>
        <ProjectForcedLanguageDetection />
      </I18nextProvider>
    </Provider>
  );
  await new Promise(resolve => setTimeout(resolve, 0));
  return req.i18n.language;
};

test('language chosen by one visitor does not change pages of others', async () => {
  expect(await pageLanguage({}, {}, 'de')).toBe('de');
  expect(await pageLanguage({}, { 'x-cf-lang': 'fr' }, 'de')).toBe('fr');
  expect(await pageLanguage({}, {}, 'de')).toBe('de');
});

test.each([
  ['nb-NO,nb;q=0.9', 'no'],
  ['nn', 'no'],
  ['no', 'no'],
  ['NB-no,en;q=0.5', 'no'],
  ['nl-NL,nl', 'nl'],
  ['nbx', 'en'],
])('accept language %s is served as %s', async (header, expected) => {
  expect(await pageLanguage({ 'accept-language': header })).toBe(expected);
});

test('browser detects norwegian', async () => {
  jest.resetModules();
  Object.defineProperty(global, 'navigator', { configurable: true, value: { languages: ['nb-NO', 'nb'], language: 'nb-NO' } });
  Object.defineProperty(global, 'document', { configurable: true, value: { documentElement: {} } });
  jest.doMock('./common/util/htmlData', () => ({ htmlDataRetrieve: () => undefined }));
  jest.doMock('./common/util/cookies', () => ({ __esModule: true, default: { getInstance: () => ({ get: () => undefined, unset: () => { } }) } }));
  const i18n = require('./i18n-csr').getI18n();
  await i18n.changeLanguage();
  expect(i18n.language).toBe('no');
});
