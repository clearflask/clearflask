// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Server } from '../../api/server';
import { PostEditDescription, PostEditResponse, postSave } from './PostEdit';

let mockEditorProps: any;
jest.mock('../../common/RichEditor', () => (props: any) => { mockEditorProps = props; return null; });
jest.mock('../../common/RichEditorImageUpload', () => () => null);

const save = async (update: any, authorUserId = 'mod', adminStatus?: number) => {
  const ideaUpdate = jest.fn().mockResolvedValue({});
  const ideaUpdateAdmin = jest.fn().mockImplementation(async () => { if (adminStatus) throw { status: adminStatus }; }); // eslint-disable-line no-throw-literal
  const isSaved = await new Promise<boolean>(resolve => postSave({
    getProjectId: () => 'project',
    isModOrAdminLoggedIn: () => true,
    getStore: () => ({ getState: () => ({ users: { loggedIn: { user: { userId: 'mod' } } }, ideas: { byId: { post: { idea: { authorUserId } } } } }) }),
    dispatch: async () => ({ ideaUpdate }),
    dispatchAdmin: async () => ({ ideaUpdateAdmin }),
    dispatchAdminOrUser: Server.prototype.dispatchAdminOrUser,
  } as any, 'post', update, () => resolve(true), () => resolve(false)));
  expect(ideaUpdateAdmin).toHaveBeenCalledTimes(1);
  return { isSaved, isSavedAsUser: !!ideaUpdate.mock.calls.length };
};

test('moderator refused by the moderator endpoint edits the text of an own post as any other user', async () => {
  const refused = { isSaved: false, isSavedAsUser: false };
  expect(await save({ title: 'Title' })).toEqual({ isSaved: true, isSavedAsUser: false });
  expect(await save({ title: 'Title', description: 'Text', statusId: undefined }, 'mod', 403)).toEqual({ isSaved: true, isSavedAsUser: true });
  expect(await save({ title: 'Title' }, 'mod', 400)).toEqual(refused);
  expect(await save({ title: 'Title' }, 'customer', 403)).toEqual(refused);
  expect(await save({ title: 'Title', statusId: 'status' }, 'mod', 403)).toEqual(refused);
  expect(await save({ description: 'Text', suppressNotifications: false }, 'mod', 403)).toEqual(refused);
});

test.each<[string, React.ElementType]>([['description', PostEditDescription], ['response', PostEditResponse]])('upload in the %s ends once its image can be saved', async (name, component) => {
  const container = document.createElement('div');
  const events: any[] = [];
  act(() => {
    ReactDOM.render(React.createElement(component, {
      server: { getProjectId: () => 'project', isModOrAdminLoggedIn: () => false },
      onChange: value => events.push(value),
      onUploadingChange: isUploading => events.push(isUploading),
    }), container);
  });
  act(() => { mockEditorProps.onUploadingChange(true); });
  act(() => {
    mockEditorProps.onChange({ target: { value: 'image' } });
    mockEditorProps.onUploadingChange(false);
  });
  expect(events).toEqual([true]);
  // The debounce of the editor cannot be driven by the fake timers
  await act(async () => { await new Promise(resolve => setTimeout(resolve, 500)); });
  expect(events).toEqual([true, 'image', false]);

  // A failed upload changes nothing
  act(() => { mockEditorProps.onUploadingChange(true); });
  act(() => { mockEditorProps.onUploadingChange(false); });
  expect(events.slice(3)).toEqual([true, false]);
  act(() => { ReactDOM.unmountComponentAtNode(container); });
});
