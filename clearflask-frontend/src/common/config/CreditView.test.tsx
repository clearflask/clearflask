// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { creditFormatVal } from './CreditView';

it('formats credits', () => {
  expect(creditFormatVal(1250, { prefix: '$', multiplier: 0.01, minimumFractionDigits: 2 })).toBe('$12.50');
  expect(creditFormatVal(1500, { suffix: 'k', multiplier: 0.001, maximumFractionDigits: 2 })).toBe('1.5k');
  expect(creditFormatVal(1234, { maximumFractionDigits: -2 })).toBe('1,200');
});

it('tolerates out of range decimals', () => {
  for (const minimumFractionDigits of [-1, 1.5, 101]) {
    expect(parseFloat(creditFormatVal(5, { minimumFractionDigits }))).toBe(5);
  }
  expect(creditFormatVal(5, { maximumFractionDigits: 400 })).toBe('5');
});
