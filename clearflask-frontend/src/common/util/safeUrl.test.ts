// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
/* eslint-disable no-script-url */
import { OAuthFlow } from './oauthUtil';
import { getEmbedPath } from './projectUtil';
import { safeLinkUrl, safeWebUrl, websiteUrl } from './safeUrl';

const SCRIPT_URLS = [
  'javascript:alert(1)',
  'JaVaScRiPt:alert(1)',
  ' javascript:alert(1)',
  '\u0001javascript:alert(1)',
  'java\nscript:alert(1)',
  'java\tscript:alert(1)',
  'javascript:alert(1)//https://example.com',
  'data:text/html,<script>alert(1)</script>',
  'vbscript:alert(1)',
];

test.each(SCRIPT_URLS)('refuses %j', url => {
  expect(safeWebUrl(url)).toBeUndefined();
  expect(safeLinkUrl(url)).toBeUndefined();
  expect(websiteUrl(url)).toMatch(/^https:\/\//);
});
test.each(['https://example.com', 'http://example.com', 'HTTPS://example.com/?r=<return_uri>', '//example.com/a', '/sso', '/oauth?a=b', 'example.com'])('keeps %j', url => {
  expect(safeWebUrl(url)).toBe(url);
  expect(safeLinkUrl(url)).toBe(url);
});
test('email and phone are allowed for links only', () => {
  ['mailto:a@example.com', 'mailto://support@example.com', 'tel:+123'].forEach(url => {
    expect(safeLinkUrl(url)).toBe(url);
    expect(safeWebUrl(url)).toBeUndefined();
  });
});
test('empty values yield no link', () => {
  [undefined, ''].forEach(url => {
    expect(safeWebUrl(url)).toBeUndefined();
    expect(safeLinkUrl(url)).toBeUndefined();
    expect(websiteUrl(url)).toBeUndefined();
  });
});
test('website scheme is only added when missing', () => {
  expect(websiteUrl('example.com')).toBe('https://example.com');
  expect(websiteUrl('example.com:8080')).toBe('https://example.com:8080');
  expect(websiteUrl(' http://example.com')).toBe('http://example.com');
  expect(websiteUrl('https://example.com')).toBe('https://example.com');
});

describe('OAuth', () => {
  const open = jest.spyOn(window, 'open').mockImplementation(() => null);
  const flow = new OAuthFlow({ accountType: 'user', redirectPath: '/oauth' });
  beforeEach(() => open.mockClear());

  test('does not open a script URL', () => {
    const href = window.location.href;
    SCRIPT_URLS.forEach(authorizeUrl => {
      expect(flow.open({ clientId: 'c', authorizeUrl: `${authorizeUrl}//` }, 'window')).toBe(false);
      expect(flow.open({ clientId: 'c', authorizeUrl: `${authorizeUrl}//` }, 'self')).toBe(false);
    });
    expect(open).not.toHaveBeenCalled();
    expect(window.location.href).toBe(href);
  });
  test.each(['https://github.com/login/oauth/authorize', '/oauth'])('opens %s', authorizeUrl => {
    expect(flow.open({ clientId: 'c', authorizeUrl }, 'window')).toBe(true);
    expect(open.mock.calls[0][0]).toContain(`${authorizeUrl}?response_type=code&client_id=c`);
  });
});

describe('embed path', () => {
  test('is unchanged for ordinary slugs', () => {
    expect(getEmbedPath('')).toBe('/embed/');
    expect(getEmbedPath('feedback')).toBe('/embed/feedback');
    expect(getEmbedPath('a/b-c_1')).toBe('/embed/a/b-c_1');
  });
  test.each([`x'><img src=x>`, `x"><img src=x>`])('cannot leave an attribute: %s', slug => {
    [`<iframe src='${getEmbedPath(slug)}'></iframe>`, `<iframe src="${getEmbedPath(slug)}"></iframe>`].forEach(html => {
      const div = document.createElement('div');
      div.innerHTML = html;
      expect(div.querySelectorAll('*').length).toBe(1);
    });
  });
});
