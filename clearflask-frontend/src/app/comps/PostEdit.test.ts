// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { postSave } from './PostEdit';

const isAdminUsed = async (update: any, authorUserId = 'mod') => {
  const ideaUpdate = jest.fn().mockResolvedValue({});
  const ideaUpdateAdmin = jest.fn().mockResolvedValue({});
  await new Promise<void>((resolve, reject) => postSave({
    getProjectId: () => 'project',
    isModOrAdminLoggedIn: () => true,
    getStore: () => ({ getState: () => ({ users: { loggedIn: { user: { userId: 'mod' } } }, ideas: { byId: { post: { idea: { authorUserId } } } } }) }),
    dispatch: async () => ({ ideaUpdate }),
    dispatchAdmin: async () => ({ ideaUpdateAdmin }),
  } as any, 'post', update, resolve, reject as any));
  expect(ideaUpdate.mock.calls.length + ideaUpdateAdmin.mock.calls.length).toBe(1);
  return !!ideaUpdateAdmin.mock.calls.length;
};

test('moderator edits the text of an own post as any other user', async () => {
  expect(await isAdminUsed({ title: 'Title', description: 'Text', statusId: undefined })).toBe(false);
  expect(await isAdminUsed({ title: 'Title' }, 'customer')).toBe(true);
  expect(await isAdminUsed({ title: 'Title', statusId: 'status' })).toBe(true);
  expect(await isAdminUsed({ description: 'Text', suppressNotifications: false })).toBe(true);
});
