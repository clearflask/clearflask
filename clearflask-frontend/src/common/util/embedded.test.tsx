// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { MemoryRouter } from 'react-router-dom';
import windowIso from '../windowIso';
import { preserveEmbed } from './historyUtil';
import { IframeBroadcastPathname } from './iframeUrlSync';
import { OAuthFlow } from './oauthUtil';

const win = window as any;
const postMessage = jest.fn();
const setFramed = (isFramed: boolean) =>
  jest.spyOn(windowIso as any, 'self', 'get').mockReturnValue(isFramed ? {} : window.top);

beforeEach(() => {
  postMessage.mockClear();
  jest.spyOn(window, 'postMessage').mockImplementation(postMessage);
});
afterEach(() => { jest.restoreAllMocks(); window.history.replaceState(null, '', '/'); });

test.each([
  ['/embed', '/post/x', '/embed/post/x'],
  ['/embed/feedback', '/post/x', '/embed/post/x'],
  ['/embed/feedback', '/embed/post/x', '/embed/post/x'],
  ['/embed/feedback', '/embed-sdk', '/embed/embed-sdk'],
  ['/embedded-devices', '/post/x', '/post/x'],
  ['/embed-sdk', '/post/x', '/post/x'],
])('on %s a link to %s goes to %s', (current, path, expected) => {
  window.history.replaceState(null, '', current);
  expect(preserveEmbed(path)).toBe(expected);
});

describe('path of an embedded portal', () => {
  const render = () => {
    const container = document.createElement('div');
    ReactDOM.render(<MemoryRouter initialEntries={['/post/x']}><IframeBroadcastPathname /></MemoryRouter>, container);
    ReactDOM.unmountComponentAtNode(container);
  };
  test('is sent only to our own site', () => {
    setFramed(true);
    render();
    expect(postMessage).toHaveBeenCalledTimes(1);
    expect(postMessage).toHaveBeenCalledWith(expect.objectContaining({ pathname: '/post/x' }), `http://${windowIso.parentDomain}`);
  });
  test('is not sent if it is not embedded', () => {
    setFramed(false);
    render();
    expect(postMessage).not.toHaveBeenCalled();
  });
});

describe('OAuth of an embedded portal', () => {
  const flow = new OAuthFlow({ accountType: 'user', redirectPath: '/oauth' });
  const provider = { oauthId: 'my id', clientId: 'c', authorizeUrl: 'https://example.com/authorize' };

  test('continues in a popup of the portal', () => {
    const open = jest.spyOn(window, 'open').mockImplementation(() => null);
    expect(flow.openFromFrame({ ...provider, authorizeUrl: 'ftp://example.com' })).toBe(false);
    expect(flow.openFromFrame(provider)).toBe(true);
    expect(open.mock.calls).toEqual([['http://localhost/oauth?oauthStart=my%20id']]);
  });

  test('popup reports back only to the portal', () => {
    win.opener = { postMessage: jest.fn() };
    try {
      flow.broadcastSuccess();
      expect(win.opener.postMessage).toHaveBeenCalledWith({ type: 'login-success', accountType: 'user' }, 'http://localhost');
    } finally {
      win.opener = null;
    }
  });

  test('success is accepted only from the portal', () => {
    setFramed(true);
    const onSuccess = jest.fn();
    const receive = (origin: string, data: any) => window.dispatchEvent(new MessageEvent('message', { origin, data }));
    const unsubscribe = flow.listenForSuccess(onSuccess);
    receive('https://evil.example.com', { type: 'login-success', accountType: 'user' });
    receive('http://localhost', { type: 'login-success', accountType: 'admin' });
    receive('http://localhost', 'other');
    expect(onSuccess).not.toHaveBeenCalled();
    receive('http://localhost', { type: 'login-success', accountType: 'user' });
    receive('http://localhost', { type: 'login-success', accountType: 'user' });
    expect(onSuccess).toHaveBeenCalledTimes(1);
    unsubscribe();
  });

  test('is checked when the user returns only while it is awaited', () => {
    setFramed(true);
    const onSuccess = jest.fn();
    var isAwaiting = true;
    const unsubscribe = flow.listenForSuccess(onSuccess, () => isAwaiting);
    const comeBack = () => document.dispatchEvent(new Event('visibilitychange'));
    comeBack();
    expect(onSuccess).toHaveBeenCalledTimes(1);
    isAwaiting = false;
    comeBack();
    expect(onSuccess).toHaveBeenCalledTimes(1);
    isAwaiting = true;
    unsubscribe();
    comeBack();
    expect(onSuccess).toHaveBeenCalledTimes(1);
  });

  test('blocked storage does not break signing in', () => {
    jest.spyOn(console, 'log').mockImplementation(() => { });
    const blocked = () => { throw new Error('SecurityError'); };
    jest.spyOn(Storage.prototype, 'getItem').mockImplementation(blocked);
    jest.spyOn(Storage.prototype, 'setItem').mockImplementation(blocked);
    expect(() => flow.broadcastSuccess()).not.toThrow();
    const state = flow.setState(provider);
    window.history.replaceState(null, '', `/oauth?code=x&state=${state}`);
    expect(flow.checkResult()).toBeUndefined();
  });
});
