// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from '../../api/admin';
import { dashboardOnDragEnd, droppableDataSerialize } from './dashboardDndActionHandler';

jest.mock('../../api/server', () => ({ ignoreSearchKeys: 'ignoreSearchKeys' }));

const convert = async (post: Partial<Admin.Idea>) => {
  const dispatcher = {
    ideaCreateAdmin: jest.fn().mockResolvedValue({ ideaId: 'task' }),
    ideaLinkAdmin: jest.fn().mockResolvedValue({}),
  };
  const idea = { ideaId: 'post', title: 'Title', description: '<div>Details</div>', authorName: 'Joe', ...post };
  await dashboardOnDragEnd(
    {
      projectId: 'project',
      user: { userId: 'me' },
      server: { dispatchAdmin: async () => dispatcher, getStore: () => ({ getState: () => ({ ideas: { byId: { post: { idea } } } }) }) },
    } as any,
    droppableDataSerialize({ type: 'feedback-search', searchKey: '' } as any), 0, 'post',
    droppableDataSerialize({ type: 'quick-action-create-task-from-feedback-with-status', dropbox: true, statusId: 'status' }), 0,
    { categoryAndIndex: { category: { categoryId: 'feedback' } } } as any,
    { categoryAndIndex: { category: { categoryId: 'roadmap' } } } as any);
  return dispatcher.ideaCreateAdmin.mock.calls[0][0].ideaCreateAdmin;
};

test('private feedback becomes a private task', async () => {
  expect((await convert({ visibility: Admin.IdeaVisibility.Private })).visibility).toBe(Admin.IdeaVisibility.Private);
});
test('visibility of other feedback is unchanged', async () => {
  expect((await convert({})).visibility).toBeUndefined();
  expect((await convert({ visibility: Admin.IdeaVisibility.Public })).visibility).toBe(Admin.IdeaVisibility.Public);
});
test('author name is quoted as text', async () => {
  const { description } = await convert({ authorName: '<a href="https://example.com">Joe</a>' });
  expect(description).not.toContain('<a');
  expect(description).toContain('&lt;a href=');
  expect(description).toContain('<blockquote><div>Details</div></blockquote>');
});
