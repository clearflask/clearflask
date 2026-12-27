// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.testutil;

import com.google.common.base.Splitter;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.stripe.Stripe;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import lombok.Value;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * The few Stripe endpoints that billing uses, including replay of responses, also failed ones, to requests that repeat an
 * idempotency key.
 */
public class FakeStripe implements AutoCloseable {

    @Value
    public static class Request {
        String method;
        String path;
        Map<String, String> params;
    }

    public final List<Request> requests = new CopyOnWriteArrayList<>();
    public final Map<String, JsonObject> subscriptions = new LinkedHashMap<>();
    public final Map<String, JsonObject> sessions = new LinkedHashMap<>();
    public final Map<String, JsonObject> invoices = new LinkedHashMap<>();
    public final Map<String, JsonObject> prices = new LinkedHashMap<>();
    public final Map<String, String> paymentIntentStatuses = new ConcurrentHashMap<>();
    private final Map<String, JsonObject> customers = new LinkedHashMap<>();
    private final Map<String, String> replays = new ConcurrentHashMap<>();
    private final Set<String> failedKeys = ConcurrentHashMap.newKeySet();
    private final HttpServer server;
    private final String prevApiBase = Stripe.getApiBase();
    private final String prevApiKey = Stripe.apiKey;
    /** Fails requests that start with this method and path */
    public volatile String failOn = null;
    /** Error returned for {@link #failOn} instead of a server error */
    public volatile String failWith = null;
    public volatile int failStatus = 404;
    /** Products and prices are listed one per page, and any page after the first fails */
    public volatile boolean failNextPages = false;
    /** Resuming leaves the subscription paused with an open invoice of this id */
    public volatile String unpaidInvoiceOnResume = null;
    public final Map<String, List<String>> attachedPaymentMethods = new ConcurrentHashMap<>();

    public FakeStripe() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        for (String planId : List.of("cloud-monthly2", "cloud-yearly", "selfhost-monthly2")) {
            addPrice("price_" + planId, planId, 2900, 0);
        }
        Stripe.apiKey = "sk_test_fake";
        Stripe.overrideApiBase("http://127.0.0.1:" + server.getAddress().getPort());
    }

    @Override
    public void close() {
        server.stop(0);
        Stripe.overrideApiBase(prevApiBase);
        Stripe.apiKey = prevApiKey;
    }

    public JsonObject addPrice(String id, String planId, long amount, long created) {
        JsonObject metadata = new JsonObject();
        metadata.addProperty("clearflask_plan_id", planId);
        JsonObject recurring = new JsonObject();
        recurring.addProperty("interval", "month");
        JsonObject price = new JsonObject();
        price.addProperty("id", id);
        price.addProperty("object", "price");
        price.addProperty("active", true);
        price.addProperty("unit_amount", amount);
        price.addProperty("created", created);
        price.add("recurring", recurring);
        price.add("metadata", metadata);
        prices.put(id, price);
        return price;
    }

    public JsonObject addSubscription(String id, String customerId, String accountId, String planId, String status, long created) {
        JsonObject price = new JsonObject();
        price.addProperty("id", "price_" + planId);
        price.addProperty("object", "price");
        JsonObject item = new JsonObject();
        item.addProperty("id", "si_" + id);
        item.addProperty("object", "subscription_item");
        item.add("price", price);
        JsonObject metadata = new JsonObject();
        metadata.addProperty("clearflask_account_id", accountId);
        metadata.addProperty("clearflask_plan_id", planId);
        JsonObject sub = new JsonObject();
        sub.addProperty("id", id);
        sub.addProperty("object", "subscription");
        sub.addProperty("customer", customerId);
        sub.addProperty("status", status);
        sub.addProperty("created", created);
        sub.addProperty("cancel_at_period_end", false);
        sub.add("metadata", metadata);
        sub.add("items", list(List.of(item)));
        subscriptions.put(id, sub);
        return sub;
    }

    public void addCompletedSession(String id, String customerId, String subscriptionId, String accountId) {
        JsonObject metadata = new JsonObject();
        metadata.addProperty("clearflask_account_id", accountId);
        JsonObject session = new JsonObject();
        session.addProperty("id", id);
        session.addProperty("object", "checkout.session");
        session.addProperty("status", "complete");
        session.addProperty("customer", customerId);
        session.addProperty("subscription", subscriptionId);
        session.add("metadata", metadata);
        sessions.put(id, session);
    }

    public void setPaymentMethod(String customerId, String paymentMethodId) {
        JsonObject invoiceSettings = new JsonObject();
        invoiceSettings.addProperty("default_payment_method", paymentMethodId);
        customer(customerId).add("invoice_settings", invoiceSettings);
    }

    public JsonObject addInvoice(String id, JsonObject subscription, String status) {
        JsonObject invoice = new JsonObject();
        invoice.addProperty("id", id);
        invoice.addProperty("object", "invoice");
        invoice.addProperty("subscription", subscription.get("id").getAsString());
        invoice.addProperty("status", status);
        invoices.put(id, invoice);
        subscription.addProperty("latest_invoice", id);
        return invoice;
    }

    public JsonObject customer(String id) {
        return customers.computeIfAbsent(id, i -> {
            JsonObject customer = new JsonObject();
            customer.addProperty("id", i);
            customer.addProperty("object", "customer");
            return customer;
        });
    }

    public List<Request> requests(String method, String pathPrefix) {
        return requests.stream()
                .filter(r -> r.getMethod().equals(method) && r.getPath().startsWith(pathPrefix))
                .collect(Collectors.toList());
    }

    private synchronized void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> params = parse("GET".equals(method) ? exchange.getRequestURI().getRawQuery() : body);
        String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
        if (params.containsKey("starting_after")) {
            respond(exchange, 500, "{\"error\":{\"type\":\"api_error\",\"message\":\"failed by test\"}}");
            return;
        }
        if (failOn != null && (method + " " + path).startsWith(failOn) || key != null && failedKeys.contains(key)) {
            if (failWith != null) {
                respond(exchange, failStatus, failWith);
                return;
            }
            if (key != null) {
                failedKeys.add(key);
            }
            respond(exchange, 500, "{\"error\":{\"type\":\"api_error\",\"message\":\"failed by test\"}}");
            return;
        }
        String response = key == null ? null : replays.get(key);
        if (response == null) {
            requests.add(new Request(method, path, params));
            JsonObject result = process(method, path, params);
            if (failNextPages && "GET".equals(method) && (path.equals("/v1/products") || path.equals("/v1/prices"))) {
                JsonObject firstPage = list(List.of(result.getAsJsonArray("data").get(0).getAsJsonObject()));
                firstPage.addProperty("has_more", true);
                firstPage.addProperty("url", path);
                result = firstPage;
            }
            response = result.toString();
            if (key != null) {
                replays.put(key, response);
            }
        }
        respond(exchange, 200, response);
    }

    private JsonObject process(String method, String path, Map<String, String> params) {
        List<String> parts = Splitter.on('/').omitEmptyStrings().splitToList(path);
        String id = parts.get(parts.size() - 1);
        if (path.equals("/v1/subscriptions") && "POST".equals(method)) {
            return addSubscription("sub_new_" + (subscriptions.size() + 1), params.get("customer"),
                    params.get("metadata[clearflask_account_id]"), params.get("metadata[clearflask_plan_id]"),
                    params.containsKey("trial_period_days") ? "trialing" : "incomplete", subscriptions.size() + 1);
        } else if (path.equals("/v1/customers")) {
            return customer("cus_new_" + (customers.size() + 1));
        } else if (path.startsWith("/v1/payment_intents/")) {
            JsonObject paymentIntent = new JsonObject();
            paymentIntent.addProperty("id", id);
            paymentIntent.addProperty("object", "payment_intent");
            paymentIntent.addProperty("status", paymentIntentStatuses.get(id));
            return paymentIntent;
        } else if (path.equals("/v1/subscriptions")) {
            return list(subscriptions.values().stream()
                    .filter(s -> !params.containsKey("customer") || params.get("customer").equals(s.get("customer").getAsString()))
                    .collect(Collectors.toList()));
        } else if (path.startsWith("/v1/subscriptions/") && id.equals("resume")) {
            JsonObject sub = subscriptions.get(parts.get(parts.size() - 2));
            if (!"paused".equals(sub.get("status").getAsString())) {
                throw new IllegalStateException("Not paused");
            }
            if (unpaidInvoiceOnResume != null) {
                addInvoice(unpaidInvoiceOnResume, sub, "open");
                return sub;
            }
            sub.addProperty("status", "active");
            return sub;
        } else if (path.startsWith("/v1/invoices/") && id.equals("pay")) {
            JsonObject invoice = invoices.get(parts.get(parts.size() - 2));
            invoice.addProperty("status", "paid");
            subscriptions.get(invoice.get("subscription").getAsString()).addProperty("status", "active");
            return invoice;
        } else if (path.startsWith("/v1/invoices/")) {
            return invoices.get(id);
        } else if (path.startsWith("/v1/payment_methods/")) {
            JsonObject paymentMethod = new JsonObject();
            paymentMethod.addProperty("id", id);
            paymentMethod.addProperty("object", "payment_method");
            return paymentMethod;
        } else if (path.startsWith("/v1/subscriptions/")) {
            JsonObject sub = subscriptions.get(id);
            if ("DELETE".equals(method)) {
                sub.addProperty("status", "canceled");
                sub.addProperty("ended_at", System.currentTimeMillis() / 1000);
            } else if (params.containsKey("metadata[clearflask_overdue_cancelled]")) {
                String value = params.get("metadata[clearflask_overdue_cancelled]");
                if (value.isEmpty()) {
                    sub.getAsJsonObject("metadata").remove("clearflask_overdue_cancelled");
                } else {
                    sub.getAsJsonObject("metadata").addProperty("clearflask_overdue_cancelled", value);
                }
            } else if (params.containsKey("cancel_at_period_end")) {
                sub.addProperty("cancel_at_period_end", Boolean.parseBoolean(params.get("cancel_at_period_end")));
            } else if (params.containsKey("metadata[clearflask_plan_id]")) {
                sub.getAsJsonObject("metadata").addProperty("clearflask_plan_id", params.get("metadata[clearflask_plan_id]"));
                sub.getAsJsonObject("items").getAsJsonArray("data").get(0).getAsJsonObject().getAsJsonObject("price")
                        .addProperty("id", params.get("items[0][price]"));
            }
            return sub;
        } else if (path.startsWith("/v1/customers/") && id.equals("payment_methods")) {
            return list(attachedPaymentMethods.getOrDefault(parts.get(parts.size() - 2), List.of()).stream().map(paymentMethodId -> {
                JsonObject paymentMethod = new JsonObject();
                paymentMethod.addProperty("id", paymentMethodId);
                paymentMethod.addProperty("object", "payment_method");
                return paymentMethod;
            }).collect(Collectors.toList()));
        } else if (path.startsWith("/v1/customers/")) {
            JsonObject customer = customer(id);
            if (params.containsKey("balance")) {
                customer.addProperty("balance", Long.parseLong(params.get("balance")));
            }
            if (params.containsKey("invoice_settings[default_payment_method]")) {
                setPaymentMethod(id, params.get("invoice_settings[default_payment_method]"));
            }
            return customer;
        } else if (path.equals("/v1/products")) {
            return list(prices.values().stream()
                    .map(price -> price.getAsJsonObject("metadata").get("clearflask_plan_id").getAsString())
                    .distinct()
                    .map(planId -> {
                        JsonObject metadata = new JsonObject();
                        metadata.addProperty("clearflask_plan_id", planId);
                        JsonObject product = new JsonObject();
                        product.addProperty("id", "prod_" + planId);
                        product.addProperty("object", "product");
                        product.add("metadata", metadata);
                        return product;
                    }).collect(Collectors.toList()));
        } else if (path.equals("/v1/prices") && "POST".equals(method)) {
            JsonObject price = addPrice("price_new_" + (prices.size() + 1), params.get("metadata[clearflask_plan_id]"),
                    Long.parseLong(params.get("unit_amount")), prices.size() + 1);
            price.getAsJsonObject("recurring").addProperty("interval", params.get("recurring[interval]"));
            return price;
        } else if (path.equals("/v1/prices")) {
            // Newest first
            return list(prices.values().stream()
                    .filter(price -> price.get("active").getAsBoolean())
                    .sorted((a, b) -> Long.compare(b.get("created").getAsLong(), a.get("created").getAsLong()))
                    .collect(Collectors.toList()));
        } else if (path.startsWith("/v1/prices/")) {
            JsonObject price = prices.get(id);
            if (params.containsKey("active")) {
                price.addProperty("active", Boolean.parseBoolean(params.get("active")));
            }
            return price;
        } else if (path.equals("/v1/checkout/sessions")) {
            JsonObject session = new JsonObject();
            String sessionId = "cs_" + (sessions.size() + 1);
            session.addProperty("id", sessionId);
            session.addProperty("object", "checkout.session");
            session.addProperty("status", "open");
            session.addProperty("url", "https://checkout.example/" + sessionId);
            sessions.put(sessionId, session);
            return session;
        } else if (path.startsWith("/v1/checkout/sessions/")) {
            return sessions.get(id);
        }
        throw new IllegalStateException("Not supported: " + method + " " + path);
    }

    private static JsonObject list(Iterable<JsonObject> items) {
        JsonArray data = new JsonArray();
        items.forEach(data::add);
        JsonObject list = new JsonObject();
        list.addProperty("object", "list");
        list.addProperty("has_more", false);
        list.addProperty("url", "/v1/list");
        list.add("data", data);
        return list;
    }

    private static Map<String, String> parse(String encoded) {
        Map<String, String> params = new LinkedHashMap<>();
        if (encoded != null && !encoded.isEmpty()) {
            for (String pair : encoded.split("&")) {
                String[] kv = pair.split("=", 2);
                params.put(URLDecoder.decode(kv[0], StandardCharsets.UTF_8),
                        URLDecoder.decode(kv.length > 1 ? kv[1] : "", StandardCharsets.UTF_8));
            }
        }
        return params;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
