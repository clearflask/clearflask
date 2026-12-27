// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React, { useEffect, useState, useRef } from 'react';
import { Button, CircularProgress, Container, Paper, Typography } from '@material-ui/core';
import { makeStyles } from '@material-ui/core/styles';
import EmailOutlined from '@material-ui/icons/MailOutline';
import CheckCircleOutline from '@material-ui/icons/CheckCircleOutline';
import { Alert } from '@material-ui/lab';
import { useSelector } from 'react-redux';
import { Link, useHistory, useLocation } from 'react-router-dom';
import ServerAdmin, { ReduxStateAdmin } from '../api/serverAdmin';
import { Status } from '../api/server';
import { isSelfHostLike } from '../common/util/detectEnv';
import { takeUrlToken } from '../common/util/urlSecrets';

const tokenKey = 'clearflask-admin-email-verification';
const useStyles = makeStyles(theme => ({
  page: { minHeight: '100vh', background: theme.palette.grey[50], paddingTop: theme.spacing(8), paddingBottom: theme.spacing(8) },
  brand: { textAlign: 'center', fontWeight: 700, marginBottom: theme.spacing(4) },
  card: { padding: theme.spacing(5), borderRadius: 12, textAlign: 'center' },
  icon: { width: 64, height: 64, color: theme.palette.primary.main, marginBottom: theme.spacing(2) },
  success: { color: theme.palette.success.main },
  address: { padding: theme.spacing(2), margin: theme.spacing(3, 0), background: theme.palette.grey[50], borderRadius: 6, overflowWrap: 'anywhere', fontWeight: 600 },
  actions: { display: 'flex', flexDirection: 'column', gap: theme.spacing(2), marginTop: theme.spacing(3) },
  note: { marginTop: theme.spacing(3), color: theme.palette.text.secondary },
}));

export default function EmailVerificationPage() {
  const classes = useStyles();
  const history = useHistory();
  const location = useLocation();
  const account = useSelector((state: ReduxStateAdmin) => state.account.account.account);
  const status = useSelector((state: ReduxStateAdmin) => state.account.account.status);
  const [token, setToken] = useState('');
  const [returnInvitation, setReturnInvitation] = useState('');
  const [busy, setBusy] = useState(false);
  const inFlight = useRef(false);
  const [error, setError] = useState('');
  const [sent, setSent] = useState(false);
  const [now, setNow] = useState(Date.now());

  useEffect(() => {
    const fragment = new URLSearchParams(window.location.hash.replace(/^#/, ''));
    const incoming = fragment.get('token') || takeUrlToken('verifyEmail');
    let saved = '';
    try {
      if (incoming) window.sessionStorage.setItem(tokenKey, incoming);
      saved = window.sessionStorage.getItem(tokenKey) || '';
    } catch (_) { /* Verification remains usable when storage is unavailable. */ }
    if (incoming) setToken(incoming); else setToken(current => current || saved);
    if (incoming) history.replace({ pathname: '/verify-email', search: window.location.search, state: history.location.state });
    const interval = window.setInterval(() => setNow(Date.now()), 1000);
    return () => window.clearInterval(interval);
  }, [history, location.hash]);

  useEffect(() => {
    if (status === undefined) ServerAdmin.get().dispatchAdmin().then(d => d.accountBindAdmin({ accountBindAdmin: {} }));
  }, [status]);

  const accountId = account?.accountId;
  useEffect(() => {
    if (!accountId) return;
    const key = `clearflask-verification-invitation-${accountId}`;
    const invitation = new URLSearchParams(location.search).get('invitation');
    try {
      if (invitation) window.sessionStorage.setItem(key, invitation);
      setReturnInvitation(invitation || window.sessionStorage.getItem(key) || '');
    } catch (_) { setReturnInvitation(invitation || ''); }
  }, [accountId, location.search]);
  const invitationId = account?.pendingInvitationId || returnInvitation;

  const cooldown = Math.max(0, Math.ceil((account?.emailVerificationResendAfter || 0) - now / 1000));
  const wrongAccount = !!account && !!token && token.split(':')[0] !== account.accountId;
  const verified = !!account?.emailVerified && !wrongAccount;
  const resend = async () => {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true); setError('');
    try {
      await (await ServerAdmin.get().dispatchAdmin()).accountResendVerificationAdmin();
      setSent(true);
    } catch (_) { setError('We could not send the email. Please wait a moment and try again.'
      + (isSelfHostLike() ? ' If it keeps failing, check that outgoing email is configured on this installation.' : '')); }
    finally { inFlight.current = false; setBusy(false); }
  };
  const confirm = async () => {
    if (inFlight.current) return;
    inFlight.current = true;
    setBusy(true); setError('');
    try {
      await (await ServerAdmin.get().dispatchAdmin()).accountVerifyEmailAdmin({ accountVerifyEmailAdmin: { token } });
      try { window.sessionStorage.removeItem(tokenKey); } catch (_) { /* Optional storage. */ }
      setToken('');
    } catch (_) { setError('This link is invalid or expired. You can request a fresh verification email below.'); }
    finally { inFlight.current = false; setBusy(false); }
  };
  const signOut = async () => {
    await (await ServerAdmin.get().dispatchAdmin()).accountLogoutAdmin();
    history.push('/login', { ADMIN_LOGIN_REDIRECT_TO: '/verify-email' });
    ServerAdmin.get().reloadForAccountChange();
  };
  const continueTo = invitationId ? `/invitation/${encodeURIComponent(invitationId)}` : '/dashboard';

  return <div className={classes.page}>
    <Container maxWidth="sm">
      <Typography variant="h5" className={classes.brand}>ClearFlask</Typography>
      <Paper elevation={1} className={classes.card}>
        {verified ? <CheckCircleOutline className={`${classes.icon} ${classes.success}`} /> : <EmailOutlined className={classes.icon} />}
        <Typography variant="h4" gutterBottom>{verified ? 'Email verified' : wrongAccount ? 'This link is for another account' : 'Verify your email'}</Typography>
        <Typography color="textSecondary">
          {verified ? 'Your email address is confirmed. You’re ready to continue.'
            : wrongAccount ? 'You are signed in to a different account:'
            : account ? 'Confirm your email address to protect your ClearFlask admin account.'
              : 'Sign in to the account that requested this verification email.'}
        </Typography>
        {account && <Typography className={classes.address}>{account.email}</Typography>}
        {status === Status.PENDING && <CircularProgress size={24} />}
        {error && <Alert severity="error">{error}</Alert>}
        {wrongAccount && <Alert severity="warning">This link belongs to another account. Sign out, then sign in to the account that requested it to verify its email address.</Alert>}
        {!verified && account && !wrongAccount && <Alert severity={account.emailVerificationSent || sent ? 'info' : 'warning'}>
          {sent ? 'A fresh verification email is on its way. Check your inbox and spam folder.'
            : token ? 'You’re signed in. Confirm below to verify this email address.'
              : account.emailVerificationSent ? 'We sent you a verification email. Open the link, then confirm your email address.'
                : 'Request a verification email below. You can retry if email delivery is unavailable.'}
        </Alert>}
        <div className={classes.actions}>
          {verified ? <Button variant="contained" color="primary" component={Link} to={continueTo}>Continue{invitationId ? ' to invitation' : ' to ClearFlask'}</Button>
            : wrongAccount && account?.emailVerified ? <>
              <Button variant="contained" color="primary" disabled={busy} onClick={signOut}>Sign out and continue</Button>
              <Button component={Link} to={continueTo}>Stay signed in</Button>
            </> : account ? <>
              {!!token && !wrongAccount && <Button variant="contained" color="primary" disabled={busy} onClick={confirm}>Verify email address</Button>}
              <Button variant={token ? 'outlined' : 'contained'} color="primary" disabled={busy || cooldown > 0} onClick={resend}>
                {busy ? 'Please wait…' : cooldown > 0 ? `Resend available in ${cooldown}s` : account.emailVerificationSent || sent ? 'Resend verification email' : 'Send verification email'}
              </Button>
              {!account.emailVerificationRequired && !invitationId && <Button component={Link} to="/dashboard">Continue without verifying</Button>}
              <Button disabled={busy} onClick={signOut}>Sign out</Button>
            </> : <Button variant="contained" color="primary" component={Link} to={{ pathname: '/login', state: { ADMIN_LOGIN_REDIRECT_TO: '/verify-email' } }}>Sign in to continue</Button>}
        </div>
        <Typography variant="body2" className={classes.note}>
          {verified ? 'You can view your verification status in Account settings.' : 'Verification links expire. Request a new email if your link no longer works.'}
        </Typography>
      </Paper>
    </Container>
  </div>;
}
