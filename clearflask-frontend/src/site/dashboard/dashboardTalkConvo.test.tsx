// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import * as Admin from '../../api/admin';
import ServerAdmin from '../../api/serverAdmin';
import { DashboardTalkConvo } from './dashboardTalkConvo';
jest.mock('../../common/UserWithAvatarDisplay', () => () => null);
jest.mock('../../app/utils/TimeAgoI18n', () => () => null);
jest.mock('../../app/utils/MarkdownElement', () => (props: { text: string }) => <>{props.text}</>);

test('details are loaded each time a conversation is selected and partial answers are not carried over', async () => {
  const store = ServerAdmin.get().getStore();
  const eventSources: any[] = [];
  const convoDetailsAdmin = jest.fn(async (request: Admin.ConvoDetailsAdminRequest) => store.dispatch({
    type: Admin.convoDetailsAdminActionStatus.Fulfilled,
    meta: { action: Admin.Action.convoDetailsAdmin, request },
    payload: { results: [], pendingMessageId: `pending-${request.convoId}` },
  } as any));
  const messageStreamGetAdmin = jest.fn(() => {
    const listeners: { [type: string]: (e: any) => void } = {};
    const eventSource = { listeners, close: jest.fn(), addEventListener: (type: string, listener: (e: any) => void) => { listeners[type] = listener; } };
    eventSources.push(eventSource);
    return eventSource;
  });
  const server: any = { getProjectId: () => 'project', dispatchAdmin: async () => ({ convoDetailsAdmin, messageStreamGetAdmin }) };
  const container = document.createElement('div');
  const select = (convoId: string) => act(async () => {
    ReactDOM.render(<Provider store={store}><DashboardTalkConvo server={server} convoId={convoId} /></Provider>, container);
  });

  await select('a');
  expect(messageStreamGetAdmin).toHaveBeenLastCalledWith({ projectId: 'project', convoId: 'a', messageId: 'pending-a' });
  act(() => eventSources[0].listeners.token({ data: 'partial' }));
  expect(container.textContent).toBe('partial');

  await select('b');
  expect(messageStreamGetAdmin).toHaveBeenLastCalledWith({ projectId: 'project', convoId: 'b', messageId: 'pending-b' });
  expect(container.textContent).toBe('...');

  await select('a');
  expect(convoDetailsAdmin).toHaveBeenCalledTimes(3);
  act(() => eventSources[2].listeners.token({ data: 'failed' }));
  act(() => eventSources[2].onerror({}));
  expect(container.textContent).toContain('Failed to retrieve message');
  await act(async () => {
    store.dispatch({
      type: Admin.messageCreateAdminActionStatus.Fulfilled,
      meta: { action: Admin.Action.messageCreateAdmin, request: { projectId: 'project', convoId: 'a' } },
      payload: { convoId: 'a', message: { messageId: 'q', created: new Date(), content: 'question', authorType: Admin.ConvoMessageAuthorTypeEnum.ALERT }, responseMessageId: 'next' },
    } as any);
  });
  expect(container.textContent).not.toContain('failed');
  expect(container.textContent).toMatch(/\.\.\.$/);
  ReactDOM.unmountComponentAtNode(container);
});
