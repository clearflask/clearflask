// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { MemoryRouter } from 'react-router';
import * as Client from '../../api/client';
import { Server } from '../../api/server';
import Comment from './Comment';
import CommentList from './CommentList';
import { Direction } from './Panel';
import PanelPost from './PanelPost';
import Post from './Post';
jest.mock('notistack', () => ({ withSnackbar: (component: any) => component }));
jest.mock('./CommentReply', () => () => null);

let container: HTMLDivElement;
beforeEach(() => { container = document.createElement('div'); document.body.appendChild(container); });
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); container.remove(); });

test('own votes are requested once the user is signed in', async () => {
  const server = new Server('project');
  const idea = { ideaId: 'post', title: 'Title', authorUserId: 'user', categoryId: 'category', created: new Date(), vote: {} } as any;
  const calls: any[] = [];
  const own = (name: string) => jest.fn().mockImplementation(async request => { calls.push([name, request.ideaIds || request.commentIds]); return {}; });
  server.dispatcherClient.ideaVoteGetOwn = own('post') as any;
  server.dispatcherClient.commentVoteGetOwn = own('comment') as any;
  const dispatch = (type: string, request: any, payload?: any) => server.getStore().dispatch({ type, payload, meta: { request } } as any);
  dispatch(Client.ideaSearchActionStatus.Fulfilled, { ideaSearch: {} }, { results: [idea] });
  dispatch(Client.ideaCommentSearchActionStatus.Fulfilled, { ideaId: 'post', ideaCommentSearch: {} }, { results: [{ commentId: 'comment', ideaId: 'post', vote: undefined, created: new Date() }] });

  await act(async () => {
    ReactDOM.render((
      <Provider store={server.getStore()}>
        <MemoryRouter>
          <PanelPost server={server} direction={Direction.Vertical} panel={{ search: {} } as any} renderPost={() => null} />
          <Post server={server} idea={idea} variant='page' />
          <CommentList server={server} ideaId='post' expectedCommentCount={1} logIn={async () => { }} />
        </MemoryRouter>
      </Provider>
    ), container);
  });
  expect(calls).toEqual([]);

  await act(async () => { dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'user' } }); });
  expect(calls).toEqual(expect.arrayContaining([['post', ['post']], ['comment', ['comment']]]));
  expect(calls.filter(([name]) => name === 'post').length).toBe(2);
});

test('uploaded profile pictures are shown', async () => {
  const server = new Server('project');
  const idea = {
    ideaId: 'post', title: 'Title', authorUserId: 'user', authorName: 'User', authorPicUrl: 'https://example.com/author.png', created: new Date(), vote: {},
    response: '<div>response</div>', responseAuthorUserId: 'mod', responseAuthorName: 'Mod', responseAuthorPicUrl: 'https://example.com/mod.png',
  } as any;
  const comment = { commentId: 'comment', ideaId: 'post', authorUserId: 'user2', authorName: 'Commenter', authorPicUrl: 'https://example.com/commenter.png', content: '<div>text</div>', created: new Date() } as any;
  await act(async () => {
    ReactDOM.render((
      <Provider store={server.getStore()}>
        <MemoryRouter>
          <Post server={server} idea={idea} variant='page' />
          <Comment server={server} comment={comment} logIn={async () => { }} />
        </MemoryRouter>
      </Provider>
    ), container);
  });
  const images = Array.from(container.querySelectorAll('img')).map(img => img.src);
  expect(images).toEqual(expect.arrayContaining([idea.authorPicUrl, idea.responseAuthorPicUrl, comment.authorPicUrl]));
});
