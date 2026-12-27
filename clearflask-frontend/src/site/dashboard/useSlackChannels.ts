// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { useEffect, useRef, useState } from 'react';
import * as Admin from '../../api/admin';
import ServerAdmin from '../../api/serverAdmin';

/**
 * Loads when mounted, when Slack is connected and again after publishing, a new connection is only usable from then on.
 * Not on edits, as the server limits how often channels can be listed.
 *
 * @param connectionCount Changes each time Slack is connected
 */
export const useSlackChannels = (projectId: string, connectionCount: number, hasUnsavedChanges: boolean) => {
  const [channels, setChannels] = useState<Array<Admin.SlackChannel> | undefined>();
  const [loading, setLoading] = useState<boolean>(false);
  const [error, setError] = useState<string | undefined>();
  const loadedConnection = useRef<string | undefined>();

  useEffect(() => {
    const connection = `${projectId} ${connectionCount}`;
    if (hasUnsavedChanges && loadedConnection.current === connection) return;
    loadedConnection.current = connection;

    setLoading(true);
    setError(undefined);

    ServerAdmin.get().dispatchAdmin()
      .then(d => d.slackGetChannelsAdmin({ projectId }))
      .then(result => {
        setChannels(result.channels);
        setLoading(false);
      })
      .catch(err => {
        console.error('Failed to fetch Slack channels:', err);
        setError(err.message || 'Failed to fetch Slack channels');
        setLoading(false);
      });
  }, [projectId, connectionCount, hasUnsavedChanges]);

  return { channels, loading, error };
};
