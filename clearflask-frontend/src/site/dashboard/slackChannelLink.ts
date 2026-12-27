// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import * as Admin from '../../api/admin';
import * as ConfigEditor from '../../common/config/configEditor';

/** Syncing from Slack publishes internal messages on the portal, so it has to be turned on explicitly for each channel. */
export const newSlackChannelLink = (
  channel: Pick<Admin.SlackChannelLink, 'channelId' | 'channelName'>,
  categoryId: string,
): Admin.SlackChannelLink => ({
  channelId: channel.channelId,
  channelName: channel.channelName,
  categoryId,
  syncSlackToPosts: false,
  syncPostsToSlack: true,
  syncCommentsToReplies: true,
  syncRepliesToComments: false,
  syncStatusUpdates: true,
  syncResponseUpdates: true,
});

/** Link for the channel picked during OAuth, if any. Other channels are only linked individually. */
export const pickedSlackChannelLink = (
  workspaceInfo: Admin.SlackWorkspaceInfo,
  existingLinks: Admin.SlackChannelLink[],
  categoryId: string,
): Admin.SlackChannelLink | undefined => {
  const channelId = workspaceInfo.selectedChannelId;
  if (!channelId || existingLinks.some(link => link.channelId === channelId)) return undefined;
  const channelName = workspaceInfo.channels.find(channel => channel.channelId === channelId)?.channelName
    || workspaceInfo.selectedChannelName?.replace(/^#/, '');
  return newSlackChannelLink({ channelId, channelName }, categoryId);
};

/** Connecting the same workspace again, for example to add a channel, keeps the existing links. */
export const applySlackWorkspace = (editor: ConfigEditor.Editor, workspaceInfo: Admin.SlackWorkspaceInfo) => {
  const setProperty = (name: string, value?: string) =>
    (editor.getProperty(['slack', name]) as ConfigEditor.StringProperty).set(value);
  if (editor.getConfig().slack?.teamId !== workspaceInfo.teamId) {
    editor.getPage(['slack']).set(true);
  }
  setProperty('teamId', workspaceInfo.teamId);
  setProperty('teamName', workspaceInfo.teamName);
  setProperty('botUserId', workspaceInfo.botUserId);
  // Replaced by the new authorization, which is only stored on the server
  setProperty('accessToken', undefined);

  const categories = editor.getConfig().content.categories;
  const pickedLink = pickedSlackChannelLink(
    workspaceInfo,
    editor.getConfig().slack?.channelLinks || [],
    categories.length > 0 ? categories[0].categoryId : '');
  if (pickedLink) {
    editor.getPageGroup(['slack', 'channelLinks']).insert().setRaw(Admin.SlackChannelLinkToJSON(pickedLink));
  }
};
