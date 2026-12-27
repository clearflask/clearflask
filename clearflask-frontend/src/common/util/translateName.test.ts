// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import i18n from 'i18next';
import { translateName } from './translateName';

test('translates template names and leaves any other name as is', async () => {
  const instance = i18n.createInstance();
  await instance.init({ lng: 'de', ns: ['app', 'site'], defaultNS: 'site', resources: { de: { app: { new: 'Neu', v1: { 2: 'x' } }, site: {} } } });
  const t = instance.getFixedT(null, 'site');
  expect(translateName(t, 'new')).toBe('Neu');
  for (const name of ['v1.2: Foo', 'app:new', 'site:other', 'v1.2', 'Use {{name}} $t(new)', 'New']) {
    expect(translateName(t, name)).toBe(name);
  }
});
