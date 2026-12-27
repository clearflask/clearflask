// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from '../../api/admin';
import { Server } from '../../api/server';
import { getCategoryOptions, PostCreateForm, PostLinksMax } from './PostCreateForm';

const submit = async (draft: Partial<Admin.IdeaDraftAdmin>) => {
  const ideaCreateAdmin = jest.fn().mockResolvedValue({ ideaId: 'post' });
  const form = new PostCreateForm({
    draftId: draft.draftId,
    server: {
      getProjectId: () => 'project',
      isModOrAdminLoggedIn: () => true,
      dispatchAdmin: async () => ({ ideaCreateAdmin }),
      dispatchAdminOrUser: Server.prototype.dispatchAdminOrUser,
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

test('linked posts are limited, an existing draft over the limit can be reduced', () => {
  const enqueueSnackbar = jest.fn();
  const externalControlRef: any = {};
  const ids = (count: number) => Array.from(Array(count), (_, i) => `post${i}`);
  const form = new PostCreateForm({ externalControlRef, enqueueSnackbar, draft: { linkedFromPostIds: ids(PostLinksMax + 5) } } as any);
  form.setState = jest.fn();

  externalControlRef.current.update({ draftFieldLinkedFromPostIds: ids(PostLinksMax + 6) });
  expect(form.setState).not.toHaveBeenCalled();
  expect(enqueueSnackbar).toHaveBeenCalledTimes(1);

  externalControlRef.current.update({ draftFieldLinkedFromPostIds: ids(PostLinksMax + 4) });
  externalControlRef.current.update({ draftFieldLinkedFromPostIds: ids(PostLinksMax) });
  externalControlRef.current.update({ draftFieldTitle: 'Title' });
  expect(form.setState).toHaveBeenCalledTimes(3);
  expect(enqueueSnackbar).toHaveBeenCalledTimes(1);
});

const category = (categoryId: string, entryStatus?: string) => ({
  categoryId,
  name: categoryId,
  userCreatable: true,
  subscription: {},
  tagging: { tags: [{ tagId: `${categoryId}-tag` }, { tagId: `${categoryId}-modtag` }], tagGroups: [{ userSettable: true, tagIds: [`${categoryId}-tag`] }, { tagIds: [`${categoryId}-modtag`] }] },
  workflow: { entryStatus, statuses: [{ statusId: 'open' }, { statusId: 'planned' }] },
});
const createForm = (props: any = {}, isMod = true) => {
  const ideaCreate = jest.fn().mockResolvedValue({ ideaId: 'post' });
  const ideaCreateAdmin = jest.fn().mockResolvedValue({ ideaId: 'post' });
  const form = new PostCreateForm({
    type: 'large',
    classes: {},
    t: key => key,
    loggedInUserId: 'me',
    adminControlsDefaultVisibility: 'expanded',
    categories: [category('a', 'open'), category('b')],
    server: {
      getProjectId: () => 'project',
      isModOrAdminLoggedIn: () => isMod,
      dispatch: async () => ({ ideaCreate }),
      dispatchAdmin: async () => ({ ideaCreateAdmin }),
      dispatchAdminOrUser: Server.prototype.dispatchAdminOrUser,
    },
    ...props,
  } as any);
  form.setState = ((update, callback) => {
    form.state = { ...form.state, ...(typeof update === 'function' ? update(form.state, form.props) : update) };
    callback?.();
  }) as any;
  const draft = () => form.combineDraft()![0];
  const selectedCategory = () => form.combineDraft()![2];
  return { form, draft, selectedCategory, ideaCreate, ideaCreateAdmin };
};

test('category options follow the mandatory and excluded categories', () => {
  const categories = [category('a'), category('b'), { ...category('c'), userCreatable: false }] as any;
  const ids = (...args: any[]) => (getCategoryOptions as any)(categories, ...args).map(c => c.categoryId);
  expect(ids(false)).toEqual(['a', 'b']);
  expect(ids(true)).toEqual(['a', 'b', 'c']);
  expect(ids(true, ['b', 'c'])).toEqual(['b', 'c']);
  expect(ids(false, undefined, ['a'])).toEqual(['b']);
  expect(ids(false, ['deleted'])).toEqual([]);
});

test('clearing the description does not block the submit', async () => {
  const { form, draft } = createForm({ defaultDescription: 'default' });
  const description = () => (form.renderEditDescription(draft()) as any).props;
  for (const value of ['default', '', '', 'text']) {
    description().onAboutToChange();
    description().onChange(value);
    expect(draft().description).toBe(value);
  }
  await form.stateAwait.waitFor();
});

test('no submit while an image is uploading', () => {
  const externalSubmit = jest.fn();
  const { form, draft } = createForm({ defaultTitle: 'Title', externalSubmit });
  form.render();
  expect(externalSubmit).toHaveBeenLastCalledWith(expect.any(Function));
  (form.renderEditDescription(draft()) as any).props.onUploadingChange(true);
  form.render();
  expect(externalSubmit).toHaveBeenLastCalledWith(undefined);
});

test('changing links of a saved draft keeps the others', () => {
  const { form, draft } = createForm({ draft: { linkedFromPostIds: ['x', 'y'] } });
  const links = (form.renderViewLinks(draft()) as any).props.children;
  links[0].props.onDisconnect();
  expect(draft().linkedFromPostIds).toEqual(['y']);

  form.setState({ draftFieldLinkedFromPostIds: undefined });
  const dialog = (form.renderButtonLink() as any).props.children[1];
  dialog.props.onSubmit('z', 'link', false);
  expect(draft().linkedFromPostIds).toEqual(['x', 'y', 'z']);
});

test('notification of a saved draft can be edited', () => {
  const { form, draft } = createForm({ draft: { notifySubscribers } });
  form.setState({ draftFieldNotifyTitle: 'Edited' });
  expect(draft().notifySubscribers).toEqual({ title: 'Edited', body: 'Title' });
  form.setState({ draftFieldNotifySubscribers: false });
  expect(draft().notifySubscribers).toBeUndefined();
});

test('entry status can be chosen over the default one', () => {
  const { form, draft, selectedCategory } = createForm({ defaultStatusId: 'planned' });
  expect(draft().statusId).toBe('planned');
  (form.renderEditStatus(draft(), selectedCategory()) as any).props.onChange(undefined);
  expect(draft().statusId).toBe('open');
});

test('tag error does not outlive its category', () => {
  const externalSubmit = jest.fn();
  const { form, draft, selectedCategory } = createForm({ defaultTitle: 'Title', externalSubmit });
  (form.renderEditTags(draft(), selectedCategory()) as any).props.onChange([], 'Error');
  form.render();
  expect(externalSubmit).not.toHaveBeenCalled();
  form.setState({ draftFieldChosenCategoryId: 'b' });
  form.render();
  expect(externalSubmit).toHaveBeenLastCalledWith(expect.any(Function));
});

test('moderator posts through the moderator endpoint, tag rules of other users do not apply', async () => {
  const internal = { userSettable: false, minRequired: 1, tagIds: ['a-modtag'] };
  const categories = [{ ...category('a'), tagging: { ...category('a').tagging, tagGroups: [{ userSettable: true, tagIds: ['a-tag'] }, internal] } }];
  const { form, draft, ideaCreate, ideaCreateAdmin } = createForm({ categories, adminControlsDefaultVisibility: 'hidden' });
  await form.createSubmit({ ...draft(), title: 'Title', tagIds: ['a-tag'] });
  expect(ideaCreateAdmin).toHaveBeenCalledTimes(1);
  expect(ideaCreate).not.toHaveBeenCalled();
});

test('moderator refused by the moderator endpoint posts as any other user unless moderator fields are used', async () => {
  const isPostedAsUser = async (draftUpdate: any, props: any = {}, status = 403) => {
    const { form, draft, ideaCreate, ideaCreateAdmin } = createForm(props);
    ideaCreateAdmin.mockRejectedValue({ status });
    const isPosted = await form.createSubmit({ ...draft(), title: 'Title', ...draftUpdate }).then(() => true, e => {
      expect(e).toEqual({ status });
      return false;
    });
    expect(ideaCreateAdmin).toHaveBeenCalledTimes(1);
    expect(ideaCreate).toHaveBeenCalledTimes(isPosted ? 1 : 0);
    return isPosted;
  };
  expect(await isPostedAsUser({})).toBe(true);
  expect(await isPostedAsUser({}, {}, 400)).toBe(false);
  expect(await isPostedAsUser({ statusId: 'open', tagIds: ['a-tag'] })).toBe(true);
  expect(await isPostedAsUser({ statusId: 'planned' })).toBe(false);
  expect(await isPostedAsUser({ tagIds: ['a-modtag'] })).toBe(false);
  expect(await isPostedAsUser({ authorUserId: 'customer' })).toBe(false);
  expect(await isPostedAsUser({ visibility: Admin.IdeaVisibility.Private })).toBe(false);
  expect(await isPostedAsUser({ notifySubscribers })).toBe(false);
  expect(await isPostedAsUser({ linkedFromPostIds: ['x'] })).toBe(false);
  expect(await isPostedAsUser({}, { categories: [{ ...category('a'), userCreatable: false }] })).toBe(false);
});

test('saving a draft includes a change that is still being passed on', async () => {
  const { form, draft } = createForm({ onDraftCreated: jest.fn(), defaultTitle: 'Title' });
  form.draftSave = jest.fn();
  form.setState({ draftFieldTitle: 'Edited' });
  const description = () => (form.renderEditDescription(draft()) as any).props;
  description().onAboutToChange();
  const anchor = (form.renderButtonSaveDraft() as any).props.children;
  const click = anchor.props.children(jest.fn(), false, undefined).props.onClick();
  await Promise.resolve();
  expect(form.draftSave).not.toHaveBeenCalled();
  description().onChange('<img src="uploaded">');
  await click;
  expect(form.draftSave).toHaveBeenCalledWith(expect.objectContaining({ title: 'Edited', description: '<img src="uploaded">' }));
});
