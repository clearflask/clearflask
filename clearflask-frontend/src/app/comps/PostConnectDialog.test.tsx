// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import SubmitButton from '../../common/SubmitButton';
import { PostConnectDialog } from './PostConnectDialog';

const find = (node: any, type: any): any => {
  if (!node?.props) return undefined;
  if (node.type === type) return node;
  for (const child of React.Children.toArray(node.props.children)) {
    const found = find(child, type);
    if (found) return found;
  }
};

test.each(['link', 'merge'])('stays open until %s is accepted', async action => {
  const onClose = jest.fn();
  const request = jest.fn().mockRejectedValueOnce('refused').mockResolvedValueOnce({});
  const dialog = new PostConnectDialog({
    classes: {},
    post: { ideaId: 'post' },
    onClose,
    server: {
      getProjectId: () => 'project',
      dispatchAdmin: async () => ({ [action === 'link' ? 'ideaLinkAdmin' : 'ideaMergeAdmin']: request }),
    },
  } as any);
  dialog.state = { ...dialog.state, action: action as any, selectedPostId: 'other' };
  dialog.setState = jest.fn();
  const submit = () => find(dialog.renderControls(), SubmitButton).props.onClick();

  await expect(submit()).rejects.toBe('refused');
  expect(onClose).not.toHaveBeenCalled();
  await submit();
  expect(request).toHaveBeenLastCalledWith({ projectId: 'project', ideaId: 'post', parentIdeaId: 'other' });
  expect(onClose).toHaveBeenCalledTimes(1);
});
