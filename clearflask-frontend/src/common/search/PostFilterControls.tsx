// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { createStyles, Theme, withStyles, WithStyles } from '@material-ui/core/styles';
import React from 'react';
import { WithTranslation, withTranslation } from 'react-i18next';
import * as Admin from '../../api/admin';
import * as Client from '../../api/client';
import { translateName } from '../util/translateName';
import FilterControls, { FilterControlDateRange, FilterControlSelect } from './FilterControls';
import { applyPostLabels, groupLabels, LabelGroup, PostFilterType, PostLabels, postSearchToLabels } from './searchUtil';

const styles = (theme: Theme) => createStyles({
});
interface Props {
  className?: string;
  config?: Client.Config,
  explorer?: Client.PageExplorer,
  search?: Partial<Admin.IdeaSearchAdmin>;
  onSearchChanged: (search: Partial<Admin.IdeaSearchAdmin>) => void;
  forceSingleCategory?: boolean;
  sortGroups?: (a: LabelGroup, b: LabelGroup) => number;
}
class PostFilterControls extends React.Component<Props & WithTranslation<'app'> & WithStyles<typeof styles, true>> {

  render() {
    const labels: PostLabels = postSearchToLabels(
      this.props.config,
      this.props.explorer,
      this.props.search as Client.IdeaSearch,
      this.props.forceSingleCategory,
      name => translateName(this.props.t, name));

    const optionsGrouped = groupLabels(
      labels.options,
      this.props.forceSingleCategory);
    const checkedValues = new Set(labels.values.map(label => label.value));
    if (!this.props.search?.sortBy) checkedValues.add(`${PostFilterType.Sort}:${Client.IdeaSearchSortByEnum.Trending}`);

    if (this.props.sortGroups) {
      optionsGrouped.sort(this.props.sortGroups);
    }

    return (
      <FilterControls className={this.props.className}>
        {optionsGrouped.filter(group => group.controlType !== 'search').map(group => (
          <FilterControlSelect
            type={group.controlType as any}
            name={group.groupName}
            labels={group.labels}
            selected={checkedValues}
            onToggle={value => {
              const values = labels.values.map(label => label.value);
              this.props.onSearchChanged(applyPostLabels(
                this.props.config,
                this.props.explorer,
                this.props.search as Client.IdeaSearch,
                values.includes(value) ? values.filter(l => l !== value) : [...values, value],
                this.props.forceSingleCategory) as Partial<Admin.IdeaSearchAdmin>);
            }}
          />
        ))}
        <FilterControlDateRange
          valueFrom={this.props.search?.filterCreatedStart}
          valueTo={this.props.search?.filterCreatedEnd}
          onFromChanged={val => this.props.onSearchChanged({
            ...this.props.search,
            filterCreatedStart: val,
          })}
          onToChanged={val => this.props.onSearchChanged({
            ...this.props.search,
            filterCreatedEnd: val,
          })}
        />
      </FilterControls>
    );
  }
}

export default withStyles(styles, { withTheme: true })(withTranslation('app', { withRef: true })(PostFilterControls));
