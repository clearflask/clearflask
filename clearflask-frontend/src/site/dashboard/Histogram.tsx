// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import loadable from '@loadable/component';
import { SvgIconTypeMap, Tooltip } from '@material-ui/core';
import { OverridableComponent } from '@material-ui/core/OverridableComponent';
import { Theme, WithStyles, createStyles, withStyles } from '@material-ui/core/styles';
import ErrorIcon from '@material-ui/icons/Error';
import moment from 'moment';
import { Component } from 'react';
import { importFailed, importSuccess } from '../../Main';
import * as Admin from '../../api/admin';
import { Server } from '../../api/server';
import Loading from '../../app/utils/Loading';
import DashboardHomeBox from './DashboardHomeBox';

const ReactApexChart = loadable(() => import(/* webpackChunkName: "ReactApexChart", webpackPreload: true */'react-apexcharts').then(importSuccess).catch(importFailed), { fallback: (<Loading />), ssr: false });

const styles = (theme: Theme) => createStyles({
  chart: {
    '& .apexcharts-svg': {
      overflow: 'visible', // Edges of points get cut off without this
    },
    '& .apexcharts-tooltip': {
      display: 'none',
    },
    '& .apexcharts-xaxistooltip': {
      background: theme.palette.background.paper,
      '&::after': {
        borderBottomColor: theme.palette.background.paper,
      }
    },
  },
});
interface Props {
  className?: string;
  server: Server;
  icon?: OverridableComponent<SvgIconTypeMap>;
  title: string;
  chartWidth?: string | number;
  chartHeight?: string | number;
  xAxis?: {
    min: Date;
    max: Date;
  };
  search: (dispatcher: Admin.Dispatcher) => Promise<Admin.HistogramResponse>;
  overrideValue?: React.ReactNode;
}
interface State {
  results?: Admin.HistogramResponse;
  error?: string;
}
/** Fill missing data with zeroes. The server counts by UTC days. */
export const fillHistogramDays = (
  points: Admin.HistogramResponsePoints[],
  xAxis?: Props['xAxis'],
): Array<{ x: number, y: number }> => {
  const data: Array<{ x: number, y: number }> = [];
  const startDate: Date | undefined = xAxis?.min || points[0]?.ts;
  if (!startDate) return data;
  const endDate: Date = xAxis?.max || points[points.length - 1]!.ts;
  var pointsIndex = 0;
  for (var currDate = moment.utc(startDate); !currDate.isAfter(endDate, 'day'); currDate.add(1, 'days')) {
    while (points[pointsIndex] && moment.utc(points[pointsIndex].ts).isBefore(currDate, 'day')) pointsIndex++;
    var cnt = 0;
    const currPoint = points[pointsIndex];
    if (currPoint && currDate.isSame(currPoint.ts, 'day')) {
      cnt = currPoint.cnt;
      pointsIndex++;
    }
    data.push({
      x: currDate.valueOf(),
      y: cnt,
    });
  }
  return data;
};
class Histogram extends Component<Props & WithStyles<typeof styles, true>, State> {
  state: State = {};

  componentDidMount() {
    if (!this.state.results) {
      this.props.server.dispatchAdmin()
        .then(this.props.search)
        .then(results => this.setState({ results }))
        .catch(e => this.setState({ error: `Failed to load: ${e?.status || e}`}));
    }
  }

  render() {
    var chart;
    if (!!this.state.results) {
      const data = fillHistogramDays(this.state.results.points, this.props.xAxis);

      chart = (
        <ReactApexChart
          series={[{
            data,
          }]}
          options={{
            colors: ['#2dbaa1'],
            tooltip: {
              // enabled: false,
            },
            title: {
              floating: true,
            },
            xaxis: {
              type: 'datetime',
              min: this.props.xAxis?.min,
              max: this.props.xAxis?.max,
              labels: { show: false },
              axisBorder: { show: false },
              axisTicks: { show: false },
              floating: true,
              tooltip: {
                enabled: true,
                offsetY: 5,
                style: {
                  fontFamily: this.props.theme.typography.fontFamily,
                  fontSize: '1em',
                },
              },
            },
            yaxis: {
              labels: { show: false },
              floating: true,
              tooltip: {
                enabled: false,
              },
            },
            grid: {
              show: false,
              padding: {
                left: 0,
                right: 0
              }
            },
            dataLabels: {
              enabled: false,
            },
            markers: {
              size: 0,
            },
            chart: {
              zoom: { autoScaleYaxis: true },
              animations: { enabled: false },
              toolbar: { show: false },
              sparkline: { enabled: true },
            },
            stroke: {
              curve: 'smooth',
              width: 2,
            },
            fill: {
              type: 'gradient',
              colors: ['#2dbaa1'],
              gradient: {
                shadeIntensity: 1,
                opacityFrom: 0.6,
                opacityTo: 0.8,
                stops: [0, 100]
              }
            },
            legend: { show: false, floating: true },
            subtitle: { floating: true },
            plotOptions: {
              area: {
                fillTo: 'end',
              },
            },
          }}
          type='area'
          width={this.props.chartWidth}
          height={this.props.chartHeight}
        />
      );
    } else if(this.state.error) {
      chart = (
        <Tooltip title={this.state.error} placement='bottom'>
          <ErrorIcon fontSize='large' />
        </Tooltip>
      );
    } else {
      chart = (<Loading />);
    }

    return (
      <DashboardHomeBox
        className={this.props.className}
        icon={this.props.icon}
        title={this.props.title}
        chart={(
          <div className={this.props.classes.chart} style={{
            width: this.props.chartWidth,
            height: this.props.chartHeight,
          }}>
            {chart}
          </div>
        )}
        value={this.props.overrideValue !== undefined
          ? this.props.overrideValue
          : (this.state.results === undefined
            ? ' '
            : this.state.results.hits?.value || 0)}
      />
    );
  }
}

export default withStyles(styles, { withTheme: true })(Histogram);
