// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import React, { Component } from 'react';
import { Provider } from 'react-redux';
import { Server } from '../api/server';
import LogIn from '../app/comps/LogIn';

const RETRIES_WHEN_BUSY = 2;
const RETRY_DELAY_MS = 3000;
/** An upload may never finish, such as when its captcha is dismissed, and should not hold up the others */
const MAX_WAIT_FOR_PREVIOUS_MS = 30000;
const sleep = (ms: number) => new Promise<void>(resolve => setTimeout(resolve, ms));

export interface Props {
  server: Server;
  asAuthorId?: string;
  actionTitle?: string;
}
interface State {
  logInOpen?: boolean;
}
export default class RichEditorImageUpload extends Component<Props, State> {
  state: State = {};
  readonly waitingForLogIn: Array<{ resolve: () => void, reject: (reason: any) => void }> = [];
  previousUpload: Promise<unknown> = Promise.resolve();
  render() {
    return (
      <Provider key={this.props.server.getProjectId()} store={this.props.server.getStore()}>
        <LogIn
          actionTitle={this.props.actionTitle || 'Upload'}
          server={this.props.server}
          open={this.state.logInOpen}
          onClose={() => {
            this.setState({ logInOpen: false });
            this.rejectWaitingForLogIn();
          }}
          onLoggedInAndClose={async () => {
            this.setState({ logInOpen: false });
            this.waitingForLogIn.splice(0).forEach(({ resolve }) => resolve());
          }}
        />
      </Provider>
    );
  }

  componentWillUnmount() {
    this.rejectWaitingForLogIn();
  }

  rejectWaitingForLogIn() {
    this.waitingForLogIn.splice(0).forEach(({ reject }) => reject('Sign in to upload images'));
  }

  async uploadImage(file: Blob): Promise<string> {
    if (this.props.asAuthorId) {
      const authorId = this.props.asAuthorId;
      const contentUploadAsAdminResponse = await this.uploadInTurn(async () => (await this.props.server.dispatchAdmin()).contentUploadAsAdmin({
        projectId: this.props.server.getProjectId(),
        authorId,
        body: file,
      }));
      return contentUploadAsAdminResponse.url;
    } else {
      if (!this.props.server.getStore().getState().users.loggedIn.user) {
        const logInPromise = new Promise<void>((resolve, reject) => this.waitingForLogIn.push({ resolve, reject }));
        this.setState({ logInOpen: true });
        await logInPromise;
      }
      const contentUploadResponse = await this.uploadInTurn(async () => (await this.props.server.dispatch()).contentUpload({
        projectId: this.props.server.getProjectId(),
        body: file,
      }));
      return contentUploadResponse.url;
    }
  }

  /** The server only processes a few images of a project at once, while pasted content may contain many. */
  uploadInTurn<T>(upload: () => Promise<T>): Promise<T> {
    const previousUpload = this.previousUpload;
    const result = (async () => {
      await Promise.race([previousUpload, sleep(MAX_WAIT_FOR_PREVIOUS_MS)]);
      for (let retries = RETRIES_WHEN_BUSY; ; retries--) {
        try {
          return await upload();
        } catch (e) {
          if ((e as Response | undefined)?.status !== 503 || retries <= 0) throw e;
        }
        await sleep(RETRY_DELAY_MS);
      }
    })();
    this.previousUpload = result.catch(() => { });
    return result;
  }
}
