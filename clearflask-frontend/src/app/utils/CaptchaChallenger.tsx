// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { Button, Dialog, DialogActions, DialogContent, DialogContentText, DialogTitle } from '@material-ui/core';
import React, { Component } from 'react';
import ReCAPTCHA from 'react-google-recaptcha';
import { Server, Unsubscribe } from '../../api/server';

interface Challenge {
  id: number;
  sitekey: string;
  resolve: (solution: string | undefined) => void;
}
interface State {
  /** One for each request waiting, only the first is shown */
  challenges: Challenge[];
}
export default class CaptchaChallenger extends Component<{}, State> {
  state: State = { challenges: [] };
  nextId = 0;
  recaptchaRef: React.RefObject<ReCAPTCHA> = React.createRef();
  unsubscribe?: Unsubscribe;

  componentDidMount() {
    this.unsubscribe = Server._subscribeChallenger((challengeStr: string) => new Promise((resolve, reject) => {
      console.log('Server challenge: ' + challengeStr);
      var challenge = JSON.parse(challengeStr);
      if (challenge.version !== 'RECAPTCHA_V2' || !challenge.challenge) {
        reject(`Unknown challenge: ${challenge}`);
        return;
      }
      const id = this.nextId++;
      this.setState(state => ({
        challenges: [...state.challenges, { id, sitekey: challenge.challenge, resolve }],
      }));
    }));
  }

  componentWillUnmount() {
    this.unsubscribe && this.unsubscribe();
    this.state.challenges.forEach(challenge => challenge.resolve(undefined));
  }

  render() {
    const challenge = this.state.challenges[0];
    return (
      <Dialog
        open={!!challenge}
        scroll='body'
        PaperProps={{
          style: {
            width: 'fit-content',
            marginLeft: 'auto',
            marginRight: 'auto',
          },
        }}
      >
        <DialogTitle>Make sure you are human</DialogTitle>
        <DialogContent>
          <DialogContentText>Complete captcha challenge below to continue</DialogContentText>
          {challenge && (
            <ReCAPTCHA
              key={challenge.id}
              ref={this.recaptchaRef}
              sitekey={challenge.sitekey}
              onChange={result => this.recaptchaOnChange(result)}
            />
          )}
        </DialogContent>
        <DialogActions>
          <Button onClick={() => this.cancel()}>Cancel</Button>
        </DialogActions>
      </Dialog>
    );
  }

  /** Requests fail as if there was no challenge, otherwise whoever sent them keeps waiting */
  cancel() {
    this.state.challenges.forEach(challenge => challenge.resolve(undefined));
    this.setState({ challenges: [] });
  }

  recaptchaOnChange(result: string | null) {
    const challenge = this.state.challenges[0];
    if (!challenge) {
      return;
    }

    if (!result) {
      this.recaptchaRef.current && this.recaptchaRef.current.reset();
      return;
    }

    challenge.resolve(JSON.stringify({
      version: 'RECAPTCHA_V2',
      solution: result,
    }));
    this.setState(state => ({ challenges: state.challenges.filter(c => c.id !== challenge.id) }));
  }
}
