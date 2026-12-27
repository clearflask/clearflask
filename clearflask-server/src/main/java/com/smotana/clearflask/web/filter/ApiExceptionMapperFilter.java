// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.filter;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Predicates;
import com.google.common.base.Strings;
import com.google.common.base.Throwables;
import com.google.common.collect.FluentIterable;
import com.google.common.collect.Lists;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Optional;

@Slf4j
public class ApiExceptionMapperFilter implements Filter {

    public interface Config {
        @DefaultValue("")
        String ignoreMessageRegex();
    }

    /**
     * Request attribute set if writing the response failed. Jersey only logs a failure once part of the response was sent
     * and ends it as if it was complete.
     */
    public static final String ABORT_RESPONSE_ATTRIBUTE = "com.smotana.clearflask.abortResponse";
    private static final int MESSAGE_MAX_LENGTH = 4000;

    @Inject
    private Config config;
    @Inject
    private Gson gson;

    public ApiExceptionMapperFilter() {
    }

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        ServiceInjector.INSTANCE.get().injectMembers(this);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain filterChain) throws IOException, ServletException {
        try {
            filterChain.doFilter(request, response);
        } catch (ApiException ex) {
            logApiException(ex);
            throw ex;
        } catch (ServletException ex) {
            String ignoreMessageRegex = config.ignoreMessageRegex();
            Optional<ApiException> apiExceptionOpt = FluentIterable.from(Throwables.getCausalChain(ex))
                    .filter(Predicates.instanceOf(ApiException.class))
                    .first()
                    .toJavaUtil()
                    .map(ApiException.class::cast);
            if (apiExceptionOpt.isPresent()) {
                logApiException(apiExceptionOpt.get());
            } else if (Strings.isNullOrEmpty(ignoreMessageRegex)
                    || ex.getRootCause() == null
                    || ex.getRootCause().getMessage() == null
                    || !ex.getRootCause().getMessage().matches(ignoreMessageRegex)) {
                logUncaught(ex);
            } else {
                log.trace("Uncaught exception", ex);
            }
            throw ex;
        } catch (IOException ex) {
            log.trace("Uncaught IO Exception", ex);
        } catch (RuntimeException ex) {
            logUncaught(ex);
            throw ex;
        }
        if (request.getAttribute(ABORT_RESPONSE_ATTRIBUTE) != null && response.isCommitted()) {
            // Makes the container close the connection without ending the response
            throw new ServletException("Failed to write the entire response");
        }
    }

    private void logUncaught(Exception ex) {
        // Separate limit for each place that fails, so that a flood of one doesn't hide the others
        Throwable root = Throwables.getRootCause(ex);
        StackTraceElement[] stack = root.getStackTrace();
        if (LogUtil.rateLimitAllowLog("uncaught-exception-" + root.getClass().getName()
                + (stack.length == 0 ? "" : "-" + stack[0]))) {
            log.warn("Uncaught exception", limitMessages(ex));
        }
    }

    /** Messages may repeat a whole request body, e.g. when parsing fails. */
    @VisibleForTesting
    static Throwable limitMessages(Throwable ex) {
        List<Throwable> causes = Throwables.getCausalChain(ex);
        if (causes.stream().allMatch(cause -> Strings.nullToEmpty(cause.toString()).length() <= MESSAGE_MAX_LENGTH)) {
            return ex;
        }
        Throwable limited = null;
        for (Throwable cause : Lists.reverse(causes)) {
            String message = Strings.nullToEmpty(cause.toString());
            limited = new Exception(message.length() <= MESSAGE_MAX_LENGTH
                    ? message : message.substring(0, MESSAGE_MAX_LENGTH) + "... (truncated)", limited);
            limited.setStackTrace(cause.getStackTrace());
        }
        return limited;
    }

    private void logApiException(ApiException ex) {
        switch (ex.getStatus().getFamily()) {
            case INFORMATIONAL:
            case SUCCESSFUL:
            case REDIRECTION:
            case CLIENT_ERROR:
                log.trace("Thrown API exception", ex);
                break;
            case SERVER_ERROR:
            case OTHER:
                log.warn("Thrown API exception", ex);
                break;
        }
    }

    @Override
    public void destroy() {
        // Nothing to do
    }


    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
