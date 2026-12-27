// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import ServerAdmin from '../../api/serverAdmin';
import { SettingsPage } from './SettingsPage';
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('./ProjectSettings', () => ({ ProjectSettingsBase: ({ children }) => <div>{children}</div>, Section: ({ content }) => <div>{content}</div> }));
jest.mock('../../common/UpdatableField', () => () => <div />);
let container: HTMLDivElement, account: any, send: any;
const flush = async () => { await act(async () => { await Promise.resolve(); }); };
const render = () => act(() => { ReactDOM.render(<SettingsPage {...({ account, classes: {}, theme: { palette: { error: {} } }, history: {} } as any)} />, container); });
beforeEach(() => {
  jest.useFakeTimers(); account = { email: 'admin@example.com', name: 'Admin', emailVerified: false }; send = jest.fn().mockResolvedValue({});
  (ServerAdmin.get as jest.Mock).mockReturnValue({ dispatchAdmin: async () => ({ accountResendVerificationAdmin: send }) });
  container = document.createElement('div'); document.body.appendChild(container);
});
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); jest.useRealTimers(); });
const sendButton = () => Array.from(container.querySelectorAll('button')).find(b => /verification email|Sending|resending/.test(b.textContent || ''))!;
test('unverified settings show status and send confirmation', async () => {
  render(); expect(container.textContent).toContain('Not verified'); act(() => { Simulate.click(sendButton()); }); await flush();
  expect(send).toHaveBeenCalledTimes(1); expect(container.querySelector('[role="status"]')!.textContent).toContain('Verification email sent');
});
test('verified settings show status without send control', () => {
  account.emailVerified = true; render(); expect(container.textContent).toContain('Email verified'); expect(sendButton()).toBeUndefined();
});
test('resend cooldown is respected and delivery errors permit retry', async () => {
  account.emailVerificationResendAfter = Math.floor(Date.now() / 1000) + 60; render(); expect(sendButton().disabled).toBe(true);
  account.emailVerificationResendAfter = 0; act(() => { jest.advanceTimersByTime(1000); });
  send.mockRejectedValue(new Error('Unavailable')); act(() => { Simulate.click(sendButton()); Simulate.click(sendButton()); }); await flush();
  expect(send).toHaveBeenCalledTimes(1); expect(container.querySelector('[role="alert"]')!.textContent).toContain('We could not send'); expect(sendButton().disabled).toBe(false);
});
test('linked sign-in is shown and can be unlinked', async () => {
  const update = jest.fn().mockResolvedValue({});
  (ServerAdmin.get as jest.Mock).mockReturnValue({ dispatchAdmin: async () => ({ accountUpdateAdmin: update }) });
  const unlinkButton = () => Array.from(container.querySelectorAll('button')).find(b => b.textContent === 'Unlink');
  render(); expect(unlinkButton()).toBeUndefined();
  account = { ...account, oauthLinked: true }; render(); act(() => { Simulate.click(unlinkButton()!); }); await flush();
  expect(update).toHaveBeenCalledWith({ accountUpdateAdmin: { unlinkOauth: true } });
});
