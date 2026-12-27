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
