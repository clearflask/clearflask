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

describe('roadmap', () => {
  const column = (statusId: string) => droppableDataSerialize({ type: 'roadmap-panel', searchKey: statusId, statusId });
  const drag = async (dst: string, ideaUpdateAdmin: jest.Mock) => {
    const lists = { now: ['a', 'b', 'c'], later: ['d'] };
    const byId = {};
    [...lists.now, ...lists.later].forEach((ideaId, index) => byId[ideaId] = {
      idea: { ideaId, categoryId: 'roadmap', statusId: ideaId === 'd' ? 'later' : 'now', created: new Date(index * 10) },
    });
    const result = dashboardOnDragEnd(
      {
        projectId: 'project',
        server: {
          dispatchAdmin: async () => ({ ideaUpdateAdmin }),
          getStore: () => ({
            getState: () => ({ ideas: { byId, bySearch: { now: { ideaIds: lists.now }, later: { ideaIds: lists.later } } } }),
            dispatch: ({ type, payload: { searchKey, ideaId, index } }) => {
              if (type === 'ideaSearchResultRemoveIdea') lists[searchKey] = lists[searchKey].filter(id => id !== ideaId);
              else lists[searchKey] = [...lists[searchKey].slice(0, index), ideaId, ...lists[searchKey].slice(index)];
            },
          }),
        },
      } as any,
      column('now'), 0, 'a', column(dst), dst === 'now' ? 2 : 0,
      undefined, { categoryAndIndex: { category: { categoryId: 'roadmap' } } } as any);
    await result.catch(() => undefined);
    return lists;
  };

  test('reorder does not send the unchanged status', async () => {
    const update = jest.fn().mockResolvedValue({});
    expect((await drag('now', update)).now).toEqual(['b', 'c', 'a']);
    expect(update.mock.calls[0][0].ideaUpdateAdmin).toEqual({ statusId: undefined, order: 21 });
    await drag('later', update);
    expect(update.mock.calls[1][0].ideaUpdateAdmin.statusId).toBe('later');
  });
  test.each(['now', 'later'])('refused move to %s is undone', async dst => {
    expect(await drag(dst, jest.fn().mockRejectedValue(new Error('403')))).toEqual({ now: ['a', 'b', 'c'], later: ['d'] });
  });
});
