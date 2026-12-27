// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from '../../api/admin';
import { PostCreateForm } from './PostCreateForm';

const submit = async (draft: Partial<Admin.IdeaDraftAdmin>) => {
  const ideaCreateAdmin = jest.fn().mockResolvedValue({ ideaId: 'post' });
  const form = new PostCreateForm({
    draftId: draft.draftId,
    server: {
      getProjectId: () => 'project',
      isModOrAdminLoggedIn: () => true,
      dispatchAdmin: async () => ({ ideaCreateAdmin }),
    },
  } as any);
  form.setState = jest.fn();
  await form.createSubmit({ authorUserId: 'me', title: 'Title', categoryId: 'category', ...draft });
  return ideaCreateAdmin.mock.calls[0][0];
};
const notifySubscribers = { title: 'New', body: 'Title' };

test('nothing is shown when there is no category to post in', () => {
  const categories = [{ categoryId: 'category', name: 'Bugs', userCreatable: false, tagging: { tags: [] }, workflow: { statuses: [] } }];
  for (const props of [{ categories }, { categories, mandatoryCategoryIds: ['deleted'] }, { categories: undefined }]) {
    const externalSubmit = jest.fn();
    const form = new PostCreateForm({ server: { isModOrAdminLoggedIn: () => false }, type: 'large', externalSubmit, ...props } as any);
    form.externalSubmitEnabled = true;
    expect(form.render()).toBeNull();
    expect(externalSubmit).toHaveBeenCalledWith(undefined);
  }
});

test('private post is submitted as private and announced to nobody', async () => {
  const { ideaCreateAdmin, deleteDraftId } = await submit({ draftId: 'draft', visibility: Admin.IdeaVisibility.Private, notifySubscribers });
  expect(ideaCreateAdmin.visibility).toBe(Admin.IdeaVisibility.Private);
  expect(ideaCreateAdmin.notifySubscribers).toBeUndefined();
  expect(deleteDraftId).toBe('draft');
});
test('public post keeps its announcement', async () => {
  const { ideaCreateAdmin } = await submit({ visibility: Admin.IdeaVisibility.Public, notifySubscribers });
  expect(ideaCreateAdmin.visibility).toBe(Admin.IdeaVisibility.Public);
  expect(ideaCreateAdmin.notifySubscribers).toEqual(notifySubscribers);
});
