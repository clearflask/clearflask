// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { Button, Checkbox, Collapse, Dialog, DialogActions, DialogContent, DialogContentText, DialogTitle, fade, FormControlLabel, Grid, IconButton, Switch, TextField } from '@material-ui/core';
import { createStyles, makeStyles, Theme, WithStyles, withStyles } from '@material-ui/core/styles';
import EditIcon from '@material-ui/icons/Edit';
import classNames from 'classnames';
import React, { Component, useRef, useState } from 'react';
import { useTranslation, withTranslation, WithTranslation } from 'react-i18next';
import { shallowEqual, useSelector } from 'react-redux';
import * as Admin from '../../api/admin';
import * as Client from '../../api/client';
import { ReduxState, Server } from '../../api/server';
import ServerAdmin from '../../api/serverAdmin';
import BareTextField from '../../common/BareTextField';
import CreditView from '../../common/config/CreditView';
import { useHoverArea } from '../../common/HoverArea';
import RichEditor from '../../common/RichEditor';
import RichEditorImageUpload from '../../common/RichEditorImageUpload';
import SubmitButton from '../../common/SubmitButton';
import { notEmpty } from '../../common/util/arrayUtil';
import { WithMediaQuery, withMediaQuery } from '../../common/util/MediaQuery';
import { useDebounceProp } from '../../site/dashboard/ProjectSettings';
import { PostTitleMaxLength } from './PostCreateForm';
import StatusSelect from './StatusSelect';
import TagSelect from './TagSelect';

const styles = (theme: Theme) => createStyles({
  row: {
    padding: theme.spacing(2),
  },
  grow: {
    flexGrow: 1,
  },
  saveButtonActions: {
    display: 'flex',
    width: '100%',
    alignItems: 'baseline',
    margin: theme.spacing(1),
    flexWrap: 'wrap-reverse',
  },
  saveButtonAction: {
    margin: theme.spacing(1),
  },
  clickToEditContainer: {
    position: 'relative', // For clickToEditIcon
    transition: theme.transitions.create(['background-color', 'box-shadow']),
    backgroundColor: 'transparent',
    cursor: 'pointer',
    borderRadius: 10,
    '&:hover': {
      backgroundColor: fade(theme.palette.primary.light, 0.05),
      boxShadow: `0px 0px 3px 3px ${fade(theme.palette.primary.light, 0.05)}`,
    },
  },
  clickToEditIcon: {
    position: 'absolute',
    top: 0,
    right: 0,
    transform: 'translate(100%, -50%)',
    transition: theme.transitions.create(['color']),
    color: 'transparent',
  },
  clickToEditIconHoverDisabled: {
    color: fade(theme.palette.text.hint, 0.05),
  },
  clickToEditIconHover: {
    color: theme.palette.primary.main,
  },
});
const useStyles = makeStyles(styles);
interface Props {
  server: Server;
  category: Client.Category;
  credits?: Client.Credits;
  loggedInUser?: Client.User;
  idea: Client.Idea;
  open?: boolean;
  onClose: () => void;
}
interface State {
  uploading?: { description?: boolean; response?: boolean };
  deleteDialogOpen?: boolean;
  isSubmitting?: boolean;
  title?: string;
  description?: string;
  response?: string;
  statusId?: string;
  tagIds?: string[];
  tagIdsHasError?: boolean;
  fundGoal?: string;
  suppressNotifications?: boolean;
  visibility?: Client.IdeaVisibility;
  adminNotes?: string;
  externalUrl?: string;
}
class PostEdit extends Component<Props & WithMediaQuery & WithTranslation<'app'> & WithStyles<typeof styles, true>, State> {
  state: State = {};

  render() {
    const isModOrAdminLoggedIn = this.props.server.isModOrAdminLoggedIn();
    const fundGoalHasError = !!this.state.fundGoal && (!parseInt(this.state.fundGoal) || !+this.state.fundGoal || +this.state.fundGoal <= 0 || parseInt(this.state.fundGoal) !== parseFloat(this.state.fundGoal));
    const canSubmit = (
      this.state.tagIdsHasError !== true
      && !this.state.uploading?.description
      && !this.state.uploading?.response
      && !fundGoalHasError
      && (this.state.title !== undefined
        || this.state.description !== undefined
        || this.state.response !== undefined
        || this.state.statusId !== undefined
        || this.state.tagIds !== undefined
        || this.state.fundGoal !== undefined
        || this.state.visibility !== undefined
        || this.state.adminNotes !== undefined
        || this.state.externalUrl !== undefined)
    );
    const notifyReasons = [
      this.state.statusId !== undefined ? 'status' : undefined,
      this.state.response !== undefined ? 'response' : undefined,
    ].filter(notEmpty).join(' and ') || undefined;

    return (
      <>
        <Dialog
          open={this.props.open || false}
          onClose={this.props.onClose.bind(this)}
          scroll='body'
          fullScreen={this.props.mediaQuery}
          fullWidth
        >
          <DialogTitle>Edit post</DialogTitle>
          <DialogContent>
            <Grid container alignItems='baseline'>
              <Grid item xs={isModOrAdminLoggedIn ? 8 : 12} className={this.props.classes.row}>
                <PostEditTitle
                  value={(this.state.title === undefined ? this.props.idea.title : this.state.title) || ''}
                  onChange={title => this.setState({ title })}
                  isSubmitting={this.state.isSubmitting}
                />
              </Grid>
              {isModOrAdminLoggedIn && (
                <Grid item xs={4} className={this.props.classes.row}>
                  <TextField
                    variant='outlined'
                    size='small'
                    disabled={this.state.isSubmitting}
                    label='Post ID'
                    fullWidth
                    value={this.props.idea.ideaId}
                    InputProps={{
                      readOnly: true,
                    }}
                  />
                </Grid>
              )}
              <Grid item xs={12} className={this.props.classes.row}>
                <PostEditDescription
                  server={this.props.server}
                  value={(this.state.description === undefined ? this.props.idea.description : this.state.description) || ''}
                  onChange={description => this.setState({ description })}
                  onUploadingChange={description => this.setState(state => ({ uploading: { ...state.uploading, description } }))}
                  postAuthorId={isModOrAdminLoggedIn ? this.props.idea.authorUserId : undefined}
                  isSubmitting={this.state.isSubmitting}
                />
              </Grid>
              {isModOrAdminLoggedIn && (
                <>
                  <Grid item xs={12} className={this.props.classes.row}>
                    <PostEditResponse
                      server={this.props.server}
                      value={(this.state.response === undefined ? this.props.idea.response : this.state.response) || ''}
                      onChange={response => this.setState({ response })}
                      onUploadingChange={response => this.setState(state => ({ uploading: { ...state.uploading, response } }))}
                      isSubmitting={this.state.isSubmitting}
                    />
                  </Grid>
                  {(isModOrAdminLoggedIn && this.props.category.workflow.statuses.length > 0) && (
                    <Grid item xs={12} sm={4} className={this.props.classes.row}>
                      <PostEditStatus
                        initialValue={this.props.idea.statusId}
                        value={this.state.statusId}
                        server={this.props.server}
                        categoryId={this.props.category.categoryId}
                        onChange={(statusId) => this.setState({ statusId })}
                        isSubmitting={this.state.isSubmitting}
                      />
                    </Grid>
                  )}
                  {this.props.category.tagging.tags.length > 0 && (
                    <Grid item xs={12} sm={8} className={this.props.classes.row}>
                      <PostEditTags
                        value={this.state.tagIds === undefined ? this.props.idea.tagIds : this.state.tagIds}
                        server={this.props.server}
                        categoryId={this.props.category.categoryId}
                        onChange={(tagIds, errorStr) => this.setState({
                          tagIds,
                          tagIdsHasError: !!errorStr,
                        })}
                        isSubmitting={this.state.isSubmitting}
                      />
                    </Grid>
                  )}
                  {!!this.props.category.support.fund && this.props.credits && (
                    <Grid item xs={12} className={this.props.classes.row}>
                      <TextField
                        variant='outlined'
                        size='small'
                        disabled={this.state.isSubmitting}
                        label='Funding Goal'
                        fullWidth
                        value={(this.state.fundGoal === undefined ? this.props.idea.fundGoal : this.state.fundGoal) || ''}
                        type='number'
                        inputProps={{
                          step: 1,
                        }}
                        error={fundGoalHasError}
                        helperText={fundGoalHasError ? 'Invalid value' : (
                          ((this.state.fundGoal !== undefined && this.state.fundGoal !== '') || this.props.idea.fundGoal !== undefined) ? (
                            <CreditView
                              val={this.state.fundGoal === undefined ? this.props.idea.fundGoal || 0 : +this.state.fundGoal}
                              credits={this.props.credits}
                            />
                          ) : undefined)}
                        onChange={e => this.setState({ fundGoal: e.target.value })}
                      />
                    </Grid>
                  )}
                  <Grid item xs={12} className={this.props.classes.row}>
                    <FormControlLabel
                      disabled={this.state.isSubmitting}
                      control={(
                        <Switch
                          checked={(this.state.visibility === undefined ? this.props.idea.visibility : this.state.visibility) === Client.IdeaVisibility.Private}
                          onChange={(e, checked) => this.setState({
                            visibility: checked ? Client.IdeaVisibility.Private : Client.IdeaVisibility.Public,
                          })}
                          color='primary'
                        />
                      )}
                      label={this.props.t('private-visible-to-admins-only')}
                    />
                  </Grid>
                  {isModOrAdminLoggedIn && (
                    <Grid item xs={12} className={this.props.classes.row}>
                      <TextField
                        variant='outlined'
                        size='small'
                        disabled={this.state.isSubmitting}
                        label='Admin Notes'
                        helperText='Private notes visible only to admins and moderators'
                        fullWidth
                        multiline
                        rows={2}
                        rowsMax={6}
                        value={(this.state.adminNotes === undefined ? this.props.idea.adminNotes : this.state.adminNotes) || ''}
                        onChange={e => this.setState({ adminNotes: e.target.value })}
                      />
                    </Grid>
                  )}
                  {isModOrAdminLoggedIn && (
                    <Grid item xs={12} className={this.props.classes.row}>
                      <TextField
                        variant='outlined'
                        size='small'
                        disabled={this.state.isSubmitting}
                        label='External URL (Jira, GitHub, etc.)'
                        helperText='Link to external issue tracker (e.g., Jira, GitHub, GitLab)'
                        fullWidth
                        value={(this.state.externalUrl === undefined ? this.props.idea.externalUrl : this.state.externalUrl) || ''}
                        onChange={e => this.setState({ externalUrl: e.target.value })}
                      />
                    </Grid>
                  )}
                  <Grid item xs={12}>
                    <Collapse in={!!notifyReasons}>
                      <FormControlLabel
                        className={this.props.classes.row}
                        disabled={this.state.isSubmitting}
                        control={(
                          <Switch
                            checked={!this.state.suppressNotifications}
                            onChange={(e, checked) => this.setState({ suppressNotifications: !checked })}
                            color='primary'
                          />
                        )}
                        label={this.props.t('notify-subscribers-of', { reasons: notifyReasons })}
                      />
                    </Collapse>
                  </Grid>
                </>
              )}
            </Grid>
          </DialogContent>
          <DialogActions>
            <Button onClick={() => this.props.onClose()}>Close</Button>
            <SubmitButton
              isSubmitting={this.state.isSubmitting}
              style={{ color: !this.state.isSubmitting ? this.props.theme.palette.error.main : undefined }}
              onClick={() => this.setState({ deleteDialogOpen: true })}
            >Delete</SubmitButton>
            <SubmitButton color='primary' isSubmitting={this.state.isSubmitting} disabled={!canSubmit} onClick={() => {
              this.setState({ isSubmitting: true });
              postSave(
                this.props.server,
                this.props.idea.ideaId,
                isModOrAdminLoggedIn ? {
                  title: this.state.title,
                  description: this.state.description,
                  response: this.state.response,
                  statusId: this.state.statusId,
                  tagIds: this.state.tagIds,
                  fundGoal: !this.state.fundGoal ? undefined : +this.state.fundGoal,
                  suppressNotifications: this.state.suppressNotifications,
                  visibility: this.state.visibility,
                  adminNotes: this.state.adminNotes,
                  externalUrl: this.state.externalUrl,
                } : {
                  title: this.state.title,
                  description: this.state.description,
                  externalUrl: this.state.externalUrl,
                },
                () => {
                  this.setState({
                    isSubmitting: false,
                    title: undefined,
                    description: undefined,
                    response: undefined,
                    statusId: undefined,
                    tagIds: undefined,
                    fundGoal: undefined,
                    suppressNotifications: undefined,
                    visibility: undefined,
                    adminNotes: undefined,
                    externalUrl: undefined,
                  });
                  this.props.onClose();
                },
                () => this.setState({ isSubmitting: false }));
            }}>Save</SubmitButton>
          </DialogActions>
        </Dialog>
        <Dialog
          open={!!this.state.deleteDialogOpen && !!this.props.open}
          onClose={() => this.setState({ deleteDialogOpen: false })}
        >
          <DialogTitle>Delete Post</DialogTitle>
          <DialogContent>
            <DialogContentText>Are you sure you want to permanently delete this post?</DialogContentText>
          </DialogContent>
          <DialogActions>
            <Button onClick={() => this.setState({ deleteDialogOpen: false })}>Cancel</Button>
            <SubmitButton
              isSubmitting={this.state.isSubmitting}
              style={{ color: !this.state.isSubmitting ? this.props.theme.palette.error.main : undefined }}
              onClick={() => {
                this.setState({ isSubmitting: true });
                (isModOrAdminLoggedIn
                  ? this.props.server.dispatchAdmin().then(d => d.ideaDeleteAdmin({
                    projectId: this.props.server.getProjectId(),
                    ideaId: this.props.idea.ideaId,
                  }))
                  : this.props.server.dispatch().then(d => d.ideaDelete({
                    projectId: this.props.server.getProjectId(),
                    ideaId: this.props.idea.ideaId,
                  })))
                  .then(() => {
                    this.setState({
                      isSubmitting: false,
                      deleteDialogOpen: false,
                    });
                    this.props.onClose();
                  })
                  .catch(e => this.setState({ isSubmitting: false }))
              }}>Delete</SubmitButton>
          </DialogActions>
        </Dialog>
      </>
    );
  }
}
export default withStyles(styles, { withTheme: true })(
  withMediaQuery(theme => theme.breakpoints.down('xs'))(withTranslation('app', { withRef: true })(PostEdit)));

export const PostEditTitleInline = (props: {
  children?: any; // If set, shown before editing, click to edit
  server: Server;
  post: Client.Idea;
  bare?: boolean;
  forceOutline?: boolean;
  TextFieldProps?: Partial<React.ComponentProps<typeof TextField>>;
}) => {
  const [title, setTitle] = useState<string>();
  const [isSubmitting, setSubmitting] = useState<boolean>(false);
  const [isEditing, setIsEditing] = useState<boolean>(false);

  const clickToEdit = !!props.children;
  const changed = title !== undefined;
  return isEditing ? (
    <PostSaveButton
      open={changed}
      isSubmitting={isSubmitting}
      onCancel={() => { setTitle(undefined); setIsEditing(false); }}
      onSave={() => {
        setSubmitting(true);
        postSave(
          props.server,
          props.post.ideaId,
          { title },
          () => { setTitle(undefined); setIsEditing(false); setSubmitting(false); },
          () => setSubmitting(false),
        );
      }}
    >
      <PostEditTitle
        value={(title === undefined ? props.post.title : title) || ''}
        onChange={title => setTitle(title)}
        isSubmitting={isSubmitting}
        TextFieldProps={{
          ...props.TextFieldProps,
          onBlur: e => {
            props.TextFieldProps?.onBlur?.(e);
            if (!changed && clickToEdit) {
              setIsEditing(false);
            }
          },
        }}
        bare={props.bare}
        forceOutline={props.forceOutline}
      />
    </PostSaveButton>
  ) : (
    <ClickToEdit isEditing={isEditing || !clickToEdit} setIsEditing={setIsEditing}>
      {props.children}
    </ClickToEdit>
  );
}

export const PostEditDescriptionInline = (props: {
  children?: any; // If set, shown before editing, click to edit
  noContentLabel?: any // If is editable, but no children is present, show this label
  server: Server;
  post: Client.Idea;
  bare?: boolean;
  forceOutline?: boolean;
  RichEditorProps?: Partial<React.ComponentPropsWithoutRef<typeof RichEditor>>;
}) => {
  const [description, setDescription] = useState<string | undefined>();
  const [isUploading, setUploading] = useState<boolean>(false);
  const [isSubmitting, setSubmitting] = useState<boolean>(false);
  const [isEditing, setIsEditing] = useState<boolean>(false);

  const clickToEdit = !!props.children || !!props.noContentLabel;
  const changed = description !== undefined;
  return isEditing ? (
    <PostSaveButton
      open={changed}
      isSubmitting={isSubmitting}
      isUploading={isUploading}
      onCancel={() => { setDescription(undefined); setIsEditing(false); }}
      onSave={() => {
        setSubmitting(true);
        postSave(
          props.server,
          props.post.ideaId,
          { description },
          () => { setDescription(undefined); setIsEditing(false); setSubmitting(false); },
          () => setSubmitting(false),
        );
      }}
    >
      <PostEditDescription
        value={(description === undefined ? props.post.description : description) || ''}
        onChange={description => setDescription(description)}
        onUploadingChange={setUploading}
        isSubmitting={isSubmitting}
        server={props.server}
        postAuthorId={props.post.authorUserId}
        bare={props.bare}
        forceOutline={props.forceOutline}
        RichEditorProps={{
          ...props.RichEditorProps,
          InputProps: {
            ...props.RichEditorProps?.InputProps,
            onBlur: e => {
              props.RichEditorProps?.InputProps?.onBlur?.(e);
              if (!changed && !isUploading && clickToEdit) {
                setIsEditing(false);
              }
            },
          },
        }}
      />
    </PostSaveButton>
  ) : (
    <ClickToEdit isEditing={isEditing} setIsEditing={setIsEditing}>
      {props.children || props.noContentLabel || null}
    </ClickToEdit>
  );
}

/** An upload ends before the debounced value with its image is passed on, only then it can be saved */
const useUploadingUntilChanged = (props: {
  onAboutToChange?: () => void;
  onChange: (value: string) => void;
  onUploadingChange?: (isUploading: boolean) => void;
}) => {
  const isChangePending = useRef<boolean>(false);
  const isUploadEndPending = useRef<boolean>(false);
  return {
    onAboutToChange: () => {
      isChangePending.current = true;
      props.onAboutToChange?.();
    },
    onChange: (value: string) => {
      isChangePending.current = false;
      props.onChange(value);
      if (isUploadEndPending.current) {
        isUploadEndPending.current = false;
        props.onUploadingChange?.(false);
      }
    },
    onUploadingChange: (isUploading: boolean) => {
      isUploadEndPending.current = !isUploading && isChangePending.current;
      if (!isUploadEndPending.current) props.onUploadingChange?.(isUploading);
    },
  };
}

export const PostEditTitle = (props: {
  value?: string;
  onAboutToChange?: () => void;
  onChange: (value: string) => void;
  isSubmitting?: boolean;
  bare?: boolean;
  forceOutline?: boolean;
  autoFocusAndSelect?: boolean;
  TextFieldProps?: Partial<React.ComponentProps<typeof TextField>>;
}) => {
  const { t } = useTranslation('app');
  const [value, setValue] = useDebounceProp<string | undefined>(
    props.value,
    newValue => props.onChange(newValue === undefined ? '' : newValue),
    () => props.onAboutToChange?.());
  const TextFieldCmpt = props.bare ? BareTextField : TextField;
  return (
    <TextFieldCmpt
      variant='outlined'
      size='small'
      label={t('title')}
      fullWidth
      value={value === undefined ? '' : value}
      onChange={e => setValue(e.target.value)}
      disabled={props.isSubmitting}
      inputProps={{
        maxLength: PostTitleMaxLength,
      }}
      {...{ forceOutline: props.forceOutline }}
      {...(props.bare && {
        autoFocusAndSelect: props.autoFocusAndSelect !== false,
        singlelineWrap: true,
      } as Partial<React.ComponentProps<typeof BareTextField>>)}
      {...props.TextFieldProps}
    />
  );
}

export const PostEditDescription = (props: {
  value?: string;
  postAuthorId?: string;
  server: Server;
  onAboutToChange?: () => void;
  onChange: (value: string) => void;
  onUploadingChange?: (isUploading: boolean) => void;
  isSubmitting?: boolean;
  bare?: boolean;
  forceOutline?: boolean;
  RichEditorProps?: Partial<React.ComponentPropsWithoutRef<typeof RichEditor>>;
}) => {
  const { t } = useTranslation('app');
  const imageUploadRef = useRef<RichEditorImageUpload>(null);
  const { onAboutToChange, onChange, onUploadingChange } = useUploadingUntilChanged(props);
  const [value, setValue] = useDebounceProp<string | undefined>(
    props.value,
    newValue => onChange(newValue === undefined ? '' : newValue),
    onAboutToChange);
  return (
    <>
      <RichEditor
        autoFocusAndSelect
        uploadImage={(file) => imageUploadRef.current!.uploadImage(file)}
        onUploadingChange={onUploadingChange}
        projectId={props.server.getProjectId()}
        variant='outlined'
        size='small'
        disabled={props.isSubmitting}
        label={t('details-optional')}
        fullWidth
        iAgreeInputIsSanitized
        value={value === undefined ? '' : value}
        onChange={e => setValue(e.target.value)}
        multiline
        rows={1}
        rowsMax={15}
        component={!!props.bare ? BareTextField : undefined}
        {...(props.bare ? {
          forceOutline: props.forceOutline,
          suppressFontInherit: true,
        } as Partial<React.ComponentProps<typeof BareTextField>> : {}) as any}
        {...props.RichEditorProps}
      />
      <RichEditorImageUpload
        ref={imageUploadRef}
        server={props.server}
        asAuthorId={props.server.isModOrAdminLoggedIn() ? props.postAuthorId : undefined}
      />
    </>
  );
}

export const PostEditStatusAndResponseInline = (props: {
  server: Server;
  post?: Client.Idea;
  TextFieldPropsStatus?: Partial<React.ComponentProps<typeof TextField>>;
  RichEditorPropsResponse?: Partial<React.ComponentPropsWithoutRef<typeof RichEditor>>;
  // If unset, response can be edited from previous
  // If set, a blank response is open when status is changed
  showResponseOnlyWithStatus?: boolean;
}) => {
  const [statusId, setStatusId] = useState<string | undefined>();
  const [response, setResponse] = useState<string | undefined>();
  const [isUploading, setUploading] = useState<boolean>(false);
  const [isSubmitting, setSubmitting] = useState<boolean>(false);
  if (!props.post) return null;
  const changed = statusId !== undefined || response !== undefined;
  return (
    <PostSaveButton
      open={changed}
      isSubmitting={isSubmitting}
      isUploading={isUploading}
      showNotify
      onCancel={() => { setStatusId(undefined); setResponse(undefined); }}
      onSave={(doNotify) => {
        setSubmitting(true);
        postSave(
          props.server,
          props.post!.ideaId,
          {
            ...(statusId !== undefined ? { statusId } : {}),
            ...(response !== undefined ? { response } : {}),
            suppressNotifications: !doNotify,
          },
          () => { setStatusId(undefined); setResponse(undefined); setSubmitting(false); },
          () => setSubmitting(false),
        );
      }}
    >
      <PostEditStatus
        server={props.server}
        categoryId={props.post.categoryId}
        initialValue={props.post.statusId}
        value={statusId}
        onChange={statusId => setStatusId(statusId)}
        isSubmitting={isSubmitting}
        TextFieldProps={props.TextFieldPropsStatus}
      />
      <Collapse in={changed || !props.showResponseOnlyWithStatus}>
        <PostEditResponse
          server={props.server}
          value={response !== undefined
            ? response
            : (props.showResponseOnlyWithStatus ? undefined : props.post.response)}
          onChange={response => setResponse(response)}
          onUploadingChange={setUploading}
          isSubmitting={isSubmitting}
          RichEditorProps={{
            placeholder: props.showResponseOnlyWithStatus ? 'Add a response' : undefined,
            ...props.RichEditorPropsResponse,
          }}
        />
      </Collapse>
    </PostSaveButton>
  );
}

export const PostEditResponse = (props: {
  value?: string;
  server: Server;
  onAboutToChange?: () => void;
  onChange: (value: string) => void;
  onUploadingChange?: (isUploading: boolean) => void;
  isSubmitting?: boolean;
  autoFocusAndSelect?: boolean;
  bare?: boolean;
  forceOutline?: boolean;
  RichEditorProps?: Partial<React.ComponentPropsWithoutRef<typeof RichEditor>>;
}) => {
  const { t } = useTranslation('app');
  const imageUploadRef = useRef<RichEditorImageUpload>(null);
  const { onAboutToChange, onChange, onUploadingChange } = useUploadingUntilChanged(props);
  const [value, setValue] = useDebounceProp<string | undefined>(
    props.value,
    newValue => onChange(newValue === undefined ? '' : newValue),
    onAboutToChange);

  return (
    <>
      <RichEditor
        component={!!props.bare ? BareTextField : undefined}
        autoFocusAndSelect={props.autoFocusAndSelect !== false}
        uploadImage={(file) => imageUploadRef.current!.uploadImage(file)}
        onUploadingChange={onUploadingChange}
        projectId={props.server.getProjectId()}
        variant='outlined'
        size='small'
        disabled={props.isSubmitting}
        label={props.bare ? undefined : t('response')}
        fullWidth
        iAgreeInputIsSanitized
        value={value === undefined ? '' : value}
        onChange={e => setValue(e.target.value)}
        multiline
        rows={1}
        rowsMax={3}
        {...{ forceOutline: props.forceOutline }}
        {...props.RichEditorProps}
      />
      <RichEditorImageUpload
        ref={imageUploadRef}
        server={props.server}
      />
    </>
  );
}

export const PostEditStatus = (props: {
  initialValue?: string;
  value?: string;
  server: Server;
  categoryId: string;
  autoFocusAndSelect?: boolean;
  onChange: (value?: string) => void;
  isSubmitting?: boolean;
  bare?: boolean;
  TextFieldProps?: Partial<React.ComponentProps<typeof TextField>>;
}) => {
  const { t } = useTranslation('app');
  const category = useSelector<ReduxState, Client.Category | undefined>(state => state.conf.conf?.content.categories.find(c => c.categoryId === props.categoryId), shallowEqual);
  if (!category?.workflow.statuses.length) return null;
  return (
    <StatusSelect
      show='all'
      workflow={category?.workflow}
      variant='outlined'
      size='small'
      label={t('status')}
      initialStatusId={props.initialValue}
      statusId={props.value}
      onChange={props.onChange}
      disabled={props.isSubmitting}
      SelectionPickerProps={{
        width: undefined,
        TextFieldComponent: props.bare ? BareTextField : undefined,
        TextFieldProps: {
          fullWidth: true,
          ...({
            autoFocusAndSelect: props.autoFocusAndSelect !== false,
          } as Partial<React.ComponentProps<typeof BareTextField>>),
          ...props.TextFieldProps,
        },
      }}
    />
  );
}

export const PostEditTagsInline = (props: {
  children?: any; // If set, shown before editing, click to edit
  noContentLabel?: any // If is editable, but no children is present, show this label
  server: Server;
  post?: Client.Idea;
  bare?: boolean;
  TextFieldProps?: Partial<React.ComponentProps<typeof TextField>>;
}) => {
  const [unsavedTagIds, setUnsavedTagIds] = useState<string[] | undefined>();
  const category = useSelector<ReduxState, Client.Category | undefined>(state => state.conf.conf?.content.categories.find(c => c.categoryId === props.post?.categoryId), shallowEqual);
  const [isSubmitting, setSubmitting] = useState<boolean>(false);
  const [isEditing, setIsEditing] = useState<boolean>(false);

  if (!props.post) return null;
  const post = props.post;

  const isModOrAdminLoggedIn = props.server.isModOrAdminLoggedIn();
  const editable = CategoryTagsSelectable(category, isModOrAdminLoggedIn);
  if (!editable) {
    return props.children;
  }

  return isEditing ? (
    <PostEditTags
      value={unsavedTagIds || post.tagIds}
      server={props.server}
      categoryId={post.categoryId}
      onChange={(tagIds, errorStr) => {
        if (!post) return;
        if (!!errorStr) {
          setUnsavedTagIds(tagIds);
        } else {
          setSubmitting(true);
          postSave(
            props.server,
            post.ideaId,
            { tagIds },
            () => {
              !!unsavedTagIds && setUnsavedTagIds(undefined);
              setSubmitting(false);
            },
            () => setSubmitting(false),
          );
        }
      }}
      autoFocus
      onBlur={() => setIsEditing(false)}
      isSubmitting={isSubmitting}
      bare={props.bare}
      TextFieldProps={props.TextFieldProps}
    />
  ) : (
    <ClickToEdit isEditing={isEditing} setIsEditing={setIsEditing}>
      {props.children || props.noContentLabel || null}
    </ClickToEdit>
  );
}

export const PostEditTags = (props: {
  value?: string[];
  server: Server;
  categoryId: string;
  onChange: (value: string[], errorStr?: string) => void;
  isSubmitting?: boolean;
  autoFocus?: boolean;
  onBlur?: () => void;
  bare?: boolean;
  TextFieldProps?: Partial<React.ComponentProps<typeof TextField>>;
}) => {
  const { t } = useTranslation('app');
  const category = useSelector<ReduxState, Client.Category | undefined>(state => state.conf.conf?.content.categories.find(c => c.categoryId === props.categoryId), shallowEqual);
  const isModOrAdminLoggedIn = props.server.isModOrAdminLoggedIn();
  if (!category || !CategoryTagsSelectable(category, isModOrAdminLoggedIn)) return null;
  return (
    <TagSelect
      variant='outlined'
      size='small'
      label={t('tags')}
      disabled={props.isSubmitting}
      category={category}
      tagIds={props.value}
      isModOrAdminLoggedIn={isModOrAdminLoggedIn}
      onChange={props.onChange}
      SelectionPickerProps={{
        disableClearable: true,
        width: undefined,
        TextFieldComponent: props.bare ? BareTextField : undefined,
        TextFieldProps: {
          fullWidth: true,
          ...({
            autoFocusAndSelect: true,
          } as Partial<React.ComponentProps<typeof BareTextField>>),
          onBlur: props.onBlur,
          ...props.TextFieldProps,
        },
      }}
    />
  );
}
export const CategoryTagsSelectable = (
  category?: Client.Category,
  isModOrAdminLoggedIn?: boolean,
): boolean => !!category?.tagging.tagGroups?.some(g => g.userSettable || !!isModOrAdminLoggedIn)

/** Whether any other user could make the same update to an own post */
const isOwnPostTextUpdate = (server: Server, ideaId: string, update: Client.IdeaUpdate | Admin.IdeaUpdateAdmin): boolean => {
  if (ServerAdmin.get().isAdminLoggedIn()) return false;
  const state = server.getStore().getState();
  const userId = state.users.loggedIn.user?.userId;
  return !!userId
    && state.ideas.byId[ideaId]?.idea?.authorUserId === userId
    && Object.keys(update).every(key => update[key] === undefined || ['title', 'description'].includes(key));
}

export const postSave = (
  server: Server,
  ideaId: string,
  update: Client.IdeaUpdate | Admin.IdeaUpdateAdmin,
  onSaved: () => void,
  onFailure: () => void,
) => {
  const updateAsUser = (dispatcher: Client.Dispatcher) => dispatcher.ideaUpdate({
    projectId: server.getProjectId(),
    ideaId,
    ideaUpdate: update as Client.IdeaUpdate,
  });
  (server.isModOrAdminLoggedIn()
    ? server.dispatchAdminOrUser<Client.Idea | Admin.Idea>((dispatcher, metaExtra) => dispatcher.ideaUpdateAdmin({
      projectId: server.getProjectId(),
      ideaId,
      ideaUpdateAdmin: update,
    }, metaExtra), isOwnPostTextUpdate(server, ideaId, update) ? updateAsUser : undefined)
    : server.dispatch().then(updateAsUser))
    .then(idea => onSaved())
    .catch(e => onFailure())
}

export const PostSaveButton = (props: {
  children?: any;
  open?: boolean;
  showNotify?: boolean;
  isSubmitting?: boolean;
  isUploading?: boolean;
  onSave: (doNotify: boolean) => void;
  onCancel?: () => void;
}) => {
  const { t } = useTranslation('app');
  const classes = useStyles();
  const [doNotify, setNotify] = useState<boolean>(!!props.showNotify);
  return (
    <>
      {props.children}
      <Collapse mountOnEnter in={!!props.open}>
        <div className={classes.saveButtonActions}>
          {props.showNotify && (
            <FormControlLabel
              disabled={props.isSubmitting}
              control={(
                <Checkbox
                  checked={doNotify}
                  onChange={(e, checked) => setNotify(!doNotify)}
                  color='default'
                  size='small'
                />
              )}
              label={t('notify-subscribers')}
            />
          )}
          <div className={classes.grow} />
          {!!props.onCancel && (
            <Button
              disabled={props.isSubmitting}
              className={classes.saveButtonAction}
              onClick={() => props.onCancel?.()}
            >Cancel</Button>
          )}
          <SubmitButton
            variant='contained'
            disableElevation
            className={classes.saveButtonAction}
            isSubmitting={props.isSubmitting}
            disabled={props.isUploading}
            color='primary'
            onClick={() => props.onSave(doNotify)}
          >Save</SubmitButton>
        </div>
      </Collapse>
    </>
  );
}



export const ClickToEdit = (props: {
  children: React.ReactNode | ((isEditing: boolean) => React.ReactNode);
  isEditing?: boolean;
  setIsEditing?: (isEditing: boolean) => void;
}) => {
  const classes = useStyles();
  const [hoverAreaProps, isHovering, isHoverDisabled, forceSetIsHovering] = useHoverArea('sm');
  const [isEditingInternal, setIsEditingInternal] = useState<boolean>(false);

  const setIsEditing = props.setIsEditing || setIsEditingInternal;
  const isEditing = !!props.setIsEditing ? props.isEditing : isEditingInternal;

  var content = typeof props.children === 'function'
    ? props.children(!!isEditing)
    : props.children;

  if (!isEditing) {
    content = (
      <div
        className={classNames(classes.clickToEditContainer)}
        onClick={() => {
          setIsEditing(true);
          // Reset hover since we're taking it out of the dom
          // and it would get stuck in hover once we stop editing
          forceSetIsHovering(false);
        }}
        {...hoverAreaProps}
      >
        <IconButton size='small' color='inherit' className={classNames(
          classes.clickToEditIcon,
          isHoverDisabled && classes.clickToEditIconHoverDisabled,
          !!isHovering && classes.clickToEditIconHover,
        )} >
          <EditIcon color='inherit' />
        </IconButton>
        {content}
      </div>
    );
  }

  return content;
}

