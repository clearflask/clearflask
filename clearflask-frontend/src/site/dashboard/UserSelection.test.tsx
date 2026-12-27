// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { createMuiTheme, ThemeProvider } from '@material-ui/core/styles';
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import ServerAdmin from '../../api/serverAdmin';
import { isSelfHostLike } from '../../common/util/detectEnv';
import UserSelection from './UserSelection';
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('../../api/server', () => ({ Status: {} }));
jest.mock('../../common/UserWithAvatarDisplay', () => () => null);
jest.mock('../../common/util/detectEnv', () => ({ isSelfHostLike: jest.fn() }));
let mockPickerProps: any;
jest.mock('../../app/comps/SelectionPicker', () => props => { mockPickerProps = props; return null; });

test.each([
  // Admin known to this page, moderator, self-host, offered
  [true, false, false, true],
  [false, true, false, false],
  [false, true, true, true],
  [false, false, true, false],
])('creating a user is offered to those who may be an admin: %s %s %s', (isAdmin, isMod, isSelfHost, isOffered) => {
  (isSelfHostLike as jest.Mock).mockReturnValue(isSelfHost);
  (ServerAdmin.get as jest.Mock).mockReturnValue({ isAdminLoggedIn: () => isAdmin });
  const container = document.createElement('div');
  act(() => {
    ReactDOM.render((
      <Provider store={{ getState: () => ({ users: { loggedIn: {}, byId: {} } }), subscribe: () => () => { }, dispatch: () => { } } as any}>
        <ThemeProvider theme={createMuiTheme()}><UserSelection server={{ isModOrAdminLoggedIn: () => isMod } as any} allowCreate /></ThemeProvider>
      </Provider>
    ), container);
  });
  expect(!!mockPickerProps.formatCreateLabel).toBe(isOffered);
  expect(!!mockPickerProps.onValueCreate).toBe(isOffered);
  ReactDOM.unmountComponentAtNode(container);
});
