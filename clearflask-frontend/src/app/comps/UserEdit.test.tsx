// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { ThemeProvider, createMuiTheme } from '@material-ui/core/styles';
import { SnackbarProvider } from 'notistack';
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import ServerAdmin from '../../api/serverAdmin';
import { saltHashPassword } from '../../common/util/auth';
import UserEdit from './UserEdit';
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('../../api/server', () => ({ Status: { PENDING: 'pending', FULFILLED: 'fulfilled', REJECTED: 'rejected' } }));
jest.mock('../../common/AvatarDisplay', () => () => <div />);
jest.mock('../../common/UserDisplay', () => ({ DisplayUserName: () => '' }));
jest.mock('../../common/config/CreditView', () => () => <div />);
jest.mock('../LoadingPage', () => () => <div />);
jest.mock('../utils/TimeAgoI18n', () => () => <div />);
const mockPush = { isSubscribed: jest.fn(), unsubscribe: jest.fn() };
jest.mock('../../common/notification/webNotification', () => ({
  __esModule: true, Status: { Unsupported: 'unsupported' }, default: { getInstance: () => ({ getStatus: () => 'unsupported', ...mockPush }) },
}));
jest.mock('react-i18next', () => ({
  useTranslation: () => ({ t: k => k }),
  withTranslation: () => (C) => { const R = require('react'); return R.forwardRef((props, ref) => <C {...props} ref={ref} t={k => k} />); },
}));

const me: any = { userId: 'me', name: 'Me', email: 'me@example.com', isMod: true };
const otherDefault = { userId: 'other', name: 'Other', email: 'other@example.com' };
let other: any;
let container: HTMLDivElement, isAdmin: boolean, userUpdate: jest.Mock, userUpdateAdmin: jest.Mock, userLogout: jest.Mock;
const flush = async () => { await act(async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); }); };
const render = async (userId?: string) => {
  const state = { conf: { conf: { users: { onboarding: { notificationMethods: {} } }, content: { categories: [] } } }, users: { loggedIn: { user: me }, byId: {} }, credits: { myBalance: {} } };
  const server = {
    getProjectId: () => 'project',
    isModOrAdminLoggedIn: () => true,
    dispatch: async () => ({ userUpdate, userLogout }),
    dispatchAdmin: async () => ({ userUpdateAdmin, userGetAdmin: async () => other }),
  };
  act(() => {
    ReactDOM.render((
      <Provider store={{ getState: () => state, subscribe: () => () => { }, dispatch: () => { } } as any}>
        <ThemeProvider theme={createMuiTheme()}><SnackbarProvider><UserEdit server={server as any} userId={userId} /></SnackbarProvider></ThemeProvider>
      </Provider>
    ), container);
  });
  await flush();
};
const input = (id: string) => container.querySelector<HTMLInputElement>(`#${id}`);
const saveInput = async (id: string, value: string) => {
  act(() => { Simulate.change(input(id)!, { target: { value } } as any); });
  const button = input(id)!.closest('.MuiGrid-item')!.querySelector('button[aria-label="save"]')!;
  act(() => { Simulate.click(button); });
  await flush();
};
beforeEach(() => {
  isAdmin = false;
  other = otherDefault;
  delete me.browserPush;
  userLogout = jest.fn().mockResolvedValue(undefined);
  mockPush.isSubscribed = jest.fn().mockResolvedValue(false);
  mockPush.unsubscribe = jest.fn().mockResolvedValue(undefined);
  userUpdate = jest.fn().mockResolvedValue(me);
  userUpdateAdmin = jest.fn().mockResolvedValue(other);
  (ServerAdmin.get as jest.Mock).mockReturnValue({ isAdminLoggedIn: () => isAdmin });
  container = document.createElement('div'); document.body.appendChild(container);
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); });

test('own password is submitted in the form used to log in', async () => {
  await render('me'); await saveInput('password', 'secret');
  expect(userUpdate.mock.calls[0][0].userUpdate).toEqual({ password: saltHashPassword('secret') });
});
test('admin sets password in the form used to log in', async () => {
  isAdmin = true; await render('other'); await saveInput('password', 'secret');
  expect(userUpdateAdmin.mock.calls[0][0].userUpdateAdmin).toEqual({ password: saltHashPassword('secret') });
});
test('moderator cannot edit credentials or role of others', async () => {
  await render('other');
  expect(input('displayName')).not.toBeNull(); expect(input('email')).toBeNull(); expect(input('password')).toBeNull();
  expect(Array.from(container.querySelectorAll<HTMLInputElement>('input[type="checkbox"]')).filter(e => !e.disabled)).toHaveLength(0);
});
test('new email is saved again with the code when verification is required', async () => {
  await render('me'); await saveInput('email', 'new@example.com');
  expect(userUpdate.mock.calls[0][0].userUpdate).toEqual({ email: 'new@example.com', emailVerification: undefined });
  act(() => { Simulate.change(input('emailVerification')!, { target: { value: ' code ' } } as any); });
  userUpdate.mockResolvedValue({ ...me, email: 'new@example.com' });
  await saveInput('email', 'new@example.com');
  expect(userUpdate.mock.calls[1][0].userUpdate).toEqual({ email: 'new@example.com', emailVerification: 'code' });
  expect(input('emailVerification')).toBeNull();
});
test('moderator cannot delete another moderator', async () => {
  await render('other'); expect(container.textContent).toContain('delete-account');
  other = { ...otherDefault, isMod: true };
  ReactDOM.unmountComponentAtNode(container);
  await render('other'); expect(container.textContent).toContain('is-moderator'); expect(container.textContent).not.toContain('delete-account');
  isAdmin = true;
  ReactDOM.unmountComponentAtNode(container);
  await render('other'); expect(container.textContent).toContain('delete-account');
});
test('admin is told that the email of a future moderator is not verified', async () => {
  isAdmin = true;
  for (const [user, isShown] of [
    [otherDefault, true],
    [{ ...otherDefault, emailVerified: true }, false],
    [{ ...otherDefault, isExternal: true }, false],
    [{ ...otherDefault, isExternal: true, emailVerified: false }, true],
    [{ ...otherDefault, isMod: true }, false],
  ] as const) {
    other = user;
    await render('other');
    expect(container.textContent!.includes('Email is not verified')).toBe(isShown);
    expect(container.textContent!.includes('removes their password')).toBe(isShown && !(user as any).isExternal);
    ReactDOM.unmountComponentAtNode(container);
  }
});
const signOut = async () => {
  act(() => { Simulate.click(Array.from(container.querySelectorAll('button')).find(b => b.textContent === 'sign-out')!); });
  await flush();
};
test('signing out stops notifications in this browser', async () => {
  me.browserPush = true; mockPush.isSubscribed.mockResolvedValue(true);
  await render('me'); await signOut();
  expect(mockPush.unsubscribe).toHaveBeenCalledTimes(1);
  expect(userUpdate.mock.calls[0][0].userUpdate).toEqual({ browserPushToken: '' });
  expect(userLogout).toHaveBeenCalledTimes(1);
  expect(userUpdate.mock.invocationCallOrder[0]).toBeLessThan(userLogout.mock.invocationCallOrder[0]);
});
test('signing out keeps notifications of another browser', async () => {
  me.browserPush = true;
  await render('me'); await signOut();
  expect(userUpdate).not.toHaveBeenCalled(); expect(userLogout).toHaveBeenCalledTimes(1);
});
test('signing out works even if notifications cannot be stopped', async () => {
  me.browserPush = true; mockPush.isSubscribed.mockResolvedValue(true);
  mockPush.unsubscribe.mockRejectedValue(new Error('offline')); userUpdate.mockRejectedValue(new Error('offline'));
  await render('me'); await signOut();
  expect(userUpdate).toHaveBeenCalledTimes(1); expect(userLogout).toHaveBeenCalledTimes(1);
});
test('only admins are offered to create a user', async () => {
  await render(); expect(container.textContent).not.toContain('create-user');
  isAdmin = true;
  ReactDOM.unmountComponentAtNode(container);
  await render(); expect(container.textContent).toContain('create-user');
});
