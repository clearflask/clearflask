// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { newSlackChannelLink, pickedSlackChannelLink } from './slackChannelLink';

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
