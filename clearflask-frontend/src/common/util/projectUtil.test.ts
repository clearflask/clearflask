// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { getProjectLoginLink } from './projectUtil';

it('keeps the scheme and port the dashboard is reached on', () => {
  expect(getProjectLoginLink('http://feedback.localhost:9080', 'https://feedback.localhost/?authToken=a%2Bb%3D'))
    .toBe('http://feedback.localhost:9080/?authToken=a%2Bb%3D');
  expect(getProjectLoginLink('https://feedback.example.com', 'https://feedback.example.com/')).toBe('https://feedback.example.com');
});
