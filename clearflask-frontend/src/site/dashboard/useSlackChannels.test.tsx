// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import ServerAdmin from '../../api/serverAdmin';
import { useSlackChannels } from './useSlackChannels';
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));

const Channels = (props: { connectionCount: number; hasUnsavedChanges: boolean }) => {
  const { channels, loading } = useSlackChannels('project', props.connectionCount, props.hasUnsavedChanges);
  return <>{loading ? 'loading' : channels?.map(channel => channel.channelName).join()}</>;
};

test('channels are loaded when connected and published but not when edited', async () => {
  const slackGetChannelsAdmin = jest.fn(async () => ({ channels: [{ channelName: 'general' }] }));
  (ServerAdmin.get as jest.Mock).mockReturnValue({ dispatchAdmin: async () => ({ slackGetChannelsAdmin }) });
  const container = document.createElement('div');
  const render = async (connectionCount: number, hasUnsavedChanges: boolean) => {
    await act(async () => { ReactDOM.render(<Channels connectionCount={connectionCount} hasUnsavedChanges={hasUnsavedChanges} />, container); });
    expect(container.textContent).toBe('general');
    return slackGetChannelsAdmin.mock.calls.length;
  };

  expect(await render(0, false)).toBe(1);
  // Edited, then published
  expect(await render(0, true)).toBe(1);
  expect(await render(0, false)).toBe(2);
  // Connected again, then published
  expect(await render(1, true)).toBe(3);
  expect(await render(1, true)).toBe(3);
  expect(await render(1, false)).toBe(4);
  // Shown while there are unsaved changes
  ReactDOM.unmountComponentAtNode(container);
  expect(await render(1, true)).toBe(5);
  ReactDOM.unmountComponentAtNode(container);
});
