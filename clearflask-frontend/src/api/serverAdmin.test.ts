// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from './admin';
import * as Client from './client';
import { Server, Status } from './server';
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

describe('unsaved changes', () => {
  const config = (name: string, slug: string) => ({ projectId: 'project', name, slug } as any);
  const createProject = () => {
    ServerAdmin.instance = undefined;
    ServerAdmin.get().getStore().dispatch({
      type: Admin.configGetAllAndUserBindAllAdminActionStatus.Fulfilled,
      payload: { byProjectId: { project: { config: { version: 'v1', config: config('name', 'slug') }, user: { userId: 'me' } } } },
    } as any);
    return ServerAdmin.get().getOrCreateProject('project');
  };

  test('changes made while publishing are kept', () => {
    const project = createProject();
    project.editor.setConfig(config('published', 'slug'));
    const published = config('published', 'slug');
    project.editor.setConfig(config('edited', 'slug'));
    project.resetUnsavedChanges({ version: 'v2', config: config('published', 'normalized') }, published);
    expect(project.configVersion).toBe('v2');
    expect(project.editor.getConfig()).toEqual(config('edited', 'normalized'));
    expect(project.hasUnsavedChanges()).toBe(true);
  });
  test('publishing without further changes leaves nothing unsaved', () => {
    const project = createProject();
    project.editor.setConfig(config('published', 'slug'));
    project.resetUnsavedChanges({ version: 'v2', config: config('published', 'normalized') }, config('published', 'slug'));
    expect(project.editor.getConfig()).toEqual(config('published', 'normalized'));
    expect(project.hasUnsavedChanges()).toBe(false);
  });
  test('fetching a config updates the stored version', () => {
    createProject();
    ServerAdmin.get().getStore().dispatch({ type: Admin.configGetAdminActionStatus.Fulfilled, payload: { version: 'v3', config: config('other', 'slug') } } as any);
    expect(ServerAdmin.get().getStore().getState().configs.configs.byProjectId?.project.config.version).toBe('v3');
  });
});

test.each([
  Client.configAndUserBindSlugActionStatus.Pending,
  Client.configAndUserBindSlugActionStatus.Rejected,
])('%s of a refresh keeps the loaded portal config', type => {
  const store = new Server('project', undefined, {} as any).getStore();
  const dispatch = (type: string, payload?: any) => store.dispatch({ type, payload, meta: { request: {} } } as any);
  dispatch(Client.configAndUserBindSlugActionStatus.Pending);
  expect(store.getState().conf.status).toBe(Status.PENDING);
  dispatch(Client.configAndUserBindSlugActionStatus.Fulfilled, { projectId: 'project', config: { version: 'v1', config: { name: 'name' } } });
  dispatch(type, {});
  expect(store.getState().conf).toMatchObject({ status: Status.FULFILLED, conf: { name: 'name' } });
});
