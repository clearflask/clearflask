package com.smotana.clearflask.web.filter;

import com.google.gson.Gson;
import com.smotana.clearflask.web.ApiExceptionMapper;
import com.smotana.clearflask.web.GsonMessageBody;
import org.glassfish.grizzly.http.server.HttpServer;
import org.glassfish.grizzly.http.server.NetworkListener;
import org.glassfish.grizzly.servlet.FilterRegistration;
import org.glassfish.grizzly.servlet.WebappContext;
import org.glassfish.jersey.server.ResourceConfig;
import org.glassfish.jersey.servlet.ServletContainer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.ws.rs.Consumes;
import javax.ws.rs.GET;
import javax.ws.rs.POST;
import javax.ws.rs.Path;
import javax.ws.rs.core.Context;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.*;

/** Runs the filter in front of Jersey in a servlet container. */
public class RequestBodyLimitFilterTest {

    private static final int MAX = 1000;
    private static final int MAX_WEBHOOK = 2000;
    private static final int MAX_IMPORT = 3000;

    private HttpServer server;
    private RequestBodyLimitFilter filter;

    public static class Payload {
        String value;
    }

    @Path("/v1")
    public static class Resource {
        @GET
        @Path("get")
        public String get() {
            return "ok";
        }

        @POST
        @Path("json")
        @Consumes("application/json")
        public String json(Payload payload) {
            return String.valueOf(payload.value.length());
        }

        @POST
        @Path("webhook/github")
        public String webhook(String payload) {
            return String.valueOf(payload.length());
        }

        @POST
        @Path("webhook/stripe")
        public String servletRequest(@Context HttpServletRequest request) throws IOException {
            return String.valueOf(request.getInputStream().readAllBytes().length);
        }

        @POST
        @Path("project/{projectId}/admin/import/post")
        public String projectImport(InputStream body) throws IOException {
            return String.valueOf(body.readAllBytes().length);
        }

        @POST
        @Path("project/{projectId}/content/upload")
        public String upload(InputStream body) throws IOException {
            return String.valueOf(body.readAllBytes().length);
        }
    }

    @Before
    public void setup() throws Exception {
        RequestBodyLimitFilter.Config config = mock(RequestBodyLimitFilter.Config.class);
        when(config.maxBytes()).thenReturn((long) MAX);
        when(config.maxWebhookBytes()).thenReturn((long) MAX_WEBHOOK);
        when(config.maxImportBytes()).thenReturn((long) MAX_IMPORT);
        filter = new RequestBodyLimitFilter() {
            @Override
            public void init(FilterConfig filterConfig) throws ServletException {
                // Injected below
            }
        };
        inject(RequestBodyLimitFilter.class, filter, "config", config);
        inject(RequestBodyLimitFilter.class, filter, "gson", new Gson());

        // The constructor needs the application's injector
        GsonMessageBody gsonMessageBody = mock(GsonMessageBody.class, CALLS_REAL_METHODS);
        inject(GsonMessageBody.class, gsonMessageBody, "gson", new Gson());

        WebappContext context = new WebappContext("test", "");
        FilterRegistration registration = context.addFilter("limit", filter);
        registration.addMappingForUrlPatterns(null, "/*");
        context.addServlet("api", new ServletContainer(new ResourceConfig(Resource.class)
                .register(gsonMessageBody)
                .register(ApiExceptionMapper.class))).addMapping("/api/*");
        server = new HttpServer();
        server.addListener(new NetworkListener("test", "127.0.0.1", 0));
        context.deploy(server);
        server.start();
    }

    @After
    public void teardown() {
        server.shutdownNow();
    }

    @Test
    public void jsonBody() throws Exception {
        String prefix = "{\"value\":\"";
        String suffix = "\"}";
        int overhead = prefix.length() + suffix.length();
        String largest = prefix + "a".repeat(MAX - overhead) + suffix;
        String tooLarge = prefix + "a".repeat(MAX - overhead + 1) + suffix;
        for (boolean chunked : new boolean[]{false, true}) {
            assertResponse(200, String.valueOf(MAX - overhead), post("json", largest, chunked));
            assertTooLarge(post("json", tooLarge, chunked));
        }
    }

    @Test
    public void malformedJsonIsRefusedWithoutRepeatingIt() throws Exception {
        for (String body : new String[]{"{\"" + "a".repeat(MAX / 2) + "\":", "{\"value\":\"a\"} {", "[]", "{\"value\":{}}"}) {
            HttpResponse<String> response = post("json", body, false);
            assertEquals(body, 400, response.statusCode());
            assertTrue(response.body(), response.body().contains("Malformed JSON"));
            assertFalse(response.body(), response.body().contains("aaaa"));
        }
    }

    @Test
    public void missingBodyIsRefused() throws Exception {
        for (HttpResponse<String> response : List.of(
                post("json", "", false),
                post("json", "null", false),
                send(HttpRequest.newBuilder(uri("json")).POST(BodyPublishers.noBody())))) {
            assertEquals(400, response.statusCode());
            assertTrue(response.body(), response.body().contains("Request body is required"));
        }
    }

    @Test
    public void bodyReadFromServletRequest() throws Exception {
        for (boolean chunked : new boolean[]{false, true}) {
            assertResponse(200, String.valueOf(MAX), post("webhook/stripe", "a".repeat(MAX), chunked));
            assertTooLarge(post("webhook/stripe", "a".repeat(MAX + 1), chunked));
        }
    }

    @Test
    public void endpointsWithTheirOwnLimit() throws Exception {
        for (boolean chunked : new boolean[]{false, true}) {
            assertResponse(200, String.valueOf(MAX_WEBHOOK), post("webhook/github", "a".repeat(MAX_WEBHOOK), chunked));
            assertTooLarge(post("webhook/github", "a".repeat(MAX_WEBHOOK + 1), chunked));
            assertResponse(200, String.valueOf(MAX_IMPORT), post("project/p/admin/import/post", "a".repeat(MAX_IMPORT), chunked));
            assertTooLarge(post("project/p/admin/import/post", "a".repeat(MAX_IMPORT + 1), chunked));
            assertResponse(200, "100000", post("project/p/content/upload", "a".repeat(100_000), chunked));
        }
    }

    @Test
    public void requestWithoutBody() throws Exception {
        assertResponse(200, "ok", send(HttpRequest.newBuilder(uri("get")).GET()));
    }

    @Test
    public void unusualPathsGetTheDefaultLimit() {
        assertEquals(MAX, filter.maxBytes("/api/v1/admin/account/login;/content/upload"));
        assertEquals(MAX, filter.maxBytes("/api/v1/project/p/content/upload/other"));
        assertEquals(MAX, filter.maxBytes("/api/v1/webhook/githubber"));
    }

    private void assertTooLarge(HttpResponse<String> response) {
        assertEquals(413, response.statusCode());
        assertTrue(response.body(), response.body().contains("Request is too large"));
    }

    private void assertResponse(int status, String body, HttpResponse<String> response) {
        assertEquals(status, response.statusCode());
        assertEquals(body, response.body());
    }

    private HttpResponse<String> post(String path, String body, boolean chunked) throws Exception {
        return send(HttpRequest.newBuilder(uri(path))
                .header("Content-Type", "application/json")
                .POST(chunked
                        ? BodyPublishers.fromPublisher(BodyPublishers.ofString(body))
                        : BodyPublishers.ofString(body)));
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
                .send(request.build(), BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://127.0.0.1:" + server.getListener("test").getPort() + "/api/v1/" + path);
    }

    private static void inject(Class<?> clazz, Object target, String name, Object value) throws Exception {
        Field field = clazz.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
