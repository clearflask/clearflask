// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { EditorImpl } from '../../common/config/configEditor';
import { applySlackWorkspace, newSlackChannelLink, pickedSlackChannelLink } from './slackChannelLink';

const workspace = {
  teamId: 'T1', teamName: 'team', botUserId: 'U1',
  channels: ['C1', 'C2', 'C3'].map(channelId => ({ channelId, channelName: `name-${channelId}`, isPrivate: false, isMember: false })),
};

test('only the picked channel is linked, without publishing its messages', () => {
  const link = pickedSlackChannelLink({ ...workspace, selectedChannelId: 'C2' }, [], 'category');
  expect(link).toMatchObject({
    channelId: 'C2', channelName: 'name-C2', categoryId: 'category',
    syncPostsToSlack: true, syncSlackToPosts: false, syncRepliesToComments: false,
  });
});
test('nothing is linked when no channel was picked or it is already linked', () => {
  expect(pickedSlackChannelLink(workspace, [], 'category')).toBeUndefined();
  expect(pickedSlackChannelLink({ ...workspace, selectedChannelId: 'C2' }, [newSlackChannelLink({ channelId: 'C2' }, 'other')], 'category')).toBeUndefined();
});
test('picked channel missing from the list is linked by its webhook name', () => {
  expect(pickedSlackChannelLink({ ...workspace, selectedChannelId: 'C9', selectedChannelName: '#nine' }, [], 'category'))
    .toMatchObject({ channelId: 'C9', channelName: 'nine' });
});

test('connecting the same workspace again keeps existing links', () => {
  const editor = new EditorImpl(false);
  applySlackWorkspace(editor, { ...workspace, selectedChannelId: 'C1' });
  expect(editor.getConfig().slack).toMatchObject({ teamId: 'T1', teamName: 'team', botUserId: 'U1' });
  const existing = { ...newSlackChannelLink({ channelId: 'C1' }, 'other'), syncSlackToPosts: true };
  editor.getPageGroup(['slack', 'channelLinks']).getChildPages()[0].setRaw(existing);
  editor.getConfig().slack!.accessToken = 'legacy';

  applySlackWorkspace(editor, { ...workspace, teamName: 'renamed', selectedChannelId: 'C2' });
  expect(editor.getConfig().slack?.teamName).toBe('renamed');
  expect(editor.getConfig().slack?.accessToken).toBeUndefined();
  expect(editor.getConfig().slack?.channelLinks).toHaveLength(2);
  expect(editor.getConfig().slack?.channelLinks).toEqual(expect.arrayContaining([existing, expect.objectContaining({ channelId: 'C2' })]));

  applySlackWorkspace(editor, { ...workspace, selectedChannelId: 'C2' });
  expect(editor.getConfig().slack?.channelLinks).toHaveLength(2);

  // Channels of another workspace
  applySlackWorkspace(editor, { ...workspace, teamId: 'T2', selectedChannelId: 'C3' });
  expect(editor.getConfig().slack?.teamId).toBe('T2');
  expect(editor.getConfig().slack?.channelLinks?.map(link => link.channelId)).toEqual(['C3']);
});
