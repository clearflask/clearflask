// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { Server } from '../../api/server';
import ServerAdmin from '../../api/serverAdmin';
import { isSelfHostLike } from './detectEnv';

/**
 * Creating users requires a project admin, moderators are not allowed to.
 *
 * On self-host, the portal shares the account session with the dashboard without knowing about it,
 * so a moderator may well be an admin.
 */
export const isUserCreateAllowed = (server: Server): boolean => ServerAdmin.get().isAdminLoggedIn()
  || (isSelfHostLike() && server.isModOrAdminLoggedIn());
