// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { createMuiTheme, ThemeProvider } from '@material-ui/core/styles';
import React from 'react';
import ReactDOM from 'react-dom';
import { act } from 'react-dom/test-utils';
import { Provider } from 'react-redux';
import ServerAdmin from '../../api/serverAdmin';
import UserSelection from './UserSelection';
jest.mock('../../api/serverAdmin', () => ({ __esModule: true, default: { get: jest.fn() } }));
jest.mock('../../api/server', () => ({ Status: {} }));
jest.mock('../../common/UserWithAvatarDisplay', () => () => null);
let mockPickerProps: any;
jest.mock('../../app/comps/SelectionPicker', () => props => { mockPickerProps = props; return null; });

test.each([true, false])('creating a user is offered to an admin only: %s', isAdmin => {
  (ServerAdmin.get as jest.Mock).mockReturnValue({ isAdminLoggedIn: () => isAdmin });
  const container = document.createElement('div');
  act(() => {
    ReactDOM.render((
      <Provider store={{ getState: () => ({ users: { loggedIn: {}, byId: {} } }), subscribe: () => () => { }, dispatch: () => { } } as any}>
        <ThemeProvider theme={createMuiTheme()}><UserSelection server={{} as any} allowCreate /></ThemeProvider>
      </Provider>
    ), container);
  });
  expect(!!mockPickerProps.formatCreateLabel).toBe(isAdmin);
  expect(!!mockPickerProps.onValueCreate).toBe(isAdmin);
  ReactDOM.unmountComponentAtNode(container);
});
