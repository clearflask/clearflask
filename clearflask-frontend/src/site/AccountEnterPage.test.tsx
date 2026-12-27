// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { createMuiTheme, ThemeProvider } from '@material-ui/core/styles';
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { Router } from 'react-router-dom';
import { createMemoryHistory } from 'history';
import ServerAdmin from '../api/serverAdmin';
import { OAuthFlow } from '../common/util/oauthUtil';
import { isOwnReturnUrl } from '../common/util/returnUrl';
import AccountEnterPage from './AccountEnterPage';
jest.mock('../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('../api/server', () => ({ Status: { PENDING: 'PENDING', FULFILLED: 'FULFILLED', REJECTED: 'REJECTED' } }));
jest.mock('../app/App', () => ({ SSO_TOKEN_PARAM_NAME: 'token' }));
jest.mock('./landing/AnimBubble', () => () => null);
jest.mock('./PricingPlan', () => () => null);
jest.mock('../common/util/returnUrl', () => ({ isOwnReturnUrl: jest.fn(), addTokenToReturnUrl: (url, name, token) => `#${encodeURIComponent(url)}-${token}` }));
jest.mock('react-i18next', () => ({
  useTranslation: () => ({ t: k => k }),
  withTranslation: () => (C) => { const R = require('react'); return R.forwardRef((props, ref) => <C {...props} ref={ref} t={k => k} />); },
}));

const invitation = { inviteeName: 'Joe', projectName: 'Project', role: 'Admin' };
let container: HTMLDivElement, state: any, dispatcher: any, reload: jest.Mock, history: any;
const flush = async () => { await act(async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); }); };
const button = (label: string) => Array.from(container.querySelectorAll<HTMLElement>('button, a')).find(b => b.textContent === label);
const render = async (props: any) => {
  await act(async () => {
    ReactDOM.render((
      <Provider store={{ getState: () => state, subscribe: () => () => { }, dispatch: () => { } } as any}>
        <ThemeProvider theme={createMuiTheme()}><Router history={history}><AccountEnterPage {...props} /></Router></ThemeProvider>
      </Provider>
    ), container);
  });
  await flush();
};
const click = async (label: string) => { act(() => { Simulate.click(button(label)!); }); await flush(); };
const givenInvitation = (invitationState: any) => { state.invitations.byId.invitation = invitationState; };
beforeEach(() => {
  history = createMemoryHistory();
  window.history.replaceState({}, '', '/login');
  sessionStorage.clear();
  (isOwnReturnUrl as jest.Mock).mockImplementation(url => url.startsWith('https://own'));
  state = {
    account: { account: { status: 'FULFILLED', account: { accountId: 'me', email: 'me@example.com', emailVerified: false, cfJwt: 'jwt' } } },
    plans: { plans: { status: 'FULFILLED', plans: [{ basePlanId: 'plan' }] } },
    invitations: { byId: {} },
  };
  dispatcher = {
    accountBindAdmin: jest.fn(async () => ({ account: state.account.account.account })),
    accountViewInvitationAdmin: jest.fn().mockResolvedValue(invitation),
    accountResendVerificationAdmin: jest.fn().mockResolvedValue({}),
    accountLogoutAdmin: jest.fn().mockResolvedValue({}),
  };
  (ServerAdmin.get as jest.Mock).mockReturnValue({ dispatchAdmin: async () => dispatcher, reloadForAccountChange: reload = jest.fn() });
  container = document.createElement('div'); document.body.appendChild(container);
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); });

test('expired invitation offers a signed in person ways to continue', async () => {
  givenInvitation({ status: 'REJECTED' });
  await render({ type: 'invitation', invitationId: 'invitation' });
  expect(container.textContent).toContain('me@example.com');
  expect(button('Go to dashboard')!.getAttribute('href')).toBe('/dashboard');
  await click('Use another account');
  expect(dispatcher.accountLogoutAdmin).toHaveBeenCalledTimes(1);
  expect(history.location.pathname).toBe('/login');
  expect(history.location.state).toEqual({ ADMIN_ENTER_INVITATION_ID: 'invitation', ADMIN_LOGIN_REDIRECT_TO: '/invitation/invitation' });
  expect(reload).toHaveBeenCalledTimes(1);
});
test('invitation for another email cannot be accepted', async () => {
  givenInvitation({ status: 'FULFILLED', invitation: { ...invitation, isForOtherAccount: true } });
  await render({ type: 'invitation', invitationId: 'invitation' });
  expect(container.textContent).toContain('sent to a different email address');
  expect(button('accept')).toBeUndefined();
  expect(button('Use another account')).toBeDefined();
});
test('email is compared before asking to verify it', async () => {
  givenInvitation({ status: 'FULFILLED', invitation });
  await render({ type: 'invitation', invitationId: 'invitation' });
  dispatcher.accountViewInvitationAdmin.mockResolvedValue({ ...invitation, isForOtherAccount: true });
  await click('accept');
  expect(dispatcher.accountResendVerificationAdmin).not.toHaveBeenCalled();
  dispatcher.accountViewInvitationAdmin.mockResolvedValue(invitation);
  await click('accept');
  expect(dispatcher.accountResendVerificationAdmin).toHaveBeenCalledTimes(1);
  expect(history.location.pathname).toBe('/verify-email');
});

describe('return url', () => {
  const own = 'https://own.example.com/sso';
  const signedOut = () => { state.account.account = {}; };
  const returnFromProvider = (cfReturnUrl: string) => {
    sessionStorage.setItem('oauth-state-cid', 'csrf');
    window.history.replaceState({}, '', '/login?code=code&state=' + encodeURIComponent(JSON.stringify({
      csrf: 'csrf', cid: 'cid', accountType: 'admin', extraData: JSON.stringify({ cfReturnUrl }),
    })));
  };

  test('is carried through the provider', async () => {
    signedOut();
    window.history.replaceState({}, '', '/login?cfr=' + encodeURIComponent(own));
    const open = jest.spyOn(OAuthFlow.prototype, 'openForAccount').mockImplementation(() => { });
    await render({ type: 'login' });
    await click(Array.from(container.querySelectorAll('button')).find(b => b.textContent?.includes('Google'))!.textContent!);
    expect(JSON.parse(open.mock.calls[0][2]!).cfReturnUrl).toBe(own);
    open.mockRestore();
  });
  test('is used after returning from the provider', async () => {
    returnFromProvider(own);
    await render({ type: 'login' });
    expect(window.location.hash).toBe(`#${encodeURIComponent(own)}-jwt`);
  });
  test('is validated again after returning from the provider', async () => {
    returnFromProvider('https://evil.example.com');
    await render({ type: 'login' });
    expect(window.location.hash).toBe('');
    expect(history.location.pathname).toBe('/dashboard');
  });
  test('checks for an existing session', async () => {
    signedOut();
    await render({ type: 'login' });
    expect(dispatcher.accountBindAdmin).toHaveBeenCalledTimes(1);
    ReactDOM.unmountComponentAtNode(container);
    window.history.replaceState({}, '', '/login?cfr=' + encodeURIComponent(own));
    await render({ type: 'login' });
    expect(dispatcher.accountBindAdmin).toHaveBeenCalledTimes(2);
  });
});
