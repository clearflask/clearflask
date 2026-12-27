// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { createMuiTheme, ThemeProvider } from '@material-ui/core/styles';
import React from 'react';
import { render, unmountComponentAtNode } from 'react-dom';
import { Provider } from 'react-redux';
import { act } from 'react-dom/test-utils';
import * as Client from '../../api/client';
import { Server } from '../../api/server';
import ServerMock from '../../api/serverMock';
import PanelComment, { Direction } from './PanelComment';

jest.mock('./Comment', () => ({ __esModule: true, default: props => <span>{props.comment.content}</span> }));
jest.mock('./LogIn', () => ({ __esModule: true, default: () => null }));

const flush = () => act(async () => { await new Promise(resolve => setTimeout(resolve, 0)); });

test('comments are loaded again after signing out', async () => {
  const commentSearch = jest.spyOn(ServerMock.get(), 'commentSearch').mockResolvedValue({
    results: [{ commentId: 'c', ideaId: 'post', content: 'text' } as any],
  });
  const server = new Server('project');
  const dispatch = (type: string, payload?: any) => act(() => {
    server.getStore().dispatch({ type, payload, meta: { request: { projectId: 'project' } } } as any);
  });
  dispatch(Client.userLoginActionStatus.Fulfilled, { userId: 'a', name: 'a' });

  const container = document.createElement('div');
  act(() => {
    render((
      <Provider store={server.getStore()}>
        <ThemeProvider theme={createMuiTheme()}>
          <PanelComment server={server} direction={Direction.Vertical} hideIfEmpty search={{ filterAuthorId: 'a' }} />
        </ThemeProvider>
      </Provider>
    ), container);
  });
  await flush();
  expect(container.textContent).toContain('text');
  expect(commentSearch).toHaveBeenCalledTimes(1);

  dispatch(Client.userLogoutActionStatus.Fulfilled);
  await flush();
  expect(commentSearch).toHaveBeenCalledTimes(2);
  expect(container.textContent).toContain('text');
  unmountComponentAtNode(container);
});
