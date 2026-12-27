// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import { MemoryRouter } from 'react-router';
import { createStore } from 'redux';
import * as Admin from '../../api/admin';
import ServerAdmin from '../../api/serverAdmin';
import { EditorImpl, StringProperty } from '../../common/config/configEditor';
import { ProjectSettingsApi, ProjectSettingsJira, ProjectSettingsLanding } from './ProjectSettings';

jest.mock('../../app/AppDynamicPage', () => ({ ...jest.requireActual('../../app/AppDynamicPage') as any, __esModule: true, default: () => null }));
jest.mock('../../app/comps/LogIn', () => ({ __esModule: true, default: () => null }));
jest.mock('../../common/config/settings/Property', () => ({ __esModule: true, default: () => null }));

const server = { getProjectId: () => 'project', getStore: () => createStore(() => ({ conf: {} })) } as any;
let container: HTMLDivElement;
beforeEach(() => { container = document.createElement('div'); });
afterEach(() => { act(() => { ReactDOM.unmountComponentAtNode(container); }); });

const render = async (content: React.ReactNode, account: any = {}) => {
  const state = {
    account: { account: { account } },
    conf: {},
  };
  await act(async () => {
    ReactDOM.render(
      <Provider store={createStore(() => state)}>
        <MemoryRouter>{content}</MemoryRouter>
      </Provider>, container);
    await new Promise(resolve => setTimeout(resolve, 20));
  });
};

test('landing page with existing links is shown', async () => {
  const source = new EditorImpl(false);
  source.getPageGroup(['layout', 'pages']).insert();
  const config = source.getConfig();
  config.layout.pages[0].landing = { links: [{ title: 'First link' }, { title: 'Second link' }] };
  await render(<ProjectSettingsLanding server={server} editor={new EditorImpl(false, config)} />);
  expect(container.textContent).toContain('First link');
  expect(container.textContent).toContain('Second link');
});

test('token can be removed on a plan without API access', async () => {
  await render(<ProjectSettingsApi />, {
    accountId: 'account-id', apiKey: 'key', basePlanId: 'teammate-unlimited', subscriptionStatus: Admin.SubscriptionStatus.Active,
  });
  const cover = container.querySelector('[class*="outer"]')!;
  expect(cover.textContent).toContain('API Token');
  expect(cover.textContent).not.toContain('Remove token');
  expect(container.textContent).toContain('Remove token');
  expect(container.textContent).toContain('account-id');
});

test('Jira status mapping follows the category', async () => {
  jest.spyOn(ServerAdmin, 'get').mockReturnValue({
    dispatchAdmin: async () => ({ jiraGetStatusesAdmin: async () => ({ statuses: [{ id: '1', name: 'Done' }, { id: '2', name: 'Closed' }] }) }),
  } as any);
  const editor = new EditorImpl(false);
  [0, 1].forEach(i => {
    editor.getPageGroup(['content', 'categories']).insert();
    editor.getProperty<StringProperty>(['content', 'categories', i, 'categoryId']).set(`category${i}`);
    editor.getPageGroup(['content', 'categories', i, 'workflow', 'statuses']).insert();
    editor.getProperty<StringProperty>(['content', 'categories', i, 'workflow', 'statuses', 0, 'statusId']).set(`status${i}`);
    editor.getProperty<StringProperty>(['content', 'categories', i, 'workflow', 'statuses', 0, 'name']).set('Done');
  });
  const config = editor.getConfig();
  config.jira = {
    cloudId: 'cloud', cloudName: 'cloud', projectKey: 'P', projectName: 'P', issueTypeId: '1', createWithCategoryId: 'category0',
    statusSync: { statusMap: { status0: 'Closed' }, defaultCfStatusId: 'status0' },
  } as Admin.Jira;
  const opened = new EditorImpl(false, config);
  const project = { projectId: 'project', hasUnsavedChanges: () => false, subscribeToUnsavedChanges: () => () => { } } as any;
  await render(<ProjectSettingsJira project={project} server={server} editor={opened} />, { basePlanId: 'standard3-monthly' });
  expect(opened.getConfig().jira!.statusSync).toMatchObject({ statusMap: { status0: 'Closed' }, defaultCfStatusId: 'status0' });

  await act(async () => {
    opened.getProperty<StringProperty>(['jira', 'createWithCategoryId']).set('category1');
    await new Promise(resolve => setTimeout(resolve, 20));
  });
  expect(opened.getConfig().jira!.statusSync!.statusMap).toEqual({ status1: 'Done' });
  expect(opened.getConfig().jira!.statusSync!.defaultCfStatusId).toBeUndefined();
});
