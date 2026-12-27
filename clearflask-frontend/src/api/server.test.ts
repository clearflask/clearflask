// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { htmlDataCreate } from '../common/util/htmlData';
import * as Client from './client';
import { getSearchKey, Server, Status } from './server';
import ServerAdmin from './serverAdmin';

const search = { limit: 1 };
const searchKey = getSearchKey(search);
const setup = () => {
  const server = new Server('project');
  const dispatch = (type: string, request: any, payload?: any) => server.getStore().dispatch({ type, payload, meta: { request } } as any);
  const state = () => server.getStore().getState();
  dispatch(Client.ideaSearchActionStatus.Fulfilled, { ideaSearch: search }, { results: [{ ideaId: 'found', vote: {} }], cursor: 'cursor' });
  dispatch(Client.ideaGetActionStatus.Rejected, { ideaId: 'private' });
  return { server, dispatch, state };
};
const bindTypes = [Client.userBindActionStatus.Fulfilled, Client.userBindSlugActionStatus.Fulfilled, Client.configAndUserBindSlugActionStatus.Fulfilled];

test.each(bindTypes)('%s with a user makes own votes and posts not found be requested again', type => {
  const { dispatch, state } = setup();
  dispatch(Client.commentVoteGetOwnActionStatus.Fulfilled, { commentIds: ['comment'] }, { votesByCommentId: {} });
  expect(state().votes.statusByIdeaId['found']).toBe(Status.FULFILLED);
  dispatch(type, {}, { user: { userId: 'user' } });
  expect(state().votes.statusByIdeaId).toEqual({});
  expect(state().commentVotes.statusByCommentId).toEqual({});
  expect(state().ideas.byId).toEqual({ found: expect.anything() });
  expect(state().ideas.bySearch[searchKey].status).toBe(Status.FULFILLED);
});

test.each(bindTypes)('%s without a user changes nothing', type => {
  const { dispatch, state } = setup();
  const { ideas, votes } = state();
  dispatch(type, {}, {});
  expect(state().ideas).toBe(ideas);
  expect(state().votes).toBe(votes);
});

test('lists are outdated once a moderator signs in, but remain shown', () => {
  const { dispatch, state } = setup();
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'mod', isMod: true } });
  expect(state().ideas.bySearch[searchKey]).toEqual(expect.objectContaining({ status: undefined, cursor: undefined, ideaIds: ['found'] }));
});

test('user is kept while binding again and removed if it is no longer signed in', () => {
  const { dispatch, state } = setup();
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'user' } });
  dispatch(Client.userBindSlugActionStatus.Pending, {});
  expect(state().users.loggedIn).toEqual({ status: Status.PENDING, user: { userId: 'user' } });
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, {});
  expect(state().users.loggedIn).toEqual({ status: Status.FULFILLED });
});

test('moderator remains one while binding again', () => {
  const { server, dispatch } = setup();
  expect(server.isModOrAdminLoggedIn()).toBe(false);
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'mod', isMod: true } });
  for (const type of [Client.userBindSlugActionStatus.Pending, Client.userBindSlugActionStatus.Rejected, Client.userBindSlugActionStatus.Pending]) {
    dispatch(type, {});
    expect(server.isModOrAdminLoggedIn()).toBe(true);
  }
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'mod', isMod: false } });
  expect(server.isModOrAdminLoggedIn()).toBe(false);
});

test('refused moderator call only shows an error if there is no other call to use', async () => {
  const { server } = setup();
  const onError = jest.fn();
  const unsubscribe = Server._subscribeToErrors(onError);
  const rebind = jest.spyOn(ServerAdmin.get(), 'onForbidenAttemptRebind').mockImplementation(() => { });
  const trace = jest.spyOn(console, 'trace').mockImplementation(() => { });
  server.dispatcherAdmin.apiDelegate.getIdeaAdminApi = () => ({ ideaCreateAdmin: () => Promise.reject({ status: 403 }) }) as any; // eslint-disable-line prefer-promise-reject-errors
  const create = (userCall?: any) => server.dispatchAdminOrUser<any>((d, metaExtra) => d.ideaCreateAdmin({} as any, metaExtra), userCall);
  expect(await create(async () => 'created')).toBe('created');
  expect(onError).not.toHaveBeenCalled();
  expect(rebind).toHaveBeenCalledTimes(1);
  await expect(create()).rejects.toEqual({ status: 403 });
  expect(onError).toHaveBeenCalledTimes(1);
  expect(rebind).toHaveBeenCalledTimes(2);
  unsubscribe?.();
  rebind.mockRestore();
  trace.mockRestore();
});

test('a debounced call is repeated for another user', async () => {
  const { server, dispatch } = setup();
  const ideaGet = jest.fn().mockImplementation(async () => ({}));
  server.dispatcherClient.ideaGet = function ideaGetMock(request) { return ideaGet(request); } as any;
  const get = async () => (await server.dispatch({ debounce: true })).ideaGet({ projectId: 'project', ideaId: 'private' });
  await get();
  await get();
  expect(ideaGet).toHaveBeenCalledTimes(1);
  dispatch(Client.userBindSlugActionStatus.Fulfilled, {}, { user: { userId: 'user' } });
  await get();
  expect(ideaGet).toHaveBeenCalledTimes(2);
});

test('requests that failed in the server render are not carried over', () => {
  const { state } = setup();
  const el = document.createElement('div');
  el.innerHTML = htmlDataCreate('__SSR_STORE_INITIAL_STATE__', { serverStores: { rendered: state() } });
  document.body.appendChild(el);
  const rendered = new Server('rendered').getStore().getState();
  expect(rendered.ideas.byId).toEqual({ found: expect.objectContaining({ status: Status.FULFILLED }) });
  expect(rendered.ideas.bySearch[searchKey].ideaIds).toEqual(['found']);
  el.remove();
});

test('portal is bound again after a forbidden attempt', async () => {
  ServerAdmin.instance = undefined;
  const bind = jest.fn().mockResolvedValue({});
  const portal: any = {
    getStore: () => ({ getState: () => ({ conf: { conf: { slug: 'slug' } } }) }),
    dispatch: async () => ({ userBindSlug: bind }),
  };
  const unregister = ServerAdmin.get().registerPortalServer(portal);
  ServerAdmin.get().onForbidenAttemptRebind();
  for (let i = 0; i < 10; i++) await Promise.resolve();
  expect(bind).toHaveBeenCalledWith({ slug: 'slug', userBind: {} });
  unregister();
  expect(ServerAdmin.get().portalServers.size).toBe(0);
});
