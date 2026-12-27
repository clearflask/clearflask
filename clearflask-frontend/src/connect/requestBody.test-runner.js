require('@babel/register')({
  extensions: ['.ts', '.js'],
  presets: [
    ['@babel/preset-env', { targets: { node: '14.15.1' } }],
    '@babel/preset-typescript',
  ],
});
require('./requestBody.test');
