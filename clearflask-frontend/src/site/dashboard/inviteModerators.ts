// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { Server } from '../../api/server';

/** Returns emails that could not be invited. The reason is already shown to the user by the API layer. */
export const inviteModerators = async (server: Pick<Server, 'dispatchAdmin' | 'getProjectId'>, emails: string[]): Promise<string[]> => {
  const failed: string[] = [];
  for (const email of emails) {
    try {
      await (await server.dispatchAdmin()).userCreateAdmin({
        projectId: server.getProjectId(),
        userCreateAdmin: { email, isMod: true },
      });
    } catch (e) {
      failed.push(email);
    }
  }
  return failed;
}
