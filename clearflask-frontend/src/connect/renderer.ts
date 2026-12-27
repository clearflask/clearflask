// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
import { ChunkExtractor } from '@loadable/server';
import { ServerStyleSheets } from '@material-ui/core';
import htmlparser from 'cheerio';
import { Handler } from 'express';
import fs from 'fs';
import he from 'he';
import { i18n, Resource } from 'i18next';
import path from 'path';
import { resetServerContext } from 'react-beautiful-dnd';
import { htmlDataCreate } from '../common/util/htmlData';
import { SsrRequestContext, StoresState, StoresStateSerializable } from '../common/windowIso';
import { setLangIsUserSelected } from '../i18n';
import { renderIndexSsr } from '../index-ssr';
import { getClientGlobalsScripts, injectClientGlobals } from './clientGlobals';
import connectConfig from './config';
import { createVisitorFetch } from './visitorFetch';
import { getHostname, hostCacheControl } from './requestUtil';

export interface RenderResult {
  faviconUrl?: string;
  title: string;
  extractor: ChunkExtractor;
  muiSheets: ServerStyleSheets;
  renderedScreen: string;
  maxAge?: number;
}

const PH_CLIENT_GLOBALS = '%CLIENT_GLOBALS%';
const PH_FAVICON_URL = '%FAVICON_URL%';
const PH_PAGE_TITLE = '%PAGE_TITLE%';
const PH_LINK_TAGS = '%LINK_TAGS%';
const PH_STYLE_TAGS = '%STYLE_TAGS%';
const PH_MUI_STYLE_TAGS = '%MUI_STYLE_TAGS%';
const PH_SCRIPT_TAGS = '%SCRIPT_TAGS%';
const PH_MAIN_SCREEN = '%MAIN_SCREEN%';
const PH_STORE_CONTENT = '%STORE_CONTENT%';
const PH_I18N_INIT_LNG = '%I18N_INIT_LNG%';
const PH_I18N_INIT_STORE = '%I18N_INIT_STORE%';

export const getParentDomainUrl = () => {
  return `${connectConfig.forceRedirectHttpToHttps ? 'https' : 'http'}://${connectConfig.parentDomain}`;
}

export const replaceParentDomain = (html) => {
  if (connectConfig.parentDomain === 'clearflask.com') return html;
  return html.replace(
    /https:\/\/clearflask\.com/g,
    getParentDomainUrl());
}

// Cache index.html in memory
const rawIndexHtmlPromise: Promise<string> = new Promise<string>((resolve, error) => {
  const filePath = path.resolve(connectConfig.publicPath, 'index.html');
  fs.readFile(filePath, 'utf8', (err, html) => {
    if (!err) {
      resolve(html);
    } else {
      error(err);
    }
  });
}).then(replaceParentDomain);
const csrIndexHtmlPromise: Promise<string> = rawIndexHtmlPromise.then(injectClientGlobals);
const indexHtmlPromise: Promise<string> = rawIndexHtmlPromise.then(htmlStr => {
  const $ = htmlparser.load(htmlStr);
  $('#loader-css').remove();
  $('noscript').remove();
  $('#loadingScreen').remove();
  $('#favicon').attr('href', PH_FAVICON_URL);
  $('title').text(PH_PAGE_TITLE);
  $('#mainScreen').text(PH_MAIN_SCREEN);
  $('head').append(PH_STYLE_TAGS);
  $('head').append(`<style id="ssr-jss">${PH_MUI_STYLE_TAGS}</style>`);
  $('head').append(PH_LINK_TAGS);
  $('body').append(PH_CLIENT_GLOBALS);
  $('body').append(PH_I18N_INIT_LNG);
  $('body').append(PH_I18N_INIT_STORE);
  $('body').append(PH_SCRIPT_TAGS);
  $('body').append(PH_STORE_CONTENT);
  $('body').find('script').remove();
  return $.root().html() || '';
});

// Bound how much SSR work can pile up in one worker: each in-flight render
// holds a full store/extractor/stylesheet graph, and unbounded pileup is what
// let a subdomain-enumeration flood swap-thrash the host to death. Above the
// cap, fall back to client-side rendering — the site stays usable.
const MAX_CONCURRENT_RENDERS = 16;
var rendersInFlight = 0;

// Promises are normally awaited by the next pass, but there is none if this one
// throws or is the last, and an unhandled rejection ends the process.
const createAwaitPromises = (): Array<Promise<any>> => {
  const promises: Array<Promise<any>> = [];
  promises.push = (...added) => {
    added.forEach(promise => Promise.resolve(promise).catch(() => { }));
    return Array.prototype.push.apply(promises, added);
  };
  return promises;
};

export default function render(): Handler {
  return async (req, res, next) => {
    const hostname = getHostname(req.headers);
    if (rendersInFlight >= MAX_CONCURRENT_RENDERS) {
      console.warn(`Render capacity exceeded (${rendersInFlight} in flight), falling back to CSR for ${hostname}${req.path}`);
      res.status(503);
      res.header('Cache-Control', 'public, max-age=10');
      res.header('Retry-After', '2');
      csrIndexHtmlPromise.then(html => res.send(html)).catch(next);
      return;
    }
    rendersInFlight++;
    try {
      const staticRouterContext: SsrRequestContext['staticRouterContext'] = {};
      const storesState: StoresState = {};
      const visitorFetch = createVisitorFetch(req);
      const port = req.app.settings.port;
      const requestedUrl = `${req.protocol}://${hostname || 'localhost'}${(!port || port == 80 || port == 443) ? '' : (':' + port)}${req.path}`;
      const awaitPromises = createAwaitPromises();

      // From i18next-http-middleware
      const i18n = req.i18n as i18n;
      if (req['isLangUserSelected']) setLangIsUserSelected(i18n);

      var renderResult: RenderResult | undefined;
      var isFinished = false;
      var renderCounter = 0;
      const renderPromise = new Promise<void>(async (resolve, reject) => {
        try {
          do {
            if (++renderCounter > 10) {
              console.warn(`Render give up after too many passes ${renderCounter} on ${requestedUrl}`);
              resolve();
              return;
            }
            // console.debug(`Rendering ${requestedUrl} pass #${renderCounter} with ${awaitPromises.length} promises`);
            const renderPassResult: RenderResult = {
              title: 'ClearFlask',
              extractor: renderResult?.extractor || new ChunkExtractor({
                statsFile: path.resolve(connectConfig.publicPath, 'loadable-stats.json'),
                entrypoints: ['main'],
                // SSR public path, for CSR see index.tsx
                outputPath: path.resolve(__dirname, '..', '..', 'build'),
                publicPath: (connectConfig.parentDomain !== 'clearflask.com')
                  ? '/' : undefined,
              }),
              muiSheets: new ServerStyleSheets(),
              renderedScreen: '',
            };
            try {
              await Promise.allSettled(awaitPromises);
            } catch (e) { }
            awaitPromises.length = 0;
            if (isFinished) return; // Request timed out

            resetServerContext(); // For react-beautiful-dnd library

            renderPassResult.renderedScreen = renderIndexSsr({
              i18n,
              url: req.url,
              staticRouterContext,
              storesState,
              awaitPromises,
              renderResult: renderPassResult,
              requestedUrl: requestedUrl,
              fetch: visitorFetch,
            });

            if (isFinished) return; // Request timed out
            renderResult = renderPassResult;
          } while (awaitPromises.length > 0);
          console.info(`Rendered ${requestedUrl} in ${renderCounter} pass(es)`);
          resolve();
        } catch (e) {
          reject(e);
        }
      });
      const timeoutPromise = new Promise<void>(resolve => setTimeout(() => {
        !isFinished && console.warn(`Render timeout on ${requestedUrl} after ${renderCounter} pass(es)`);
        resolve();
      }, 10000));
      await Promise.race([timeoutPromise, renderPromise]);
      isFinished = true;
      res.locals.projectNotFound = !!staticRouterContext.projectNotFound;

      if (!renderResult) {
        // Timeout with no render finished, fallback to client-side rendering
        res.status(500);
        res.send(await csrIndexHtmlPromise);
        return;
      }

      // Without a project of its own, www stands for the bare domain
      if (staticRouterContext.projectNotFound && hostname?.startsWith('www.')
        && hostname !== connectConfig.parentDomain.toLowerCase()) {
        staticRouterContext.statusCode = 302;
        staticRouterContext.url = `${req.protocol}://${hostname.substring('www.'.length)}${req.url}`;
      }

      // A redirect has nowhere to put a body, and assembling one means running
      // page post-processing over a render that deliberately produced nothing.
      // Answer with the Location and stop.
      if (staticRouterContext.url) {
        res.writeHead(staticRouterContext.statusCode || 302, {
          Location: staticRouterContext.url,
          'Cache-Control': 'no-store',
        });
        res.end();
        return;
      }

      var html = await indexHtmlPromise;

      html = html.replace(PH_CLIENT_GLOBALS, getClientGlobalsScripts);

      // Favicon
      // Title and favicon come from project config and post titles, i.e. from
      // users, so they are entity-encoded before landing in the markup. The
      // function replacers keep String.replace from interpreting `$` patterns
      // inside user content.
      html = html.replace(PH_FAVICON_URL, () => he.escape(renderResult.faviconUrl || `${getParentDomainUrl()}/favicon.ico`));

      // Page title
      html = html.replace(PH_PAGE_TITLE, () => he.escape(renderResult.title));

      // JS, CSS
      html = html.replace(PH_LINK_TAGS, renderResult.extractor.getLinkTags());
      html = html.replace(PH_STYLE_TAGS, renderResult.extractor.getStyleTags());
      html = html.replace(PH_SCRIPT_TAGS, renderResult.extractor.getScriptTags());
      html = html.replace(PH_MUI_STYLE_TAGS, () => renderResult.muiSheets.toString());

      // Add rendered html
      html = html.replace(PH_MAIN_SCREEN, () => renderResult.renderedScreen);

      // Add populated stores
      if (storesState.serverAdminStore !== undefined || storesState.serverStores !== undefined) {
        const storesStateSerializable: StoresStateSerializable = {
          serverAdminStore: storesState.serverAdminStore?.getState(),
          serverStores: {},
        };
        !!storesState.serverStores && Object.entries(storesState.serverStores)
          .forEach(([id, store]) => storesStateSerializable.serverStores![id] = store.getState());
        html = html.replace(PH_STORE_CONTENT, () => htmlDataCreate('__SSR_STORE_INITIAL_STATE__', storesStateSerializable));
      } else {
        html = html.replace(PH_STORE_CONTENT, '');
      }

      // I18N initial language and in-memory store
      const lng = i18n.language;
      html = html.replace(/(<html\b[^>]*\slang=")[^"]*/i, (_, prefix) => prefix + he.escape(lng));
      html = html.replace(PH_I18N_INIT_LNG, htmlDataCreate('__SSR_I18N_INIT_LNG__', lng));
      const i18nStore: Resource = { [lng]: {} };
      // reportNamespaces only exists once something rendered has actually asked
      // for a translation; a page that renders none leaves it undefined.
      const usedNamespaces = i18n.reportNamespaces?.getUsedNamespaces() || [];
      (lng === 'en' ? ['en'] : ['en', lng]).forEach(l => {
        i18nStore[l] = {};
        usedNamespaces.forEach(ns => {
          i18nStore[l][ns] = i18n.services.resourceStore.data[l]?.[ns];
        });
      });
      html = html.replace(PH_I18N_INIT_STORE, () => htmlDataCreate('__SSR_I18N_INIT_STORE__', i18nStore));

      // Language is chosen from these
      res.vary('Cookie');
      res.vary('Accept-Language');
      const cacheControl = hostCacheControl(req.headers,
        renderResult.maxAge !== undefined ? 'public, max-age=' + renderResult.maxAge : undefined);
      res.writeHead(staticRouterContext.statusCode || 200, {
        'Content-Type': 'text/html',
        ...(cacheControl !== undefined && { 'Cache-Control': cacheControl }),
        ...(staticRouterContext.url && { Location: staticRouterContext.url }),
        ...(staticRouterContext.statusCode === 429 && { 'Retry-After': '10' }),
      });
      res.end(html);
    } catch (e) {
      console.error('Failed to get page', e);
      res.header('Cache-Control', hostCacheControl(req.headers, 'public, max-age=10'));
      res.status(500);
      if (process.env.ENV === 'production') {
        // fallback to client-side rendering (still throwing 500)
        // This is not exactly necessary for CloudFront as it is configured to get index.html on http 500
        // It is necessary for custom domains bypassing CloudFront
        res.sendFile(path.join(__dirname, 'public', 'index.html'));
      } else {
        res.end();
      }
    } finally {
      // The assignment after the race is skipped when the render rejects, so
      // without this the timer still pending would report a timeout ten seconds
      // later for a request that had already failed and been answered.
      isFinished = true;
      rendersInFlight--;
    }
  };
};
