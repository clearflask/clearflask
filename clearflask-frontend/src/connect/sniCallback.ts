// SPDX-FileCopyrightText: 2019-2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import MapExpire from 'map-expire/MapExpire';
import tls, { SecureContext } from 'tls';
import { CertGetOrCreateResponse } from '../api/connect';
import { connectTokenHeader } from './apiProxy';
import connectConfig from './config';
import { shareInFlight } from './inFlight';
import { getCertName } from './requestUtil';
import ServerConnect from './serverConnect';

const secureContextCache = new MapExpire([], {
  capacity: 10000,
  duration: 0, // default expiry in millisecond
});
// Servernames whose cert lookup failed on the backend. Without this, a scanner
// enumerating nonexistent subdomains turns every TLS handshake into a backend
// call; with it, repeats are rejected in-memory for a minute.
const certFailureCache = new MapExpire([], {
  capacity: 10000,
  duration: 60 * 1000,
});
// The backend answers this while a cert is still being created, or it is too busy to create one
const certPendingRetryMs = 5 * 1000;
const loadCert = shareInFlight<CertGetOrCreateResponse>(servername => ServerConnect.get()
  .dispatch()
  .certGetOrCreateConnect(
    { domain: servername },
    undefined,
    { [connectTokenHeader]: connectConfig.connectToken }));
const sniCallback = async (servernameRaw: string, callback: (err: Error | null, ctx: SecureContext) => void): Promise<void> => {
  const servername = getCertName(servernameRaw);
  if (servername === undefined) {
    callback(new Error('No certificate found'), null as any);
    return;
  }

  // Get cert
  const wildName = '*.' + servername
    .split('.')
    .slice(1)
    .join('.');
  var secureContext: SecureContext = secureContextCache.get(servername) || secureContextCache.get(wildName);
  if (!secureContext) {
    if (certFailureCache.get(servername)) {
      callback(new Error('No certificate found'), null as any);
      return;
    }
    var certAndKey: CertGetOrCreateResponse;
    try {
      certAndKey = await loadCert(servername);
      console.log('Found cert for servername', servername);
    } catch (response: any) {
      // A 404 is the backend's normal answer for "no project owns this domain":
      // stale customer DNS and subdomain scanners both land here, so it is the
      // common case rather than an error. Log a single line for it and reserve
      // the full response dump for genuinely unexpected failures.
      if (response?.status === 404) {
        console.log('No cert for servername', servername);
      } else if (response?.status === 503) {
        console.log('Cert not ready yet for servername', servername);
        certFailureCache.set(servername, true, certPendingRetryMs);
        callback(new Error('No certificate found'), null as any);
        return;
      } else {
        console.log('Cert get unknown error for servername', servername, response);
      }
      certFailureCache.set(servername, true);
      callback(new Error('No certificate found'), null as any);
      return;
    }

    // Create secure context
    try {
      secureContext = tls.createSecureContext({
        key: certAndKey.keypair.privateKeyPem,
        cert: certAndKey.cert.cert + "\n" + certAndKey.cert.chain,
      });
    } catch (e) {
      // Nothing catches a rejection of this callback, it would end the process
      console.error('Unusable cert for servername', servername, e);
      certFailureCache.set(servername, true);
      callback(new Error('No certificate found'), null as any);
      return;
    }

    // Add to cache under every name the cert covers — including the wildcard
    // altname, so all single-label subdomains share one entry. expiresAt and
    // MapExpire durations are both in milliseconds; cap at one hour.
    const expiresInMs = certAndKey.cert.expiresAt - new Date().getTime();
    const cacheDurationMs = Math.min(60 * 60 * 1000, Math.max(1000, expiresInMs));
    [servername, ...certAndKey.cert.altnames].forEach(altName => secureContextCache.set(
      altName,
      secureContext,
      cacheDurationMs));
  }

  callback(null, secureContext);
}

export default sniCallback;
