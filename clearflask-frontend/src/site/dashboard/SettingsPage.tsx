// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import {
  Button,
  Dialog,
  DialogActions,
  DialogContent,
  DialogContentText,
  DialogTitle,
  Grid,
  Chip,
  Typography,
} from '@material-ui/core';
import { createStyles, Theme, withStyles, WithStyles } from '@material-ui/core/styles';
import React, { Component } from 'react';
import { connect } from 'react-redux';
import { RouteComponentProps, withRouter } from 'react-router';
import * as Admin from '../../api/admin';
import ServerAdmin, { ReduxStateAdmin } from '../../api/serverAdmin';
import SubmitButton from '../../common/SubmitButton';
import UpdatableField from '../../common/UpdatableField';
import { saltHashPassword } from '../../common/util/auth';
import { ProjectSettingsBase, Section } from './ProjectSettings';

const styles = (theme: Theme) => createStyles({
  item: {
    margin: theme.spacing(4),
  },
});

interface Props {
}

interface ConnectProps {
  account?: Admin.AccountAdmin;
}

interface State {
  name?: string;
  isSubmitting?: boolean;
  isUnlinking?: boolean;
  showDeleteDialog?: boolean;
  verificationSubmitting?: boolean;
  verificationNotice?: string;
  verificationError?: string;
}

export class SettingsPage extends Component<Props & ConnectProps & WithStyles<typeof styles, true> & RouteComponentProps, State> {
  state: State = {};
  private verificationInFlight = false;
  private verificationClock?: ReturnType<typeof setInterval>;
  componentDidMount() { this.verificationClock = setInterval(() => this.forceUpdate(), 1000); }
  componentWillUnmount() { if (this.verificationClock) clearInterval(this.verificationClock); }

  render() {
    if (!this.props.account) {
      return 'Need to login to see this page';
    }
    return (
      <ProjectSettingsBase title="Profile">
        <Section
          contentWidth={500}
          content={(
            <>
              <Grid container alignItems="baseline" className={this.props.classes.item}>
                <Grid item xs={12} sm={4}><Typography>Email</Typography></Grid>
                <Grid item xs={12} sm={8}>
                  <Typography>{this.props.account.email}</Typography>
                  <div style={{ marginTop: 12 }}>
                    <Chip size="small" color={this.props.account.emailVerified ? 'primary' : 'default'}
                      label={this.props.account.emailVerified ? 'Email verified' : 'Not verified'} />
                    {!this.props.account.emailVerified && <>
                      <Typography variant="body2" color="textSecondary" style={{ marginTop: 12 }}>
                        Verify this address to confirm it belongs to you and accept project invitations.
                      </Typography>
                      <Button color="primary" variant="outlined" style={{ marginTop: 12 }}
                        disabled={this.state.verificationSubmitting || (this.props.account.emailVerificationResendAfter || 0) > Date.now() / 1000}
                        onClick={async () => {
                          if (this.verificationInFlight) return;
                          this.verificationInFlight = true;
                          this.setState({ verificationSubmitting: true, verificationNotice: undefined, verificationError: undefined });
                          try {
                            await (await ServerAdmin.get().dispatchAdmin()).accountResendVerificationAdmin();
                            this.setState({ verificationNotice: 'Verification email sent. Check your inbox and spam folder.' });
                          } catch (_) { this.setState({ verificationError: 'We could not send the email. Please wait a moment and try again.' }); }
                          finally { this.verificationInFlight = false; this.setState({ verificationSubmitting: false }); }
                        }}>
                        {this.state.verificationSubmitting ? 'Sending…' : (this.props.account.emailVerificationResendAfter || 0) > Date.now() / 1000
                          ? 'Please wait before resending' : this.props.account.emailVerificationSent ? 'Resend verification email' : 'Send verification email'}
                      </Button>
                    </>}
                    {this.state.verificationNotice && <Typography role="status" variant="body2" style={{ marginTop: 12 }}>{this.state.verificationNotice}</Typography>}
                    {this.state.verificationError && <Typography role="alert" color="error" variant="body2" style={{ marginTop: 12 }}>{this.state.verificationError}</Typography>}
                  </div>
                  {/* TODO Fix bug in email update requires password to be rehashed
              <UpdatableField
                value={this.props.account.email}
                onSave={newEmail => ServerAdmin.get().dispatchAdmin().then(d => d.accountUpdateAdmin({
                  accountUpdateAdmin: { email: newEmail }
                }))}
              /> */}
                </Grid>
              </Grid>
              <Grid container alignItems="baseline" className={this.props.classes.item}>
                <Grid item xs={12} sm={4}><Typography>Name</Typography></Grid>
                <Grid item xs={12} sm={8}><UpdatableField
                  value={this.props.account.name}
                  onSave={newName => ServerAdmin.get().dispatchAdmin().then(d => d.accountUpdateAdmin({
                    accountUpdateAdmin: { name: newName },
                  }))}
                /></Grid>
              </Grid>
              <Grid container alignItems="baseline" className={this.props.classes.item}>
                <Grid item xs={12} sm={4}><Typography>Password</Typography></Grid>
                <Grid item xs={12} sm={8}><UpdatableField
                  isPassword
                  value=""
                  helperText="Changing your password does not reset your API token"
                  onSave={newPassword => ServerAdmin.get().dispatchAdmin().then(d => d.accountUpdateAdmin({
                    accountUpdateAdmin: { password: saltHashPassword(newPassword) },
                  }))}
                /></Grid>
              </Grid>
              {!!this.props.account.oauthLinked && (
                <Grid container alignItems="baseline" className={this.props.classes.item}>
                  <Grid item xs={12} sm={4}><Typography>Google or GitHub</Typography></Grid>
                  <Grid item xs={12} sm={8}>
                    <Typography>Linked</Typography>
                    <Typography variant="body2" color="textSecondary" style={{ marginTop: 12 }}>
                      Whoever has access to the linked Google or GitHub account can sign in to this account. Once unlinked, only your email and password work and other devices are signed out.
                    </Typography>
                    <SubmitButton
                      color="primary"
                      variant="outlined"
                      style={{ marginTop: 12 }}
                      isSubmitting={this.state.isUnlinking}
                      onClick={async () => {
                        this.setState({ isUnlinking: true });
                        try {
                          await (await ServerAdmin.get().dispatchAdmin()).accountUpdateAdmin({ accountUpdateAdmin: { unlinkOauth: true } });
                        } catch (_) { /* The error is shown by the error notifier. */ }
                        finally { this.setState({ isUnlinking: false }); }
                      }}
                    >Unlink</SubmitButton>
                  </Grid>
                </Grid>
              )}
              <Grid container alignItems="baseline" className={this.props.classes.item}>
                <Grid item xs={12} sm={4}><Typography>Account deletion</Typography></Grid>
                <Grid item xs={12} sm={8}>
                  <Button
                    disabled={this.state.isSubmitting}
                    style={{ color: !this.state.isSubmitting ? this.props.theme.palette.error.main : undefined }}
                    onClick={() => this.setState({ showDeleteDialog: true })}
                  >Delete</Button>
                  <Dialog
                    open={!!this.state.showDeleteDialog}
                    onClose={() => this.setState({ showDeleteDialog: false })}
                  >
                    <DialogTitle>Delete account</DialogTitle>
                    <DialogContent>
                      <DialogContentText>Are you sure you want to permanently delete your account, all projects, all
                        associated data, and unsubscribe from your plan?</DialogContentText>
                    </DialogContent>
                    <DialogActions>
                      <Button onClick={() => this.setState({ showDeleteDialog: false })}>Cancel</Button>
                      <SubmitButton
                        isSubmitting={this.state.isSubmitting}
                        style={{ color: !this.state.isSubmitting ? this.props.theme.palette.error.main : undefined }}
                        onClick={() => {
                          this.setState({ isSubmitting: true });
                          ServerAdmin.get().dispatchAdmin().then(d => d.accountDeleteAdmin())
                            .then(() => {
                              this.setState({
                                isSubmitting: false,
                                showDeleteDialog: false,
                              });

                              this.props.history.push('/login');
                              ServerAdmin.get().reloadForAccountChange();
                            })
                            .catch(e => this.setState({ isSubmitting: false }));
                        }}>Delete</SubmitButton>
                    </DialogActions>
                  </Dialog>
                </Grid>
              </Grid>
            </>
          )}
        />
      </ProjectSettingsBase>
    );
  }
}

export default connect<ConnectProps, {}, Props, ReduxStateAdmin>((state, ownProps) => {
  const connectProps: ConnectProps = {
    account: state.account.account.account,
  };
  return connectProps;
}, null, null, { forwardRef: true })(withStyles(styles, { withTheme: true })(withRouter(SettingsPage)));
