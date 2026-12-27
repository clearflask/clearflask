// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { Collapse } from '@material-ui/core';
import { Theme, WithStyles, createStyles, withStyles } from '@material-ui/core/styles';
import classNames from 'classnames';
import React, { Component } from 'react';
import { WithTranslation, withTranslation } from 'react-i18next';
import { Server } from '../../api/server';
import BareTextField from '../../common/BareTextField';
import RichEditor from '../../common/RichEditor';
import RichEditorImageUpload from '../../common/RichEditorImageUpload';
import SubmitButton from '../../common/SubmitButton';
import ScrollAnchor from '../../common/util/ScrollAnchor';
import UserSelection from '../../site/dashboard/UserSelection';

const styles = (theme: Theme) => createStyles({
  addCommentForm: {
    display: 'inline-flex',
    flexDirection: 'column',
    margin: theme.spacing(1, 0),
    alignItems: 'flex-end',
    width: '100%',
    maxWidth: '100%',
  },
  addCommentFormOuter: {
    maxWidth: 600,
  },
  addCommentField: {
    transition: theme.transitions.create('width'),
    width: '100%',
  },
  addCommentSubmitButton: {
    margin: theme.spacing(1),
  },
  userSelection: {
    marginBottom: theme.spacing(1),
    alignSelf: 'flex-start',
    width: '100%',
  },
});

interface Props {
  className?: string;
  collapseIn?: boolean;
  focusOnIn?: boolean;
  server: Server;
  ideaId: string;
  parentCommentId?: string;
  mergedPostId?: string;
  inputLabel?: string;
  logIn: () => Promise<void>;
  onSubmitted?: () => void;
  onBlurAndEmpty?: () => void;
}

interface State {
  newCommentInput?: string;
  selectedAuthorId?: string;
  authorSelectionKey?: number;
  isSubmitting?: boolean;
  isUploading?: boolean;
}

export class CommentReply extends Component<Props & WithTranslation<'app'> & WithStyles<typeof styles, true>, State> {
  state: State = {};
  readonly richEditorImageUploadRef = React.createRef<RichEditorImageUpload>();
  readonly inputRef: React.RefObject<HTMLInputElement> = React.createRef();
  readonly formRef: React.RefObject<HTMLDivElement> = React.createRef();
  submitInProgress: boolean = false;

  componentDidMount() {
    if (this.props.focusOnIn && this.props.collapseIn === true) {
      this.inputFocus();
    };
  }

  componentDidUpdate(prevProps, prevState, snapshot) {
    if (this.props.focusOnIn
      && prevProps.collapseIn !== true
      && this.props.collapseIn === true) {
      this.inputFocus();
    };
    if (this.isAuthorOutdated()) this.resetAuthor();
  }

  /** After a demotion the selection is not shown anymore */
  isAuthorOutdated(): boolean {
    return !!this.state.selectedAuthorId && !this.props.server.isModOrAdminLoggedIn();
  }

  resetAuthor() {
    this.setState({
      selectedAuthorId: undefined,
      // Remount as the selection keeps showing the previous author
      authorSelectionKey: (this.state.authorSelectionKey || 0) + 1,
    });
  }

  inputFocus() {
    // Focus after smooth scrolling finishes to prevent rapid scroll
    setTimeout(() => this.inputRef.current?.focus(), 200);
  }

  async submit() {
    await this.props.logIn();
    // The log in may never finish, only the request itself has to hold off another click
    if (this.submitInProgress || !this.state.newCommentInput) return;
    if (this.isAuthorOutdated()) {
      // Show first that the comment would now be posted under the own name
      this.resetAuthor();
      return;
    }
    this.submitInProgress = true;
    this.setState({ isSubmitting: true });
    try {
      const commentData = {
        content: this.state.newCommentInput,
        parentCommentId: this.props.mergedPostId === this.props.parentCommentId ? undefined : this.props.parentCommentId,
        mergedPostId: this.props.mergedPostId,
      };
      const loggedInUserId = this.props.server.getStore().getState().users.loggedIn.user?.userId;
      if (this.state.selectedAuthorId && this.state.selectedAuthorId !== loggedInUserId) {
        await (await this.props.server.dispatchAdmin()).commentCreateAdmin({
          projectId: this.props.server.getProjectId(),
          ideaId: this.props.ideaId,
          commentCreateAdmin: {
            ...commentData,
            authorUserId: this.state.selectedAuthorId,
          },
        });
      } else {
        await (await this.props.server.dispatch()).commentCreate({
          projectId: this.props.server.getProjectId(),
          ideaId: this.props.ideaId,
          commentCreate: commentData,
        });
      }
      this.setState({ newCommentInput: undefined });
      this.resetAuthor();
      this.props.onSubmitted?.();
    } catch (err) {
      // Error will be displayed by the server's error handling
      // Keep the form state so user can retry or fix the issue
      console.error('Failed to create comment:', err);
    } finally {
      this.submitInProgress = false;
      this.setState({ isSubmitting: false });
    }
  }

  render() {
    const isMod = this.props.server.isModOrAdminLoggedIn();
    const loggedInUserId = this.props.server.getStore().getState().users.loggedIn.user?.userId;
    return (
      <Collapse
        mountOnEnter
        in={this.props.collapseIn !== false}
        className={classNames(this.props.className, this.props.classes.addCommentFormOuter)}
      >
        <div className={this.props.classes.addCommentForm} ref={this.formRef}>
          {isMod && (
            <UserSelection
              key={this.state.authorSelectionKey || 0}
              className={this.props.classes.userSelection}
              variant='outlined'
              size='small'
              server={this.props.server}
              initialUserId={loggedInUserId}
              width='100%'
              suppressInitialOnChange
              onChange={selectedUserLabel => this.setState({ selectedAuthorId: selectedUserLabel?.value })}
              allowCreate
              SelectionPickerProps={{
                width: 'unset',
                forceDropdownIcon: true,
                TextFieldComponent: BareTextField,
                TextFieldProps: {
                  fullWidth: false,
                },
              }}
            />
          )}
          <RichEditor
            uploadImage={(file) => this.richEditorImageUploadRef.current!.uploadImage(file)}
            onUploadingChange={isUploading => this.setState({ isUploading })}
            projectId={this.props.server.getProjectId()}
            variant='outlined'
            size='small'
            id='createComment'
            className={this.props.classes.addCommentField}
            label={this.props.inputLabel}
            iAgreeInputIsSanitized
            minInputHeight={60}
            value={this.state.newCommentInput || ''}
            onChange={e => this.setState({ newCommentInput: e.target.value })}
            multiline
            rowsMax={10}
            InputProps={{
              inputRef: this.inputRef,
              // onBlurAndEmpty after a while, fixes issue where pasting causes blur.
              onBlur: (e) => setTimeout(() => {
                // Check if focus moved to an element within our form
                const focusMovedWithinForm = this.formRef.current?.contains(document.activeElement);
                if (!this.state.newCommentInput && !this.state.isUploading && !focusMovedWithinForm && this.props.onBlurAndEmpty) {
                  this.props.onBlurAndEmpty();
                }
              }, 200),
            }}
          />
          <RichEditorImageUpload
            ref={this.richEditorImageUploadRef}
            server={this.props.server}
          />
          <Collapse in={!!this.state.newCommentInput}>
            <SubmitButton
              color='primary'
              variant='contained'
              disableElevation
              className={this.props.classes.addCommentSubmitButton}
              isSubmitting={this.state.isSubmitting}
              disabled={!this.state.newCommentInput || !!this.state.isUploading}
              onClick={() => this.submit()}
            >
              {this.props.t('submit')}
            </SubmitButton>
          </Collapse>
          {!!this.props.focusOnIn && (
            <ScrollAnchor scrollNow={this.props.collapseIn} />
          )}
        </div>
      </Collapse>
    );
  }
}

export default withStyles(styles, { withTheme: true })(withTranslation('app', { withRef: true })(CommentReply));
