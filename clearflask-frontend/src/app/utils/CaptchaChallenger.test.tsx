// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act, Simulate } from 'react-dom/test-utils';
import { Server } from '../../api/server';
import CaptchaChallenger from './CaptchaChallenger';

let mockSolve: ((result: string | null) => void) | undefined;
let mockSitekey: string | undefined;
jest.mock('react-google-recaptcha', () => {
  const R = require('react');
  return {
    __esModule: true, default: R.forwardRef((props: any, ref: any) => {
      mockSolve = props.onChange;
      mockSitekey = props.sitekey;
      return null;
    }),
  };
});

let container: HTMLDivElement;
beforeEach(() => {
  container = document.createElement('div');
  document.body.appendChild(container);
  act(() => { ReactDOM.render(<CaptchaChallenger />, container); });
});
afterEach(() => {
  act(() => { ReactDOM.unmountComponentAtNode(container); });
  container.remove();
});

const challenged = (sitekey: string) => ({
  status: 429,
  headers: new Map([['x-cf-challenge', JSON.stringify({ version: 'RECAPTCHA_V2', challenge: sitekey })]]),
  json: async () => ({ userFacingMessage: 'Too many requests' }),
});
const request = async (sitekey: string) => {
  const response = challenged(sitekey);
  const retry = jest.fn(async headers => headers['x-cf-solution']);
  const outcome = jest.fn();
  await act(async () => {
    Server._dispatch({ meta: { retry } }, { dispatch: async () => { throw response; } } as any)
      .then(outcome, err => outcome(err === response ? 'rejected' : err));
  });
  return outcome;
};
const flush = () => act(async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); });
const cancel = async () => {
  act(() => { Simulate.click(Array.from(document.querySelectorAll('button')).find(b => b.textContent === 'Cancel')!); });
  await flush();
};
const solve = async (solution: string) => {
  act(() => { mockSolve!(solution); });
  await flush();
};

test('cancelling fails the request', async () => {
  const outcome = await request('a');
  expect(outcome).not.toHaveBeenCalled();
  await cancel();
  expect(outcome.mock.calls).toEqual([['rejected']]);
});

test('requests challenged at the same time are solved one after the other', async () => {
  const first = await request('a');
  const second = await request('b');
  expect(mockSitekey).toBe('a');
  await solve('1');
  expect(first.mock.calls).toEqual([[expect.stringContaining('"solution":"1"')]]);
  expect(second).not.toHaveBeenCalled();
  expect(mockSitekey).toBe('b');
  await solve('2');
  expect(second.mock.calls).toEqual([[expect.stringContaining('"solution":"2"')]]);
});

test('cancelling fails all waiting requests', async () => {
  const first = await request('a');
  const second = await request('b');
  await cancel();
  expect(first.mock.calls).toEqual([['rejected']]);
  expect(second.mock.calls).toEqual([['rejected']]);
  // The next one is shown again
  const third = await request('c');
  await solve('3');
  expect(third.mock.calls).toEqual([[expect.stringContaining('"solution":"3"')]]);
});
