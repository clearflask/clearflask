package com.smotana.clearflask.web.filter;

import com.google.common.annotations.VisibleForTesting;
import com.google.gson.Gson;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.ErrorResponse;
import com.smotana.clearflask.core.ServiceInjector;
import com.smotana.clearflask.web.ApiException;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ReadListener;
import javax.servlet.ServletException;
import javax.servlet.ServletInputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletRequestWrapper;
import javax.servlet.http.HttpServletResponse;
import javax.ws.rs.core.Response;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

/**
 * Bounds how much of a request body can be read into memory.
 * <p>
 * This is a servlet filter because some endpoints read the servlet request directly rather than through Jersey.
 */
public class RequestBodyLimitFilter implements Filter {

    public interface Config {
        /**
         * Applies to anything not listed below. The largest legitimate body is a project config, which has to fit
         * in a 400KB DynamoDB item.
         */
        @DefaultValue("2097152")
        long maxBytes();

        /**
         * Integration webhooks; the sender decides how much to include.
         */
        @DefaultValue("5242880")
        long maxWebhookBytes();

        /**
         * CSV import by a project admin
         */
        @DefaultValue("52428800")
        long maxImportBytes();
    }

    private static final Pattern WEBHOOK_PATH = Pattern.compile("^/api/v1/webhook/(github|gitlab|jira|slack)(/.*)?$");
    private static final Pattern IMPORT_PATH = Pattern.compile("^/api/v1/project/[^/;]+/admin/import/post/?$");
    /** Bounded by ContentResource */
    private static final Pattern UPLOAD_PATH = Pattern.compile("^/api/v1/project/[^/;]+/(content/upload|profilepic/upload|admin/content/uploadAs|admin/profilepic/uploadAs)/?$");

    private static final String TOO_LARGE_MESSAGE = "Request is too large";

    @Inject
    private Config config;
    @Inject
    private Gson gson;

    @Override
    public void init(FilterConfig filterConfig) throws ServletException {
        ServiceInjector.INSTANCE.get().injectMembers(this);
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain filterChain) throws IOException, ServletException {
        HttpServletRequest httpRequest = (HttpServletRequest) request;
        long contentLength = httpRequest.getContentLengthLong();
        if (contentLength == 0 || (contentLength < 0 && httpRequest.getHeader("transfer-encoding") == null)) {
            // No body
            filterChain.doFilter(request, response);
            return;
        }

        long maxBytes = maxBytes(httpRequest.getRequestURI().substring(httpRequest.getContextPath().length()));
        if (contentLength > maxBytes) {
            HttpServletResponse httpResponse = (HttpServletResponse) response;
            httpResponse.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            httpResponse.setContentType("application/json");
            httpResponse.setCharacterEncoding("UTF-8");
            httpResponse.getWriter().print(gson.toJson(new ErrorResponse(TOO_LARGE_MESSAGE)));
            return;
        }
        filterChain.doFilter(new LimitedRequest(httpRequest, maxBytes), response);
    }

    @VisibleForTesting
    long maxBytes(String path) {
        if (UPLOAD_PATH.matcher(path).matches()) {
            return Long.MAX_VALUE;
        } else if (IMPORT_PATH.matcher(path).matches()) {
            return config.maxImportBytes();
        } else if (WEBHOOK_PATH.matcher(path).matches()) {
            return config.maxWebhookBytes();
        } else {
            return config.maxBytes();
        }
    }

    @Override
    public void destroy() {
        // Nothing to do
    }

    private static class LimitedRequest extends HttpServletRequestWrapper {
        private final long maxBytes;
        private LimitedInputStream inputStream;
        private BufferedReader reader;

        private LimitedRequest(HttpServletRequest request, long maxBytes) {
            super(request);
            this.maxBytes = maxBytes;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (inputStream == null) {
                inputStream = new LimitedInputStream(super.getInputStream(), maxBytes);
            }
            return inputStream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            if (reader == null) {
                String encoding = getCharacterEncoding();
                reader = new BufferedReader(encoding == null
                        ? new InputStreamReader(getInputStream(), StandardCharsets.ISO_8859_1)
                        : new InputStreamReader(getInputStream(), encoding));
            }
            return reader;
        }
    }

    private static class LimitedInputStream extends ServletInputStream {
        private final ServletInputStream delegate;
        private long remaining;

        private LimitedInputStream(ServletInputStream delegate, long maxBytes) {
            this.delegate = delegate;
            this.remaining = maxBytes;
        }

        @Override
        public int read() throws IOException {
            int b = delegate.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int read = delegate.read(b, off, len);
            if (read > 0) {
                count(read);
            }
            return read;
        }

        private void count(int read) {
            remaining -= read;
            if (remaining < 0) {
                // Unchecked on purpose, readers treat an IOException as malformed input or a disconnected client
                throw new ApiException(Response.Status.REQUEST_ENTITY_TOO_LARGE, TOO_LARGE_MESSAGE);
            }
        }

        @Override
        public int available() throws IOException {
            return delegate.available();
        }

        @Override
        public void close() throws IOException {
            delegate.close();
        }

        @Override
        public boolean isFinished() {
            return delegate.isFinished();
        }

        @Override
        public boolean isReady() {
            return delegate.isReady();
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            delegate.setReadListener(readListener);
        }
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
