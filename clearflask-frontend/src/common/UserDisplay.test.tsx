// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { DisplayUserName } from './UserDisplay';

test('user without a name is not displayed by an id that is made of the name', () => {
  expect(DisplayUserName({ userId: 'jane-roe-smith-k3f' })).toBe('Anonymous');
  expect(DisplayUserName({ userId: '0123456789abcdef0123456789abcdef' })).toBe('Anon01234');
  expect(DisplayUserName({ userId: 'jane-roe-smith-k3f', name: 'Jane' })).toBe('Jane');
});
