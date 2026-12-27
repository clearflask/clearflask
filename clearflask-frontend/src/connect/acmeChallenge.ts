// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import type { Request, Response } from 'express';
import { connectTokenHeader } from './apiProxy';
import connectConfig from './config';
import ServerConnect from './serverConnect';

// Longer than any token in use, they are base64url without padding
const TOKEN = /^[A-Za-z0-9_-]{1,200}$/;

export default async function acmeChallenge(req: Request, res: Response) {
  const key = req.params.key;
  if (!TOKEN.test(key)) {
    res.status(404).send('Not found');
    return;
  }
  try {
    const challenge = await ServerConnect.get()
      .dispatch()
      .certChallengeHttpGetConnect(
        { key },
        undefined,
        { [connectTokenHeader]: connectConfig.connectToken });
    console.log('Challenge found for key', key);
    res.status(200);
    res.send(challenge.result);
  } catch (response: any) {
    if (response?.status === 404) {
      res.status(404);
      res.send('Not found');
      console.log('Challenge not found for key', key);
      return;
    }
    console.log('Challenge failed for key', key, response);
    res.status(500);
    res.send('Internal server error');
  }
}
