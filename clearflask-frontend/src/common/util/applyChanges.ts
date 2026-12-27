// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
import { isEqual, isPlainObject } from 'lodash';

/** Applies to target the changes made between before and after. If both changed the same value, after wins. */
export const applyChanges = (before: any, after: any, target: any): any => {
  if (isEqual(before, after)) return target;
  if (isEqual(before, target)) return after;
  const all = [before, after, target];
  if (all.every(Array.isArray) && all.every(val => val.length === before.length)) {
    return before.map((_, index) => applyChanges(before[index], after[index], target[index]));
  }
  if (all.every(isPlainObject)) {
    const result = {};
    Object.keys({ ...target, ...after }).forEach(key => {
      const value = applyChanges(before[key], after[key], target[key]);
      if (value !== undefined) result[key] = value;
    });
    return result;
  }
  return after;
};
