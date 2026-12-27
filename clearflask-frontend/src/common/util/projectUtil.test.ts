// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { getProjectLoginLink } from './projectUtil';

const token = '/?authToken=a%2Bb%3D';

it('keeps the scheme and port the dashboard is reached on', () => {
  const local = { protocol: 'http:', hostname: 'localhost', port: '9080' };
  expect(getProjectLoginLink('https://feedback.localhost' + token, local)).toBe('http://feedback.localhost:9080' + token);
  expect(getProjectLoginLink('https://localhost' + token, local)).toBe('http://localhost:9080' + token);
  expect(getProjectLoginLink('https://feedback.customer.org' + token, local)).toBe('http://feedback.customer.org' + token);
  expect(getProjectLoginLink('https://feedback.example.com' + token, { protocol: 'https:', hostname: 'example.com', port: '' }))
    .toBe('https://feedback.example.com' + token);
});
