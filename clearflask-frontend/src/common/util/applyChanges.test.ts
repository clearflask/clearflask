// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { applyChanges } from './applyChanges';

test('changes are applied on top of what the target changed', () => {
  expect(applyChanges(
    { name: 'a', slug: 's', removed: 1, list: [{ x: 1, y: 1 }, { x: 2 }], added: undefined },
    { name: 'b', slug: 's', list: [{ x: 1, y: 1 }, { x: 3 }], added: { z: 1 } },
    { name: 'a', slug: 's2', removed: 1, list: [{ x: 9, y: 1 }, { x: 2 }] },
  )).toEqual({ name: 'b', slug: 's2', list: [{ x: 9, y: 1 }, { x: 3 }], added: { z: 1 } });
});
test('changed value wins over a changed target', () => {
  expect(applyChanges({ a: 1, l: [1] }, { a: 2, l: [1, 2] }, { a: 3, l: [3] })).toEqual({ a: 2, l: [1, 2] });
});
