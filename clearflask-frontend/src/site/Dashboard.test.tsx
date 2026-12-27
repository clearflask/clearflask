// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import * as Admin from '../api/admin';
import { getSearchKey } from '../api/server';
import ServerAdmin from '../api/serverAdmin';
import ErrorPage from '../app/ErrorPage';
import LoadingPage from '../app/LoadingPage';
import windowIso from '../common/windowIso';
import { Dashboard } from './Dashboard';
jest.mock('../ApiDocs', () => () => null);

/** Finds an element in the output of a render, including what is only passed as a prop */
const find = (node: any, matches: (element: any) => boolean): any => {
  if (!node || typeof node !== 'object') return undefined;
  if (Array.isArray(node)) {
    for (const child of node) { const found = find(child, matches); if (found) return found; }
    return undefined;
  }
  if (!React.isValidElement(node)) return undefined;
  if (matches(node)) return node;
  const children = (node.props as any).children;
  return find(typeof children === 'function' ? children(jest.fn(), false, {}) : children, matches);
};
const text = (label: string) => (element: any) => element.props.children === label && !!element.props.onClick;

let dashboard: any, dispatcher: any, project: any;
const classes = new Proxy({}, { get: () => '' });
const createDashboard = (props: any) => {
  const theme = { palette: { error: { main: 'red' } } };
  dashboard = new Dashboard({ classes, theme, t: k => k, account: { name: 'Me' }, match: { params: {} }, location: {}, ...props } as any);
  dashboard.setState = state => { dashboard.state = { ...dashboard.state, ...state }; };
  return dashboard;
};
beforeEach(() => {
  jest.spyOn(Dashboard, 'getStripePromise').mockReturnValue(undefined as any);
  dispatcher = {};
  const conf = { slug: 'project', name: 'edited' };
  project = {
    projectId: 'project',
    configVersion: 'v1',
    editor: { getConfig: () => ({ name: 'edited' }), getProperty: () => ({}), subscribe: () => () => { } },
    subscribeToUnsavedChanges: () => () => { },
    server: { getProjectId: () => 'project', getStore: () => ({ getState: () => ({ conf: { conf } }) }) },
    hasUnsavedChanges: () => true,
    resetUnsavedChanges: jest.fn(),
  };
  jest.spyOn(ServerAdmin, 'get').mockReturnValue({
    signInIfPending: () => { },
    dispatchAdmin: async () => dispatcher,
    getStore: () => ({ getState: () => ({ account: { account: {} }, configs: { configs: { byProjectId: { project: { config: { version: 'v1', config: { name: 'old' } } } } } } }) }),
    getOrCreateProject: () => project,
  } as any);
});
afterEach(() => jest.restoreAllMocks());

describe('loading', () => {
  const loaded = { match: { params: { path: 'billing-redirect' } }, bindByProjectId: {}, accountStatus: 'FULFILLED' };
  const type = (props: any) => createDashboard(props).render().type;

  test.each(['PENDING', 'REJECTED', 'FULFILLED'])('page stays when a refresh is %s', configsStatus => {
    expect([LoadingPage, ErrorPage]).not.toContain(type({ ...loaded, configsStatus }));
  });
  test('first load shows progress and a failure can be tried again', () => {
    expect(type({ accountStatus: 'FULFILLED', configsStatus: 'PENDING' })).toBe(LoadingPage);
    expect(type({ accountStatus: 'FULFILLED', configsStatus: 'REJECTED' })).toBe(ErrorPage);
    const page = createDashboard({ account: undefined, accountStatus: 'REJECTED' }).render();
    expect(page.type).toBe(ErrorPage);
    dashboard.bind = jest.fn();
    find(page.props.msg, text('Try again')).props.onClick();
    expect(dashboard.bind).toHaveBeenCalledTimes(1);
  });
});

test.each<any>([
  ['feedbackPostSearch', 'renderFeedback', { feedback: { categoryAndIndex: { category: { categoryId: 'category', workflow: { entryStatus: 'new', statuses: [] } } } } }, { sortBy: 'New', filterStatusIds: ['new'] }],
  ['changelogPostSearch', 'renderChangelog', { changelog: { categoryAndIndex: { category: { categoryId: 'category', workflow: { statuses: [] } } } } }, { sortBy: 'New' }],
])('%s keeps its defaults after searching', async (stateKey: string, method: string, state: any, defaults: any) => {
  createDashboard({});
  dashboard.state = state;
  const context = { activeProject: project, sections: [] as any[], isSelfhostServiceOnly: false };
  await dashboard[method](context);
  const list = context.sections.find(section => section.name === 'list' || section.name === 'main');
  const layoutState = { isShown: () => 'show' };
  const content = [list.barTop, list.content].map(part => typeof part === 'function' ? part(layoutState) : part);
  // The search box keeps using the handler of the first render
  const { onSearchChanged } = find(content, element => !!element.props.onSearchChanged && 'searchText' in element.props).props;
  onSearchChanged('text');
  onSearchChanged(undefined);
  expect(dashboard.state[stateKey]).toMatchObject(defaults);
  dashboard.state[stateKey] = { sortBy: 'Trending' };
  onSearchChanged('text');
  expect(dashboard.state[stateKey]).toEqual({ sortBy: 'Trending', searchText: 'text' });
});

test('roadmap columns are loaded in the order set by dragging', async () => {
  createDashboard({});
  const statuses = ['backlog', 'closed', 'completed', 'other'].map(statusId => ({ statusId, name: statusId }));
  dashboard.state = {
    roadmap: { statusIdBacklog: 'backlog', statusIdClosed: 'closed', statusIdCompleted: 'completed', categoryAndIndex: { category: { categoryId: 'category', workflow: { statuses } } } },
  };
  const context = { activeProject: project, sections: [] as any[] };
  await dashboard.renderRoadmap(context);
  statuses.forEach(({ statusId }) => expect(context.sections.map(section => section.name)).toContain(
    getSearchKey({ filterCategoryIds: ['category'], filterStatusIds: [statusId], sortBy: Admin.IdeaSearchSortByEnum.DragAndDrop })));
});

test('statuses that are a column of the public roadmap are not repeated', async () => {
  createDashboard({});
  const statuses = ['backlog', 'closed', 'completed', 'other'].map(statusId => ({ statusId, name: statusId }));
  const search = (statusId: string) => ({ filterCategoryIds: ['category'], filterStatusIds: [statusId], sortBy: Admin.IdeaSearchSortByEnum.DragAndDrop });
  dashboard.state = {
    roadmap: {
      statusIdBacklog: 'backlog', statusIdClosed: 'closed', statusIdCompleted: 'completed',
      categoryAndIndex: { category: { categoryId: 'category', workflow: { statuses } } },
      pageAndIndex: { page: { slug: 'roadmap', board: { panels: [{ search: search('completed') }, { search: search('backlog') }] } } },
    },
  };
  const context = { activeProject: project, sections: [] as any[] };
  await dashboard.renderRoadmap(context);
  const names = context.sections.map(section => section.name);
  expect(names).toEqual(expect.arrayContaining(['roadmap', getSearchKey(search('closed')), getSearchKey(search('other'))]));
  expect(names).not.toContain(getSearchKey(search('completed')));
  expect(names).not.toContain(getSearchKey(search('backlog')));
});

describe('publishing settings', () => {
  const bar = async () => {
    const context = { activeProject: project, sections: [] as any[] };
    dashboard.renderPreviewChangesDemo = jest.fn();
    await dashboard.renderSettings(context);
    return context.sections.find(section => section.name === 'main').barBottom;
  };
  const click = async (label: string) => await find(await bar(), text(label)).props.onClick();
  const latest = { version: 'v2', config: { projectId: 'project', name: 'theirs' } };
  beforeEach(() => createDashboard({ match: { params: { path: 'settings', subPath: 'project/branding' } } }));

  test('config that was sent is remembered', async () => {
    const result = { version: 'v2', config: { name: 'edited' } };
    dispatcher.configSetAdmin = jest.fn().mockResolvedValue(result);
    await click('publish');
    expect(project.resetUnsavedChanges).toHaveBeenCalledWith(result, { name: 'edited' });
  });
  test('conflict offers to load the latest version', async () => {
    dispatcher.configSetAdmin = jest.fn().mockRejectedValue({ status: 412 });
    dispatcher.configGetAdmin = jest.fn().mockResolvedValue(latest);
    await click('publish');
    expect(project.resetUnsavedChanges).not.toHaveBeenCalled();
    await click('Load the latest version');
    expect(project.resetUnsavedChanges).toHaveBeenCalledWith(latest);
    expect(dashboard.state.saveConflictConfig).toBeUndefined();
  });
  test('conflict is not offered to another project', async () => {
    dispatcher.configSetAdmin = jest.fn().mockRejectedValue({ status: 412 });
    dispatcher.configGetAdmin = jest.fn().mockResolvedValue(latest);
    await click('publish');
    const conflictDialog = async () => find(await bar(), e => 'open' in e.props && !!find(e.props.children, text('Load the latest version')));
    expect((await conflictDialog()).props.open).toBe(true);
    project = { ...project, projectId: 'other' };
    expect((await conflictDialog()).props.open).toBe(false);
  });
  test('other conflicts keep the changes', async () => {
    dispatcher.configSetAdmin = jest.fn().mockRejectedValue({ status: 409 });
    dispatcher.configGetAdmin = jest.fn().mockResolvedValue({ ...latest, version: 'v1' });
    await expect(click('publish')).rejects.toEqual({ status: 409 });
    expect(dashboard.state.saveConflictConfig).toBeUndefined();
  });
  test('discard continues from the latest version', async () => {
    dispatcher.configGetAdmin = jest.fn().mockResolvedValue(latest);
    const discard = async () => {
      const dialog = find(await bar(), element => 'saveDiscardDialogOpen' in dashboard.state && element.props.open === true);
      await find(dialog, text('discard')).props.onClick();
    };
    // Templates have to be read again when the page is rendered by the reset
    dashboard.lastConfigVer = 'v2';
    project.resetUnsavedChanges.mockImplementation(() => expect(dashboard.lastConfigVer).toBeUndefined());
    dashboard.state = { saveDiscardDialogOpen: true };
    await discard();
    expect(project.resetUnsavedChanges).toHaveBeenLastCalledWith(latest);
    dispatcher.configGetAdmin.mockRejectedValue({ status: 500 });
    dashboard.state = { saveDiscardDialogOpen: true };
    await discard();
    expect(project.resetUnsavedChanges).toHaveBeenLastCalledWith({ version: 'v1', config: { name: 'old' } });
  });
});

test('portal cannot reach back to the dashboard', async () => {
  dispatcher.projectPortalLoginLinkAdmin = jest.fn().mockResolvedValue({ url: 'https://portal.example.com/' });
  const element = createDashboard({
    match: { params: { path: '' } }, bindByProjectId: { project: {} }, accountStatus: 'FULFILLED', configsStatus: 'FULFILLED',
  }).render();
  const layout = find(element, e => !!e.props.toolbarRight);
  const visit = find(layout.props.toolbarRight, e => !!e.props.items).props.items.find(item => item.title === 'visit');
  const portalWindow = { opener: window, location: { href: '' } };
  const open = jest.spyOn(windowIso as any, 'open').mockReturnValue(portalWindow);
  visit.onClick();
  expect(portalWindow.opener).toBeNull();
  await new Promise(resolve => setTimeout(resolve));
  expect(portalWindow.location.href).toBe(`${window.location.protocol}//portal.example.com/`);
  open.mockReturnValue(null);
  visit.onClick();
  await new Promise(resolve => setTimeout(resolve));
  expect(open).toHaveBeenLastCalledWith(`${window.location.protocol}//portal.example.com/`, '_blank', 'noopener');
});
