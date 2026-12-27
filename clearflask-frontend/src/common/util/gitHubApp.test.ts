// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { isSelfHostLike } from './detectEnv';
import { isGitHubAppConfigured, OAuthFlow } from './oauthUtil';

jest.mock('./detectEnv', () => ({ isProd: () => true, isSelfHostLike: jest.fn() }));

const flow = new OAuthFlow({ accountType: 'github-integration', redirectPath: '/github' });
const getClientId = () => {
  const open = jest.spyOn(flow, 'open').mockReturnValue(true);
  flow.openForGitHubApp();
  return open.mock.calls[open.mock.calls.length - 1][0].clientId;
};
afterEach(() => { window.__OAUTH_CONFIG__ = undefined; });

test('hosted service uses its own App', () => {
  (isSelfHostLike as jest.Mock).mockReturnValue(false);
  expect(isGitHubAppConfigured()).toBe(true);
  expect(getClientId()).toBe('Iv1.4c1c98e9e6c71cae');
});
test('self-host uses only a configured App', () => {
  (isSelfHostLike as jest.Mock).mockReturnValue(true);
  window.__OAUTH_CONFIG__ = { githubAppClientId: null, githubAppName: null } as any;
  expect(isGitHubAppConfigured()).toBe(false);
  window.__OAUTH_CONFIG__ = { githubAppClientId: 'mine', githubAppName: 'my-app' };
  expect(isGitHubAppConfigured()).toBe(true);
  expect(getClientId()).toBe('mine');
});
