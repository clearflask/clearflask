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

describe('conversation details', () => {
  const message = (messageId: string, created: number) => ({ messageId, created: new Date(created), content: messageId, authorType: Admin.ConvoMessageAuthorTypeEnum.USER });
  const dispatch = (action: any) => ServerAdmin.get().getStore().dispatch({ meta: { request: { projectId: 'project', convoId: 'convo' } }, ...action });
  const loaded = (payload: any) => dispatch({ type: Admin.convoDetailsAdminActionStatus.Fulfilled, payload });
  const details = () => {
    const { messages, upcomingMessageId } = convos()['project']!.convoDetailsByConvoId!['convo'];
    return [messages?.map(m => m.messageId), upcomingMessageId];
  };
  beforeEach(() => { ServerAdmin.instance = undefined; });

  test('answer that is still pending is picked up until it is stored', () => {
    loaded({ results: [message('question', 1)], pendingMessageId: 'answer' });
    expect(details()).toEqual([['question'], 'answer']);
    loaded({ results: [message('question', 1), message('answer', 2)] });
    expect(details()).toEqual([['question', 'answer'], undefined]);
    dispatch({ type: 'llmSetMessage', payload: { projectId: 'project', convoId: 'convo', message: message('answer', 2) } });
    expect(details()).toEqual([['question', 'answer'], undefined]);
  });

  test('question asked while loading is kept', () => {
    dispatch({ type: Admin.messageCreateAdminActionStatus.Fulfilled, payload: { convoId: 'convo', message: message('new', 3), responseMessageId: 'answer' } });
    loaded({ results: [message('old', 1)] });
    expect(details()).toEqual([['old', 'new'], 'answer']);
  });
});
