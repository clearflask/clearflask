// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { getOAuthProjectIdFromUrl, OAuthFlow } from './oauthUtil';

const flow = (projectId?: string) => new OAuthFlow({ accountType: 'slack-integration', redirectPath: '/dashboard', projectId });
const returnFrom = (started: OAuthFlow) => {
  const state = started.setState({ clientId: 'client', authorizeUrl: '' });
  window.history.replaceState({}, '', `/dashboard?code=code&state=${state}`);
};

test('authorization is only used for the project it was started for', () => {
  returnFrom(flow('one'));
  expect(getOAuthProjectIdFromUrl()).toBe('one');
  expect(flow('two').isResultForAnotherProject()).toBe(true);
  expect(flow('two').checkResult()).toBeUndefined();
  expect(flow('one').isResultForAnotherProject()).toBe(false);
  expect(flow('one').checkResult()).toMatchObject({ code: 'code' });
});

test('authorization started without a project is still accepted', () => {
  returnFrom(flow());
  expect(getOAuthProjectIdFromUrl()).toBeUndefined();
  expect(flow('one').checkResult()).toMatchObject({ code: 'code' });
  window.history.replaceState({}, '', '/dashboard?state=%7B');
  expect(getOAuthProjectIdFromUrl()).toBeUndefined();
});

test('GitLab is authorized at the configured instance', () => {
  const gitLab = flow('one');
  const open = jest.spyOn(gitLab, 'open').mockReturnValue(true);
  gitLab.openForGitLab();
  expect(open.mock.calls[0][0].authorizeUrl).toBe('https://gitlab.com/oauth/authorize');
  expect(open.mock.calls[0][2]).toBeUndefined();
  window.__OAUTH_CONFIG__ = { gitlabInstanceUrl: 'https://gitlab.example.com/' };
  gitLab.openForGitLab();
  expect(open.mock.calls[1][0].authorizeUrl).toBe('https://gitlab.example.com/oauth/authorize');
  expect(open.mock.calls[1][2]).toBe('https://gitlab.example.com/');
  delete window.__OAUTH_CONFIG__;
});
