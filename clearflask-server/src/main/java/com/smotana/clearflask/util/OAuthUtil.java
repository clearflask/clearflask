// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.util;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonIOException;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonSyntaxException;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPathException;
import com.smotana.clearflask.store.impl.DynamoElasticUserStore;
import com.smotana.clearflask.web.ApiException;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;
import org.apache.http.client.entity.UrlEncodedFormEntity;
import org.apache.http.client.methods.CloseableHttpResponse;
import org.apache.http.client.methods.HttpGet;
import org.apache.http.client.methods.HttpPost;
import org.apache.http.impl.client.CloseableHttpClient;
import org.apache.http.message.BasicNameValuePair;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;
import java.util.regex.Pattern;

@Slf4j
public class OAuthUtil {

    private static final Pattern VERIFIED_FILTER_PATTERN = Pattern.compile("@\\.(verified|email_verified|verified_email)\\s*==\\s*true\\b");

    @Value
    public static class OAuthResult {
        String guid;
        Optional<String> nameOpt;
        Optional<String> emailOpt;
        /** Whether the provider vouches that the user owns the email, false if unknown */
        boolean emailVerified;
    }

    public static Optional<OAuthResult> fetch(
            OutboundUrlGuard outboundUrlGuard,
            Gson gson,
            String projectId,
            String redirectUrl,
            String tokenUrl,
            String userProfileUrl,
            String guidJsonPath,
            Optional<String> nameJsonPathOpt,
            Optional<String> emailUrlOpt,
            Optional<String> emailJsonPathOpt,
            String clientId,
            String clientSecret,
            String code) {
        // All three URLs are project-admin controlled: refuse anything that is not a public https endpoint, otherwise
        // this is a server-side request forgery into the internal network with the response read back via JsonPath.
        try {
            outboundUrlGuard.validate(tokenUrl, "OAuth token URL");
            outboundUrlGuard.validate(userProfileUrl, "OAuth user profile URL");
            emailUrlOpt.ifPresent(emailUrl -> outboundUrlGuard.validate(emailUrl, "OAuth email URL"));
        } catch (ApiException ex) {
            log.warn("OAuth provider URL rejected for projectId {}: {}", projectId, ex.getMessage());
            return Optional.empty();
        }
        try (CloseableHttpClient client = outboundUrlGuard.newClientBuilder().build();
             OutboundUrlGuard.Deadline deadline = outboundUrlGuard.startDeadline()) {
            HttpPost reqAuthorize = new HttpPost(tokenUrl);
            reqAuthorize.setHeader("Accept", "application/json");
            reqAuthorize.setEntity(new UrlEncodedFormEntity(ImmutableList.of(
                    new BasicNameValuePair("grant_type", "authorization_code"),
                    new BasicNameValuePair("client_id", clientId),
                    new BasicNameValuePair("client_secret", clientSecret),
                    new BasicNameValuePair("redirect_uri", redirectUrl),
                    new BasicNameValuePair("code", code)),
                    Charsets.UTF_8));
            DynamoElasticUserStore.OAuthAuthorizationResponse oAuthAuthorizationResponse;
            try (CloseableHttpResponse res = deadline.execute(client, reqAuthorize)) {
                if (res.getStatusLine().getStatusCode() < 200
                        || res.getStatusLine().getStatusCode() > 299) {
                    log.debug("OAuth provider failed authorization, projectId {} url {} response status {}",
                            projectId, reqAuthorize.getURI(), res.getStatusLine().getStatusCode());
                    return Optional.empty();
                }
                try {
                    oAuthAuthorizationResponse = gson.fromJson(outboundUrlGuard.readBodyBounded(res), DynamoElasticUserStore.OAuthAuthorizationResponse.class);
                } catch (JsonSyntaxException | JsonIOException | IllegalArgumentException ex) {
                    log.warn("OAuth provider authorization response cannot parse, projectId {} url {} response status {}",
                            projectId, reqAuthorize.getURI(), res.getStatusLine().getStatusCode(), ex);
                    return Optional.empty();
                }
            } catch (IOException ex) {
                log.warn("OAuth provider failed authorizing, projectId {} url {}",
                        projectId, reqAuthorize.getURI(), ex);
                return Optional.empty();
            }

            HttpGet reqProfile = createApiRequest(userProfileUrl, clientId, oAuthAuthorizationResponse.getAccessToken());
            String profileResponse;
            try (CloseableHttpResponse res = deadline.execute(client, reqProfile)) {
                if (res.getStatusLine().getStatusCode() < 200
                        || res.getStatusLine().getStatusCode() > 299) {
                    log.debug("OAuth provider failed profile fetch, projectId {} url {} response status {}",
                            projectId, reqProfile.getURI(), res.getStatusLine().getStatusCode());
                    return Optional.empty();
                }
                profileResponse = outboundUrlGuard.readBodyBounded(res);
                log.trace("OAuth profile url {} returned {} chars for projectId {}",
                        reqProfile.getURI(), profileResponse.length(), projectId);
            } catch (IOException ex) {
                log.debug("OAuth provider failed fetching profile, projectId {} url {}",
                        projectId, reqProfile.getURI(), ex);
                return Optional.empty();
            }

            String emailResponse;
            if (emailUrlOpt.isPresent() && !emailUrlOpt.get().equals(userProfileUrl)) {
                HttpGet reqEmail = createApiRequest(emailUrlOpt.get(), clientId, oAuthAuthorizationResponse.getAccessToken());
                try (CloseableHttpResponse res = deadline.execute(client, reqEmail)) {
                    if (res.getStatusLine().getStatusCode() < 200
                            || res.getStatusLine().getStatusCode() > 299) {
                        log.debug("OAuth provider failed email fetch, projectId {} url {} response status {}",
                                projectId, reqEmail.getURI(), res.getStatusLine().getStatusCode());
                        return Optional.empty();
                    }
                    emailResponse = outboundUrlGuard.readBodyBounded(res);
                    log.trace("OAuth email url {} returned {} chars for projectId {}",
                            emailUrlOpt.get(), emailResponse.length(), projectId);
                } catch (IOException ex) {
                    log.debug("OAuth provider failed fetching email, projectId {} url {}",
                            projectId, reqEmail.getURI(), ex);
                    return Optional.empty();
                }
            } else {
                emailResponse = profileResponse;
            }

            try {
                JsonPathUtil.Document profile = JsonPathUtil.parse(profileResponse);
                Optional<String> guidOpt = profile.findFirstAsString(guidJsonPath);
                if (guidOpt.isEmpty()) {
                    log.debug("OAuth provider failed parsing guid from profile, projectId {} url {} jsonPath {}",
                            projectId, reqProfile.getURI(), guidJsonPath);
                    return Optional.empty();
                }
                Optional<String> nameOpt = nameJsonPathOpt.flatMap(profile::findFirstAsString);
                Optional<String> emailOpt = emailJsonPathOpt.flatMap(jsonPath ->
                        (emailResponse.equals(profileResponse) ? profile : JsonPathUtil.parse(emailResponse))
                                .findFirstAsString(jsonPath));
                boolean emailVerified = emailOpt.isPresent()
                        && isEmailVerified(emailUrlOpt.orElse(userProfileUrl), emailJsonPathOpt.get(), emailResponse);
                return Optional.of(new OAuthResult(guidOpt.get(), nameOpt, emailOpt, emailVerified));
            } catch (InvalidPathException ex) {
                if (LogUtil.rateLimitAllowLog("oauth-invalid-jsonpath-" + projectId)) {
                    log.warn("OAuth provider has an invalid path configured, projectId {}: {}", projectId, ex.getMessage());
                }
                return Optional.empty();
            } catch (JsonPathException ex) {
                log.debug("OAuth provider failed parsing profile, projectId {} url {}",
                        projectId, reqProfile.getURI(), ex);
                return Optional.empty();
            }
        } catch (IOException ex) {
            log.warn("OAuth provider failed, projectId {}",
                    projectId, ex);
            return Optional.empty();
        }
    }

    @VisibleForTesting
    static HttpGet createApiRequest(String url, String clientId, String accessToken) {
        HttpGet request = new HttpGet(url);
        request.addHeader("Authorization", "Bearer " + accessToken);
        request.setHeader("Accept", "application/json");
        // Twitch refuses requests that do not name the application the token was issued to
        if ("api.twitch.tv".equalsIgnoreCase(request.getURI().getHost())) {
            request.setHeader("Client-Id", clientId);
        }
        return request;
    }

    /**
     * Whether the email extracted from the response is one the provider confirmed the user owns. Several providers
     * return whatever address the user or their directory admin typed in, so anything not recognized is unverified.
     */
    @VisibleForTesting
    static boolean isEmailVerified(String emailSourceUrl, String emailJsonPath, String emailResponse) {
        // The path itself only selects verified emails, e.g. GitHub
        if (VERIFIED_FILTER_PATTERN.matcher(emailJsonPath).find()) {
            return true;
        }

        String host;
        JsonObject json;
        try {
            host = Strings.nullToEmpty(URI.create(emailSourceUrl.trim()).getHost()).toLowerCase();
            JsonElement element = JsonParser.parseString(emailResponse);
            if (!element.isJsonObject()) {
                return false;
            }
            json = element.getAsJsonObject();
        } catch (IllegalArgumentException | JsonParseException ex) {
            return false;
        }

        // Twitch documents this field as the user's verified email and leaves it out otherwise
        if ("api.twitch.tv".equals(host)) {
            return "data[0].email".equals(emailJsonPath);
        }

        // The claims below describe the top level email only
        if (!"email".equals(emailJsonPath) && !"$.email".equals(emailJsonPath)) {
            return false;
        }
        if (isTrue(json.get("email_verified")) || isTrue(json.get("verified_email"))) {
            return true;
        }
        switch (host) {
            case "discord.com":
            case "discordapp.com":
                return isTrue(json.get("verified"));
            case "gitlab.com":
                return json.has("confirmed_at") && !json.get("confirmed_at").isJsonNull();
            default:
                return false;
        }
    }

    private static boolean isTrue(JsonElement element) {
        // Some OpenID providers send the claim as a string
        return element != null && element.isJsonPrimitive() && "true".equals(element.getAsString());
    }

    /**
     * Some providers, GitHub among them, answer a bad, expired or already used authorization code
     * with HTTP 200 and an error in the body rather than an error status, so the body has to be
     * inspected to notice it. Returns the provider's own description of the error, if any.
     */
    public static Optional<String> parseError(String responseBody) {
        try {
            JsonObject json = JsonParser.parseString(responseBody).getAsJsonObject();
            if (!json.has("error")) {
                return Optional.empty();
            }
            JsonElement description = json.get("error_description");
            return Optional.of(description != null && description.isJsonPrimitive()
                    ? description.getAsString()
                    : json.get("error").getAsString());
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }
}
