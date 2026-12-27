// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from './admin';
import ServerAdmin from './serverAdmin';

const convos = () => ServerAdmin.get().getStore().getState().llm.byProjectId;

test.each([
  Admin.accountLogoutAdminActionStatus.Fulfilled,
  Admin.accountDeleteAdminActionStatus.Fulfilled,
  Admin.accountLoginAsSuperAdminActionStatus.Fulfilled,
])('%s drops conversations of the previous account', type => {
  const store = ServerAdmin.get().getStore();
  store.dispatch({
    type: Admin.convoListAdminActionStatus.Fulfilled,
    meta: { action: Admin.Action.convoListAdmin, request: { projectId: 'project' } },
    payload: { results: [] },
  } as any);
  expect(convos()).toHaveProperty('project');
  store.dispatch({ type, payload: {} } as any);
  expect(convos()).toEqual({});
});

test('opening a project signs in to it only if it was left out', async () => {
  ServerAdmin.instance = undefined;
  const admin = ServerAdmin.get();
  const config = { config: { slug: 'slug' } };
  admin.getStore().dispatch({
    type: Admin.configGetAllAndUserBindAllAdminActionStatus.Fulfilled,
    meta: { request: {} },
    payload: { byProjectId: { signedIn: { config }, pending: { config, isSignInPending: true } } },
  } as any);
  const userBindSlug = jest.fn().mockRejectedValueOnce(new Error('expected')).mockResolvedValue({});
  const server = { dispatch: async () => ({ userBindSlug }) };
  admin.projects['signedIn'] = { server } as any;
  admin.projects['pending'] = { server } as any;

  await admin.signInIfPending('signedIn');
  await admin.signInIfPending('missing');
  expect(userBindSlug).not.toHaveBeenCalled();
  await admin.signInIfPending('pending');
  await admin.signInIfPending('pending');
  await admin.signInIfPending('pending');
  expect(userBindSlug).toHaveBeenCalledTimes(2);
  expect(userBindSlug).toHaveBeenLastCalledWith({ slug: 'slug', userBind: {} });
});

describe('account changes without an explicit sign out', () => {
  const admin = () => ServerAdmin.get();
  const dispatch = (type: string, payload: any) => admin().getStore().dispatch({ type, payload, meta: { request: { projectId: 'project', accountBindAdmin: {} } } } as any);
  const bind = (accountId?: string) => dispatch(Admin.accountBindAdminActionStatus.Fulfilled, { account: accountId && { accountId } });
  const login = (accountId: string) => dispatch(Admin.accountLoginAdminActionStatus.Fulfilled, { accountId });
  const isEmpty = () => {
    const { configs, llm } = admin().getStore().getState();
    return !configs.configs.status && !Object.keys(llm.byProjectId).length && !Object.keys(admin().projects).length;
  };
  let reload: jest.SpyInstance;

  beforeEach(() => {
    ServerAdmin.instance = undefined;
    reload = jest.spyOn(ServerAdmin.prototype, 'reloadForAccountChange').mockImplementation(() => { });
    bind('a');
    dispatch(Admin.configGetAllAndUserBindAllAdminActionStatus.Fulfilled, { byProjectId: { project: {} } });
    dispatch(Admin.convoListAdminActionStatus.Fulfilled, { results: [] });
    admin().projects['project'] = {} as any;
    expect(isEmpty()).toBe(false);
  });
  afterEach(() => reload.mockRestore());

  test('expired session followed by another account starts empty without interrupting the login', () => {
    bind();
    login('b');
    expect(isEmpty()).toBe(true);
    expect(admin().getStore().getState().account.account.account?.accountId).toBe('b');
    expect(reload).not.toHaveBeenCalled();
  });

  test('expired session followed by the same account keeps its data', () => {
    bind();
    login('a');
    expect(isEmpty()).toBe(false);
    expect(reload).not.toHaveBeenCalled();
  });

  test('another account signed in from another tab reloads open pages', () => {
    bind('b');
    expect(isEmpty()).toBe(true);
    expect(reload).toHaveBeenCalledTimes(1);
  });

  test('first bind and repeated binds do nothing', () => {
    bind('a');
    expect(isEmpty()).toBe(false);
    expect(reload).not.toHaveBeenCalled();
  });
});

test.each<[string, string, (project: any) => any]>([
  ['loaded', Admin.configGetAllAndUserBindAllAdminActionStatus.Fulfilled, (project: any) => ({ byProjectId: { project } })],
  ['created', Admin.projectCreateAdminActionStatus.Fulfilled, (project: any) => ({ projectId: 'project', ...project })],
])('store of a %s project has the notification key of the server', (_, type, payload) => {
  ServerAdmin.instance = undefined;
  ServerAdmin.get().getStore().dispatch({
    type, meta: { request: {} }, payload: payload({
      config: { config: { projectId: 'project', slug: 'slug' }, version: '1' }, user: { userId: 'me' }, browserPushPublicKey: 'key',
    }),
  } as any);
  expect(ServerAdmin.get().getOrCreateProject('project').server.getStore().getState().conf.browserPushPublicKey).toBe('key');
});

test('conversations are listed newest first', () => {
  ServerAdmin.instance = undefined;
  ServerAdmin.get().getStore().dispatch({
    type: Admin.convoListAdminActionStatus.Fulfilled,
    meta: { action: Admin.Action.convoListAdmin, request: { projectId: 'project' } },
    payload: { results: [
      { convoId: 'old', title: '', created: new Date(1) },
      { convoId: 'new', title: '', created: new Date(3) },
      { convoId: 'middle', title: '', created: new Date(2) },
    ] },
  } as any);
  expect(convos()['project'].convoList?.convos?.map(c => c.convoId)).toEqual(['new', 'middle', 'old']);
});

test('billing stays loaded when only account attributes change', () => {
  ServerAdmin.instance = undefined;
  const store = ServerAdmin.get().getStore();
  store.dispatch({ type: Admin.accountLoginAdminActionStatus.Fulfilled, payload: { accountId: 'a' } } as any);
  store.dispatch({ type: Admin.accountBillingAdminActionStatus.Fulfilled, payload: { plan: { basePlanId: 'plan' }, subscriptionStatus: 'Active' } } as any);
  store.dispatch({ type: Admin.accountAttrsUpdateAdminActionStatus.Fulfilled, payload: { accountId: 'a', attrs: { key: 'value' } } } as any);
  const { account, billing } = store.getState().account;
  expect(account.account?.attrs).toEqual({ key: 'value' });
  expect(billing.billing?.plan.basePlanId).toBe('plan');
});
