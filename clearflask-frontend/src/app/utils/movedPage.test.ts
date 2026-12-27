// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { getMovedPageUrl } from './movedPage';

test('links in earlier credit emails lead to the account page', () => {
  expect(getMovedPageUrl({ pathname: '/transaction', search: '?authToken=abc' })).toBe('/account?authToken=abc');
  expect(getMovedPageUrl({ pathname: '/embed/transaction', search: '' })).toBe('/embed/account');
  expect(getMovedPageUrl({ pathname: '/transactions', search: '' })).toBeUndefined();
});
