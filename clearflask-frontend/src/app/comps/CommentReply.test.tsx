// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import UserSelection from '../../site/dashboard/UserSelection';
import { CommentReply } from './CommentReply';

const setup = (isMod: () => boolean = () => true) => {
  const commentCreate = jest.fn();
  const commentCreateAdmin = jest.fn();
  const onSubmitted = jest.fn();
  const reply = new CommentReply({
    classes: {},
    t: key => key,
    ideaId: 'post',
    logIn: () => Promise.resolve(),
    onSubmitted,
    server: {
      getProjectId: () => 'project',
      isModOrAdminLoggedIn: isMod,
      getStore: () => ({ getState: () => ({ users: { loggedIn: { user: { userId: 'mod' } } } }) }),
      dispatch: async () => ({ commentCreate }),
      dispatchAdmin: async () => ({ commentCreateAdmin }),
    },
  } as any);
  reply.setState = update => { reply.state = { ...reply.state, ...update as any }; };
  return { reply, commentCreate, commentCreateAdmin, onSubmitted };
};
const findByType = (node: any, type: any): any => {
  if (!node?.props) return undefined;
  if (node.type === type) return node;
  for (const child of React.Children.toArray(node.props.children)) {
    const found = findByType(child, type);
    if (found) return found;
  }
};

test('comment is submitted once while in progress', async () => {
  const { reply, commentCreate, onSubmitted } = setup();
  reply.state = { newCommentInput: 'text' };
  let finish: () => void;
  commentCreate.mockReturnValue(new Promise<void>(resolve => { finish = resolve; }));

  const first = reply.submit();
  const second = reply.submit();
  await second;
  expect(reply.state.isSubmitting).toBe(true);
  finish!();
  await first;
  expect(commentCreate).toHaveBeenCalledTimes(1);
  expect(onSubmitted).toHaveBeenCalledTimes(1);
  expect(reply.state.isSubmitting).toBe(false);
});

test('comment can be submitted again after a failure', async () => {
  const { reply, commentCreate, onSubmitted } = setup();
  const consoleError = jest.spyOn(console, 'error').mockImplementation(() => { });
  reply.state = { newCommentInput: 'text' };
  commentCreate.mockRejectedValueOnce('failed').mockResolvedValueOnce({});
  await reply.submit();
  expect(reply.state.newCommentInput).toBe('text');
  expect(onSubmitted).not.toHaveBeenCalled();
  await reply.submit();
  expect(onSubmitted).toHaveBeenCalledTimes(1);
  consoleError.mockRestore();
});

test('author selection is reset together with the author', async () => {
  const { reply, commentCreateAdmin } = setup();
  const selection = () => findByType(reply.render(), UserSelection);
  const keyBefore = selection().key;
  selection().props.onChange({ value: 'customer' });
  expect(selection().key).toBe(keyBefore);
  reply.setState({ newCommentInput: 'text' });
  await reply.submit();
  expect(commentCreateAdmin.mock.calls[0][0].commentCreateAdmin.authorUserId).toBe('customer');
  expect(reply.state.selectedAuthorId).toBeUndefined();
  expect(selection().key).not.toBe(keyBefore);
});

test('moderator selecting themselves comments as any other user', async () => {
  const { reply, commentCreate, commentCreateAdmin } = setup();
  reply.state = { newCommentInput: 'text', selectedAuthorId: 'mod' };
  await reply.submit();
  expect(commentCreate).toHaveBeenCalledTimes(1);
  expect(commentCreateAdmin).not.toHaveBeenCalled();
});

test('selected author is dropped visibly once not a moderator anymore', async () => {
  let isMod = true;
  const { reply, commentCreate, commentCreateAdmin } = setup(() => isMod);
  reply.state = { newCommentInput: 'text', selectedAuthorId: 'customer' };
  reply.componentDidUpdate(reply.props, reply.state, undefined);
  expect(reply.state.selectedAuthorId).toBe('customer');
  isMod = false;
  reply.componentDidUpdate(reply.props, reply.state, undefined);
  expect(reply.state.selectedAuthorId).toBeUndefined();

  reply.setState({ selectedAuthorId: 'customer' });
  await reply.submit();
  expect(commentCreate).not.toHaveBeenCalled();
  expect(reply.state).toEqual(expect.objectContaining({ newCommentInput: 'text', selectedAuthorId: undefined }));
  await reply.submit();
  expect(commentCreate).toHaveBeenCalledTimes(1);
  expect(commentCreateAdmin).not.toHaveBeenCalled();
});
