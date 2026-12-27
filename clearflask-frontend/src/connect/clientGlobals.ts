// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import connectConfig from './config';

/** Scripts telling the browser which deployment it is on. Without them the client assumes the hosted service. */
export const getClientGlobalsScripts = (): string => {
  const oauthConfig = {
    githubAppClientId: connectConfig.githubAppClientId,
    githubAppName: connectConfig.githubAppName,
    gitlabClientId: connectConfig.gitlabClientId,
    gitlabInstanceUrl: connectConfig.gitlabInstanceUrl || undefined,
    jiraClientId: connectConfig.jiraClientId,
    slackClientId: connectConfig.slackClientId,
  };
  return (process.env.ENV !== 'production' ? `<script>window.ENV='${process.env.ENV}'</script>` : '')
    + (connectConfig.parentDomain !== 'clearflask.com' ? `<script>window.parentDomain='${connectConfig.parentDomain}'</script>` : '')
    + `<script>window.__OAUTH_CONFIG__=${JSON.stringify(oauthConfig)}</script>`;
};

/** Prepares a page that was not rendered on the server; the scripts have to run before the application's. */
export const injectClientGlobals = (html: string): string =>
  html.replace(/<script|<\/head>/i, match => getClientGlobalsScripts() + match);
