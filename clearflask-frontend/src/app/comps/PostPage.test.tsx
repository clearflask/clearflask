// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import { Status } from '../../api/server';
import ErrorPage from '../ErrorPage';
import LogIn from './LogIn';
import Post from './Post';
import { PostPage } from './PostPage';

const find = (node: any, type: any): any => {
  if (!node?.props) return undefined;
  if (node.type === type) return node;
  for (const child of [...React.Children.toArray(node.props.children), node.props.contentBeforeComments]) {
    const found = find(child, type);
    if (found) return found;
  }
};
const setup = (props: any = {}, user?: any) => {
  const ideaGet = jest.fn();
  const categorySubscribe = jest.fn();
  const page = new PostPage({
    classes: {},
    mediaQueries: {},
    t: key => key,
    postId: 'post',
    isSigningIn: false,
    server: {
      getProjectId: () => 'project',
      getStore: () => ({ getState: () => ({ users: { loggedIn: { user } } }) }),
      dispatch: () => Promise.resolve({ ideaGet, categorySubscribe }),
    },
    ...props,
  } as any);
  page.setState = jest.fn();
  return { page, ideaGet, categorySubscribe };
};
const flush = async () => { for (let i = 0; i < 10; i++) await Promise.resolve(); };

test('post is loaded once the sign in finished', async () => {
  for (const postStatus of [undefined, Status.REJECTED]) {
    const { page, ideaGet } = setup({ isSigningIn: true, postStatus });
    const rendered = page.render();
    await flush();
    expect(ideaGet).not.toHaveBeenCalled();
    expect(find(rendered, Post)).toBeDefined();
    expect(find(rendered, ErrorPage)).toBeUndefined();
  }

  const { page, ideaGet } = setup();
  page.render();
  await flush();
  expect(ideaGet).toHaveBeenCalledTimes(1);
});

test('missing post is reported', () => {
  expect(find(setup({ postStatus: Status.REJECTED }).page.render(), ErrorPage)).toBeDefined();
});

test('signing in to follow never unsubscribes', async () => {
  const props = {
    post: { ideaId: 'post', categoryId: 'category' },
    postStatus: Status.FULFILLED,
    category: { categoryId: 'category', subscription: { hellobar: {} } },
    suppressSimilar: true,
  };
  const follow = async (user: any) => {
    const { page, categorySubscribe } = setup(props, user);
    await find(page.render(), LogIn).props.onLoggedInAndClose();
    return categorySubscribe.mock.calls.map(call => call[0].subscribe);
  };
  expect(await follow({ categorySubscriptions: ['category'] })).toEqual([]);
  expect(await follow({ categorySubscriptions: ['other'] })).toEqual([true]);
  expect(await follow({})).toEqual([true]);
});
