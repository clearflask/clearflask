// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import React from 'react';
import * as Admin from '../../../api/admin';

/** Set within settings of a project owned by another account, whose plan decides what can be changed */
export const ProjectOwnerPlanContext = React.createContext<Admin.ProjectOwnerPlan | undefined>(undefined);
