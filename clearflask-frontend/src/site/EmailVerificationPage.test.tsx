// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { MemoryRouter } from 'react-router-dom';
import { useSelector } from 'react-redux';
import ServerAdmin from '../api/serverAdmin';
import EmailVerificationPage from './EmailVerificationPage';
jest.mock('react-redux', () => ({ useSelector: jest.fn() }));
jest.mock('../api/server', () => ({ Status: { PENDING: 'PENDING' } }));
jest.mock('../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
let container: HTMLDivElement, account: any, dispatcher: any, reload: jest.Mock;
const flush = async () => { await act(async () => { await Promise.resolve(); }); };
const button = (label: string) => Array.from(container.querySelectorAll('button')).find(b => b.textContent === label)!;
const render = async () => { act(() => { ReactDOM.render(<MemoryRouter initialEntries={[window.location.pathname + window.location.search + window.location.hash]}><EmailVerificationPage /></MemoryRouter>, container); }); await flush(); };
beforeEach(() => {
  jest.useFakeTimers(); window.history.replaceState({}, '', '/verify-email'); sessionStorage.clear();
  account = { accountId: 'owner', email: 'admin@example.com', emailVerified: false, emailVerificationRequired: true };
  dispatcher = { accountVerifyEmailAdmin: jest.fn().mockResolvedValue({}), accountResendVerificationAdmin: jest.fn().mockResolvedValue({}), accountBindAdmin: jest.fn(), accountLogoutAdmin: jest.fn().mockResolvedValue({}) };
  (useSelector as jest.Mock).mockImplementation(selector => selector({ account: { account: { account, status: 'FULFILLED' } } }));
  (ServerAdmin.get as jest.Mock).mockReturnValue({ dispatchAdmin: async () => dispatcher, reloadForAccountChange: reload = jest.fn() });
  container = document.createElement('div'); document.body.appendChild(container);
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); jest.useRealTimers(); });
test('mandatory signup offers resend and no continuation', async () => {
  await render(); expect(container.textContent).toContain('admin@example.com'); expect(container.textContent).not.toContain('Continue without verifying');
  act(() => { Simulate.click(button('Send verification email')); }); await flush();
  expect(dispatcher.accountResendVerificationAdmin).toHaveBeenCalledTimes(1); expect(container.textContent).toContain('A fresh verification email is on its way');
});
test.each(['off', 'optional'])('%s allows continuing without verification', async mode => {
  account.emailVerificationRequired = false; account.emailVerificationMode = mode; await render();
  expect(container.querySelector('a[href="/dashboard"]')!.textContent).toContain('Continue without verifying');
});
test('pending invitations still require proof in optional mode', async () => {
  account.emailVerificationRequired = false; account.pendingInvitationId = 'invite'; await render(); expect(container.textContent).not.toContain('Continue without verifying');
});
test('link GET never consumes token; explicit confirmation submits once', async () => {
  window.history.replaceState({}, '', '/verify-email#token=owner%3Asecret'); await render(); expect(dispatcher.accountVerifyEmailAdmin).not.toHaveBeenCalled();
  act(() => { Simulate.click(button('Verify email address')); Simulate.click(button('Verify email address')); }); await flush();
  expect(dispatcher.accountVerifyEmailAdmin).toHaveBeenCalledTimes(1);
  expect(dispatcher.accountVerifyEmailAdmin).toHaveBeenCalledWith({ accountVerifyEmailAdmin: { token: 'owner:secret' } });
  expect(sessionStorage.getItem('clearflask-admin-email-verification')).toBeNull();
});
test('wrong account cannot consume token', async () => {
  window.history.replaceState({}, '', '/verify-email#token=other%3Asecret'); await render();
  expect(container.textContent).toContain('This link belongs to another account'); expect(button('Verify email address')).toBeUndefined(); expect(dispatcher.accountVerifyEmailAdmin).not.toHaveBeenCalled();
});
test('link of another account does not claim the signed-in verified account was meant', async () => {
  account.emailVerified = true; window.history.replaceState({}, '', '/verify-email#token=other%3Asecret'); await render();
  expect(container.textContent).toContain('This link is for another account'); expect(container.textContent).toContain('admin@example.com');
  expect(container.textContent).not.toContain('Email verified');
  act(() => { Simulate.click(button('Sign out and continue')); }); await flush();
  expect(dispatcher.accountLogoutAdmin).toHaveBeenCalledTimes(1);
  expect(sessionStorage.getItem('clearflask-admin-email-verification')).toBe('other:secret');
});
test('expired link keeps error and resend available', async () => {
  window.history.replaceState({}, '', '/verify-email#token=owner%3Aexpired'); dispatcher.accountVerifyEmailAdmin.mockRejectedValue(new Error('400'));
  await render(); act(() => { Simulate.click(button('Verify email address')); }); await flush();
  expect(container.textContent).toContain('This link is invalid or expired'); expect(button('Send verification email').disabled).toBe(false);
});
test('persisted cooldown disables resend and expires', async () => {
  account.emailVerificationResendAfter = Math.floor(Date.now() / 1000) + 10; await render(); expect(button('Resend available in 10s').disabled).toBe(true);
  account.emailVerificationResendAfter = 0; act(() => { jest.advanceTimersByTime(11000); }); expect(button('Send verification email').disabled).toBe(false);
});
test('mail failure permits retry and prevents concurrent sends', async () => {
  let rejectSend: any; dispatcher.accountResendVerificationAdmin.mockImplementation(() => new Promise((resolve, reject) => { rejectSend = reject; }));
  await render(); act(() => { Simulate.click(button('Send verification email')); Simulate.click(button('Send verification email')); }); await flush();
  expect(dispatcher.accountResendVerificationAdmin).toHaveBeenCalledTimes(1); await act(async () => { rejectSend(new Error('503')); });
  expect(container.textContent).toContain('We could not send the email'); expect(button('Send verification email').disabled).toBe(false);
});
test('verified account continues to saved invitation', async () => {
  account.emailVerified = true; account.pendingInvitationId = 'saved-invite'; await render(); expect(container.textContent).toContain('Email verified'); expect(container.querySelector('a[href="/invitation/saved-invite"]')).not.toBeNull();
});
test('signed-out visitor must sign in', async () => {
  account = undefined; await render(); expect(container.textContent).toContain('Sign in to continue'); expect(dispatcher.accountVerifyEmailAdmin).not.toHaveBeenCalled();
});

test('existing admin returns to invitation after verification', async () => {
  window.history.replaceState({}, '', '/verify-email?invitation=legacy-invite');
  account.emailVerificationRequired = false;
  await render(); expect(container.textContent).not.toContain('Continue without verifying');
  account.emailVerified = true; await render(); expect(container.querySelector('a[href="/invitation/legacy-invite"]')).not.toBeNull();
});

test('sign out reloads the page once the session ended', async () => {
  let finish: any; dispatcher.accountLogoutAdmin.mockImplementation(() => new Promise(resolve => { finish = resolve; }));
  await render(); act(() => { Simulate.click(button('Sign out')); }); await flush();
  expect(dispatcher.accountLogoutAdmin).toHaveBeenCalledTimes(1); expect(reload).not.toHaveBeenCalled();
  await act(async () => { finish({}); }); expect(reload).toHaveBeenCalledTimes(1);
});
