// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from './admin';
import * as Client from './client';
import { getSearchKey, reducers, ReduxState, Server, Status } from './server';
import ServerAdmin from './serverAdmin';
import ServerMock from './serverMock';

const projectId = 'project';
const flush = () => new Promise(resolve => setTimeout(resolve, 0));

var state: ReduxState;
const apply = (type: string, request: any, payload?: any, meta?: any) => {
  state = reducers(state, { type, payload, meta: { request: { projectId, ...request }, ...meta } } as any);
};
const login = (userId: string) => apply(Client.userLoginActionStatus.Fulfilled, { userLogin: {} }, { userId, name: userId });
const search = (ideaSearch: any, ideaIds: string[], cursor?: string, nextCursor?: string, meta?: any) =>
  apply(Client.ideaSearchActionStatus.Fulfilled, { ideaSearch, cursor }, {
    results: ideaIds.map(ideaId => ({ ideaId, statusId: 'open', vote: {} })), cursor: nextCursor,
  }, meta);
const ids = (ideaSearch: any) => state.ideas.bySearch[getSearchKey(ideaSearch)]?.ideaIds;

beforeEach(() => { state = reducers(undefined, { type: 'init' } as any); });

describe('another viewer', () => {
  test('does not see what the previous one loaded', () => {
    login('a');
    search({}, ['private']);
    apply(Client.userLogoutActionStatus.Fulfilled, {});
    expect(state.ideas.byId).toEqual({});
    expect(state.ideas.bySearch).toEqual({});
    expect(state.users.loggedIn.user).toBeUndefined();

    login('a');
    search({}, ['private']);
    login('b');
    expect(state.ideas.byId).toEqual({});
    expect(state.users.loggedIn.user?.userId).toBe('b');
  });
  test('does not receive late responses for the previous one', () => {
    login('a');
    apply(Client.userLogoutActionStatus.Fulfilled, {});
    search({}, ['private'], undefined, undefined, { viewerUserId: 'a' });
    expect(ids({})).toBeUndefined();
    search({}, ['public'], undefined, undefined, { viewerUserId: undefined });
    expect(ids({})).toEqual(['public']);
  });
  test('same person and first sign in keep the content', () => {
    search({}, ['public']);
    login('a');
    expect(ids({})).toEqual(['public']);
    login('a');
    expect(ids({})).toEqual(['public']);
  });
});

test('binding again keeps the page and the signed in user', () => {
  const bind = { config: { config: { projectId }, version: '1' }, user: { userId: 'a' } };
  apply(Client.configAndUserBindSlugActionStatus.Fulfilled, {}, bind);
  apply(Client.configAndUserBindSlugActionStatus.Pending, {});
  expect(state.conf.status).toBe(Status.FULFILLED);
  expect(state.users.loggedIn.user?.userId).toBe('a');
  apply(Client.configAndUserBindSlugActionStatus.Rejected, {}, {});
  expect(state.conf.conf).toBeDefined();
  expect(state.users.loggedIn).toEqual({ status: Status.FULFILLED, user: { userId: 'a' } });
  [Client.userBindActionStatus, Client.userBindSlugActionStatus].forEach(bindStatus => {
    apply(bindStatus.Pending, {});
    apply(bindStatus.Rejected, {}, {});
    expect(state.users.loggedIn).toEqual({ status: Status.FULFILLED, user: { userId: 'a' } });
  });
  apply(Client.configAndUserBindSlugActionStatus.Fulfilled, {}, { ...bind, user: undefined });
  expect(state.users.loggedIn).toEqual({ status: Status.FULFILLED });
});

test('binding again keeps the login of a private project', () => {
  const onboardBefore = { visibility: Client.OnboardingVisibilityEnum.Private };
  apply(Client.configBindSlugActionStatus.Fulfilled, {}, { onboardBefore });
  apply(Client.configAndUserBindSlugActionStatus.Pending, {});
  expect(state.conf.onboardBefore).toEqual(onboardBefore);
  apply(Client.configAndUserBindSlugActionStatus.Rejected, {}, {});
  expect(state.conf.onboardBefore).toEqual(onboardBefore);
  expect(state.users.loggedIn).toEqual({ status: Status.REJECTED });
});

describe('post searches', () => {
  const open = { filterStatusIds: ['open'] };
  const notOpen = { filterStatusIds: ['open'], invertStatus: true };
  const closed = { filterStatusIds: ['closed'] };
  beforeEach(() => [{}, open, notOpen, closed].forEach(s => search(s, ['1', '2'])));

  test('new post reloads only searches that can include it', () => {
    apply(Client.ideaCreateActionStatus.Fulfilled, {}, { ideaId: '3', statusId: 'open', vote: {} });
    expect([{}, open, notOpen, closed].map(s => !!ids(s))).toEqual([false, false, true, true]);
  });
  test('merged post leaves and an unmerged post comes back', () => {
    const payload = { idea: { ideaId: '1', statusId: 'open' }, parentIdea: { ideaId: '2' } };
    apply(Admin.ideaMergeAdminActionStatus.Fulfilled, { ideaId: '1', parentIdeaId: '2' }, payload);
    expect(ids({})).toEqual(['2']);
    expect(ids(closed)).toEqual(['2']);
    apply(Admin.ideaUnMergeAdminActionStatus.Fulfilled, { ideaId: '1', parentIdeaId: '2' }, payload);
    expect(ids({})).toBeUndefined();
    expect(ids(closed)).toEqual(['2']);
  });
});

test('a page that arrives twice is added once', () => {
  search({}, ['1'], undefined, 'c1');
  search({}, ['2'], 'c1', 'c2');
  search({}, ['2'], 'c1', 'c2');
  expect(ids({})).toEqual(['1', '2']);
  expect(state.ideas.bySearch[getSearchKey({})].cursor).toBe('c2');
  search({}, ['1'], undefined, 'c1');
  expect(ids({})).toEqual(['1']);
});

test('user created by an admin appears and is not lost while being updated', () => {
  const userSearchAdmin = {};
  apply(Admin.userSearchAdminActionStatus.Fulfilled, { userSearchAdmin }, { results: [{ userId: 'a' }] });
  apply(Admin.userCreateAdminActionStatus.Fulfilled, {}, { userId: 'b', name: 'b' });
  expect(state.users.bySearch).toEqual({});
  expect(state.users.byId['b'].user?.name).toBe('b');
  apply(Admin.userUpdateAdminActionStatus.Pending, { userId: 'b', userUpdateAdmin: {} });
  expect(state.users.byId['b'].user?.name).toBe('b');
  apply(Admin.userUpdateAdminActionStatus.Rejected, { userId: 'b', userUpdateAdmin: {} }, {});
  expect(state.users.byId['b']).toMatchObject({ status: Status.REJECTED, user: { name: 'b' } });
});

test.each<[string, number | undefined]>([['me', 15], ['other', undefined]])('credits given to %s', (userId, expected) => {
  login('me');
  apply(Admin.userUpdateAdminActionStatus.Fulfilled, { userId, userUpdateAdmin: { transactionCreate: { amount: 5 } } },
    { userId, balance: 15 }, { viewerUserId: 'me' });
  expect(state.credits.myBalance.balance).toBe(expected);
});

describe('votes', () => {
  const ideaVoteUpdate = jest.spyOn(ServerMock.get(), 'ideaVoteUpdate');
  const createServer = () => {
    const server = new Server(projectId);
    server.getStore().dispatch({
      type: Client.ideaGetActionStatus.Fulfilled,
      meta: { request: { projectId, ideaId: '1' } },
      payload: {
        ideaId: '1', voteValue: 1, fundersCount: 3, funded: 30, expressions: { a: 2 },
        vote: { vote: Client.VoteOption.Upvote, expression: ['a'], fundAmount: 10 },
      },
    } as any);
    return server;
  };
  const vote = (server: Server, update: any) => server.dispatch()
    .then(d => d.ideaVoteUpdate({ projectId, ideaId: '1', ideaVoteUpdate: update }));

  test('are shown right away and undone if refused', async () => {
    let reject!: (err: any) => void;
    ideaVoteUpdate.mockImplementation(() => new Promise((_, rej) => { reject = rej; }));
    const server = createServer();
    const idea = () => server.getStore().getState().ideas.byId['1'].idea!;
    const votes = () => server.getStore().getState().votes;

    let call = vote(server, { fundDiff: 5, expressions: { action: 'set', expression: 'b' } });
    await flush();
    expect(idea()).toMatchObject({ fundersCount: 3, funded: 35, expressions: { a: 1, b: 1 } });
    reject({ status: 500 });
    await expect(call).rejects.toBeDefined();
    expect(idea()).toMatchObject({ fundersCount: 3, funded: 30, expressions: { a: 2 } });
    expect(votes().expressionByIdeaId['1']).toEqual(['a']);

    call = vote(server, { vote: Client.VoteOption.Downvote });
    await flush();
    expect(votes().votesByIdeaId['1']).toBe(Client.VoteOption.Downvote);
    reject({ status: 500 });
    await expect(call).rejects.toBeDefined();
    expect(votes().votesByIdeaId['1']).toBe(Client.VoteOption.Upvote);
    expect(idea().voteValue).toBe(1);
  });

  test('refused action checks who is signed in on this portal', async () => {
    const rebind = jest.spyOn(ServerAdmin.prototype, 'onForbidenAttemptRebind').mockImplementation(() => { });
    ideaVoteUpdate.mockImplementation(() => Promise.reject({ status: 403 }));
    const server = createServer();
    await expect(vote(server, { vote: Client.VoteOption.Downvote })).rejects.toBeDefined();
    expect(rebind).toHaveBeenCalledWith(server);
    rebind.mockRestore();
  });
});
