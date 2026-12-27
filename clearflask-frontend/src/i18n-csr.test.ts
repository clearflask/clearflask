// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { htmlDataCreate } from './common/util/htmlData';
import { LANGUAGE_SELECTION_COOKIE_NAME } from './i18n';
import { applyUserSelection, getI18n } from './i18n-csr';

test('chosen language replaces the one of a cached page only after it was hydrated', async () => {
  document.body.innerHTML = htmlDataCreate('__SSR_I18N_INIT_LNG__', 'en')
    + htmlDataCreate('__SSR_I18N_INIT_STORE__', { en: { app: {}, site: {} } });
  document.cookie = `${LANGUAGE_SELECTION_COOKIE_NAME}-other=de`;
  const i18n = getI18n();
  expect(i18n.language).toBe('en');
  applyUserSelection();
  expect(i18n.language).toBe('en');

  document.cookie = `${LANGUAGE_SELECTION_COOKIE_NAME}=es`;
  const changed = new Promise(resolve => i18n.on('languageChanged', resolve));
  applyUserSelection();
  expect(await changed).toBe('es');
  expect(document.cookie).toContain(`${LANGUAGE_SELECTION_COOKIE_NAME}=es`);
});
