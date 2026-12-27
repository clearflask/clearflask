// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.annotations.VisibleForTesting;
import com.google.common.base.CharMatcher;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableSet;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Sets;
import com.google.common.hash.Hashing;
import com.google.common.net.InternetDomainName;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.core.ServiceInjector.Environment;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.ContentStore.ContentUrl;
import com.smotana.clearflask.util.EmailUtil;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.Application;
import lombok.extern.slf4j.Slf4j;
import org.owasp.html.*;
import org.xbill.DNS.*;

import javax.annotation.Nullable;
import javax.ws.rs.core.Response;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static javax.ws.rs.core.Response.Status.BAD_REQUEST;
import static javax.ws.rs.core.Response.Status.INTERNAL_SERVER_ERROR;

@Slf4j
@Singleton
public class Sanitizer {
    private static final PolicyFactory HtmlToPlaintextPolicyFactory = new HtmlPolicyBuilder().toFactory();

    public interface Config {
        @DefaultValue(value = "www,admin,smotana,clearflask,veruv,mail,email,remote,blog,server,ns1,ns2,smtp,secure,vpn,m,shop,portal,support,dev,news,kaui,killbill,kibana,feedback,docs,documentation,release,api,domain,cname,sni,upload,product", innerType = String.class)
        Set<String> reservedSubdomains();

        @DefaultValue("false")
        boolean skipCheckForAllDomains();

        @DefaultValue(value = "", innerType = String.class)
        Set<String> skipCheckForDomains();

        @DefaultValue(value = "clearflask.com,localhost", innerType = String.class)
        Set<String> reservedDomains();

        @DefaultValue("sni.clearflask.com")
        String sniDomain();

        @DefaultValue("true")
        boolean htmlSanitizerEnabled();

        @DefaultValue("<p style=\"color: #e60000;\">Cannot display corrupted message</p>")
        String htmlSanitizerInvalidHtmlMessage();
    }

    @Inject
    private Config config;
    @Inject
    private Application.Config configApp;
    @Inject
    private Environment env;
    @Inject
    private ContentStore contentStore;

    /**
     * If changed, also change in PostCreateForm.tsx
     */
    public static final long POST_TITLE_MAX_LENGTH = 100;
    public static final long CONTENT_MAX_LENGTH = 10_000;
    /** Fits imported descriptions, which are longer than what users may post and grow when converted to HTML */
    public static final long CONTENT_ADMIN_EDIT_MAX_LENGTH = 60_000;
    public static final long NAME_MAX_LENGTH = 30;
    /** Longest that can receive mail */
    public static final int EMAIL_MAX_LENGTH = 254;
    /** Names from single sign-on and integrations are cut rather than rejected, and may be longer than what can be typed in */
    public static final int NAME_STORED_MAX_LENGTH = 100;
    /** Responses saved before their length was limited to CONTENT_MAX_LENGTH are cut when displayed */
    private static final int RESPONSE_STORED_MAX_LENGTH = 50_000;
    /**
     * Total length of signed image links within one content. A signature may be thousands of characters long, while the
     * link it is made from is short.
     */
    private static final int SIGNED_URLS_MAX_LENGTH = 50_000;
    /** Same, within all contents of one response */
    private static final int SIGNED_URLS_RESPONSE_MAX_LENGTH = 1_000_000;
    public static final int ID_MAX_LENGTH = 255;
    private static final int POST_TAGS_MAX = 200;
    private static final int POST_LINKS_MAX = 50;
    private static final int SEARCH_FILTER_IDS_MAX = 500;
    private static final int SEARCH_EXCLUDE_IDS_MAX = 5_000;
    public static final long NOTIFY_TITLE_MAX_LENGTH = 100;
    public static final long NOTIFY_BODY_MAX_LENGTH = 2_000;
    private static final long PIC_MAX_LENGTH = 50;
    /** Uploaded pictures are stored with their presigned URL, which includes a session token of a few thousand characters */
    private static final long PIC_URL_MAX_LENGTH = 4096;
    private static final Pattern EXTERNAL_URL_PATTERN = Pattern.compile("https?://[^\\s/]\\S*", Pattern.CASE_INSENSITIVE);
    private static final long PUSH_TOKEN_MAX_LENGTH = 4096;
    /**
     * If changed, also change in api-project.yaml
     */
    private static final long SUBDOMAIN_MIN_LENGTH = 1;
    /**
     * If changed, also change in api-project.yaml
     */
    private static final long SUBDOMAIN_MAX_LENGTH = 30;
    /**
     * If changed, also change in api-project.yaml
     */
    private static final String SUBDOMAIN_REGEX = "^[a-z0-9](?:[a-z0-9\\-]*[a-z0-9])?$";
    private static final long SEARCH_TEXT_MAX_LENGTH = 200;
    /** Ends at characters and entities that delimit a URL within HTML, CSS, JS or Liquid */
    private static final Pattern EMBEDDED_URL_PATTERN = Pattern.compile("https?://(?:(?!&(?:quot|apos|#39|lt|gt);)[^\\s\"'`<>(){}|\\\\^])++");
    private static final Pattern IMG_SRC_PATTERN = Pattern.compile("(\\ssrc\\s*+=\\s*+[\"'])([^\"'<>\\s]++)");
    private static final Pattern WEB_URL_PATTERN = Pattern.compile("https?://", Pattern.CASE_INSENSITIVE);
    private static final Pattern ABSOLUTE_URL_PATTERN = Pattern.compile("https?://|mailto:|tel:", Pattern.CASE_INSENSITIVE);
    private static final ImmutableSet<String> REPLACED_ELEMENTS = ImmutableSet.of("p", "h1", "h5", "h6");
    private static final Pattern IS_NUMERIC_PATTERN = Pattern.compile("^[0-9]+$");

    private Predicate<String> subdomainPredicate;
    private PolicyFactory richHtmlPolicyFactory;
    /** Only set by {@link #forList} */
    private AtomicInteger listSignedUrlsLength;

    @Inject
    private void setup() {
        subdomainPredicate = Pattern.compile(SUBDOMAIN_REGEX).asMatchPredicate();
        richHtmlPolicyFactory = new HtmlPolicyBuilder()
                .allowAttributes("class").matching(Pattern.compile("ql-indent-[0-9]")).onElements("li", "blockquote")
                .allowAttributes("class").matching(false, "ql-syntax").onElements("pre")
                .allowAttributes("spellcheck").matching(false, "false").onElements("pre")
                .allowAttributes("data-checked").matching(false, "true", "false").onElements("ul")

                // Links
                .allowAttributes("src", "width", "align").onElements("img")
                // Links
                .allowAttributes("href").onElements("a")
                // If changed, also change in quill-format-link.ts
                .allowAttributes("target").matching((String elementName, String attributeName, String value) -> "_blank").onElements("a")
                .allowAttributes("rel").matching((String elementName, String attributeName, String value) -> "" /* Will be set by requireRelsOnLinks */).onElements("a")
                .allowElements((elementName, attrs) -> attrs.containsAll(ImmutableSet.of("rel", "href", "target")) ? elementName : null, "a")
                // If changed, also change in quill-format-link.ts
                .requireRelsOnLinks("noreferrer", "noopener", "ugc")
                // If changed, also change in quill-format-link.ts
                .allowUrlProtocols("https", "http", "mailto", "tel")

                // Migration from <p> to <div>
                .allowElements((elementName, attrs) -> "div", "p")
                // The editor keeps pasted headings of any level
                .allowElements((elementName, attrs) -> "h2", "h1")
                .allowElements((elementName, attrs) -> "h4", "h5", "h6")

                .allowElements("div", "br", "a", "strong", "s", "em", "u", "ul", "ol", "li", "pre", "blockquote", "h2", "h3", "h4", "img")
                .toFactory();
    }

    /**
     * Use for a single response with many posts or comments, limits the total length of signed image links within.
     */
    public Sanitizer forList() {
        Sanitizer sanitizer = new Sanitizer();
        sanitizer.config = config;
        sanitizer.configApp = configApp;
        sanitizer.env = env;
        sanitizer.contentStore = contentStore;
        sanitizer.subdomainPredicate = subdomainPredicate;
        sanitizer.richHtmlPolicyFactory = richHtmlPolicyFactory;
        sanitizer.listSignedUrlsLength = new AtomicInteger();
        return sanitizer;
    }

    public void email(String email) {
        if (email == null) {
            return;
        }
        if (!EmailUtil.isPlainAddress(email)) {
            throw new ApiException(BAD_REQUEST, "Invalid email format");
        }
        if (email.length() > EMAIL_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Email is too long, must be at most " + EMAIL_MAX_LENGTH + " characters");
        }
    }

    public String accountName(String accountName) {
        accountName = Strings.nullToEmpty(accountName).trim();
        if (Strings.isNullOrEmpty(accountName)) {
            throw new ApiException(BAD_REQUEST, "Name is required");
        }
        if (accountName.length() > NAME_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Name is too long, must be at most " + NAME_MAX_LENGTH + " characters");
        }
        return accountName;
    }

    public void userName(String userName) {
        if (userName != null && userName.length() > NAME_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Name is too long, must be at most " + NAME_MAX_LENGTH + " characters");
        }
    }

    /**
     * Only pictures uploaded by or for this user are allowed, an external URL would be loaded by everyone viewing their
     * posts. Null leaves the picture unchanged and empty clears it.
     */
    public void userPic(String projectId, String userId, String pic, String picUrl) {
        if (!isPicValid(pic)) {
            throw new ApiException(BAD_REQUEST, "Picture type is too long, must be at most " + PIC_MAX_LENGTH + " characters");
        }
        if (Strings.isNullOrEmpty(picUrl)) {
            return;
        }
        if (!isPicUrlValid(picUrl)) {
            throw new ApiException(BAD_REQUEST, "Picture URL is too long, must be at most " + PIC_URL_MAX_LENGTH + " characters");
        }
        if (contentStore.parseContentUrl(picUrl)
                .filter(contentUrl -> projectId.equals(contentUrl.getProjectId()) && userId.equals(contentUrl.getUserId()))
                .isEmpty()) {
            throw new ApiException(BAD_REQUEST, "Picture must be uploaded first");
        }
    }

    public static boolean isPicValid(String pic) {
        return pic == null || pic.length() <= PIC_MAX_LENGTH;
    }

    public static boolean isPicUrlValid(String picUrl) {
        return picUrl == null || picUrl.length() <= PIC_URL_MAX_LENGTH;
    }

    public void pushToken(String pushToken) {
        if (pushToken != null && pushToken.length() > PUSH_TOKEN_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Push token is too long, must be at most " + PUSH_TOKEN_MAX_LENGTH + " characters");
        }
    }

    /**
     * Images are sent back with the signature they were displayed with. It is not counted nor stored, as it is longer
     * than the rest of the link, expires and is added again when displayed.
     *
     * @return Content to store
     */
    public String content(String content) {
        return content(content, CONTENT_MAX_LENGTH);
    }

    public String content(String content, long maxLength) {
        String unsigned = removeImageSignatures(content);
        if (unsigned != null && unsigned.length() > maxLength) {
            throw new ApiException(BAD_REQUEST, "Content is too long, must be at most " + maxLength + " characters");
        }
        return unsigned;
    }

    private String removeImageSignatures(String html) {
        if (html == null) {
            return null;
        }
        return IMG_SRC_PATTERN.matcher(html).replaceAll(match -> {
            String url = match.group(2);
            int queryIndex = url.indexOf('?');
            // Without the HTML sanitizer, links are not signed again when displayed
            if (queryIndex == -1
                    || contentStore.parseContentUrl(url.substring(0, queryIndex)).isEmpty()
                    || !config.htmlSanitizerEnabled()) {
                return Matcher.quoteReplacement(match.group());
            }
            return Matcher.quoteReplacement(match.group(1) + url.substring(0, queryIndex));
        });
    }

    /**
     * Replaces links to images uploaded to the project in HTML returned by {@link #richHtml}.
     */
    public String replaceImages(String projectId, @Nullable String html, Function<ContentUrl, String> replacement) {
        if (html == null) {
            return null;
        }
        return IMG_SRC_PATTERN.matcher(html).replaceAll(match -> Matcher.quoteReplacement(contentStore
                .parseContentUrl(match.group(2).split("\\?", 2)[0])
                .filter(contentUrl -> projectId.equals(contentUrl.getProjectId()))
                .map(contentUrl -> match.group(1) + replacement.apply(contentUrl))
                .orElseGet(match::group)));
    }

    public void coverImg(String coverImg) {
        if (coverImg != null && coverImg.length() > PIC_URL_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Cover image URL is too long, must be at most " + PIC_URL_MAX_LENGTH + " characters");
        }
    }

    public void externalUrl(String externalUrl) {
        if (Strings.isNullOrEmpty(externalUrl)) {
            return;
        }
        if (externalUrl.length() > PIC_URL_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "External URL is too long, must be at most " + PIC_URL_MAX_LENGTH + " characters");
        }
        if (!EXTERNAL_URL_PATTERN.matcher(externalUrl).matches()) {
            throw new ApiException(BAD_REQUEST, "External URL must start with http:// or https://");
        }
    }

    public static String limitStoredName(String name) {
        return truncate(name, NAME_STORED_MAX_LENGTH);
    }

    public String limitStoredResponse(String response) {
        if (response == null || response.length() <= RESPONSE_STORED_MAX_LENGTH) {
            return response;
        }
        return truncate(removeImageSignatures(response), RESPONSE_STORED_MAX_LENGTH);
    }

    private static String truncate(String str, int maxLength) {
        if (str == null || str.length() <= maxLength) {
            return str;
        }
        return str.substring(0, Character.isHighSurrogate(str.charAt(maxLength - 1)) ? maxLength - 1 : maxLength);
    }

    public static boolean isIdValid(String id) {
        return id == null || id.length() <= ID_MAX_LENGTH;
    }

    public void id(String id) {
        if (!isIdValid(id)) {
            throw new ApiException(BAD_REQUEST, "ID is too long, must be at most " + ID_MAX_LENGTH + " characters");
        }
    }

    public void postTagIds(Collection<String> tagIds) {
        ids(tagIds, POST_TAGS_MAX, "tags");
    }

    public void postLinkIds(Collection<String> postIds) {
        ids(postIds, POST_LINKS_MAX, "linked posts");
    }

    public void searchFilterIds(Collection<String> ids) {
        ids(ids, SEARCH_FILTER_IDS_MAX, "values to filter by");
    }

    public void searchExcludeIds(Collection<String> ids) {
        ids(ids, SEARCH_EXCLUDE_IDS_MAX, "values to exclude");
    }

    private void ids(Collection<String> ids, int max, String name) {
        if (ids == null) {
            return;
        }
        if (ids.size() > max) {
            throw new ApiException(BAD_REQUEST, "Too many " + name + ", must be at most " + max);
        }
        ids.forEach(this::id);
    }

    public void postTitle(String postTitle) {
        if (postTitle == null) {
            return;
        }
        if (postTitle.isEmpty()) {
            throw new ApiException(BAD_REQUEST, "Title cannot be empty");
        }
        if (postTitle.length() > POST_TITLE_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Title is too long, must be at most " + POST_TITLE_MAX_LENGTH + " characters");
        }
    }

    public void notifySubscribers(NotifySubscribers notifySubscribers) {
        if (Strings.nullToEmpty(notifySubscribers.getTitle()).length() > NOTIFY_TITLE_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Notification title is too long, must be at most " + NOTIFY_TITLE_MAX_LENGTH + " characters");
        }
        if (Strings.nullToEmpty(notifySubscribers.getBody()).length() > NOTIFY_BODY_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Notification body is too long, must be at most " + NOTIFY_BODY_MAX_LENGTH + " characters");
        }
    }

    public void searchText(String searchText) {
        if (searchText != null && searchText.length() > SEARCH_TEXT_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Search text is too long, must be at most " + SEARCH_TEXT_MAX_LENGTH + " characters");
        }
    }

    /** Text without anything to search for must not end up deleting everything. */
    public void searchTextForDelete(String searchText) {
        if (!Strings.isNullOrEmpty(searchText) && (searchText.isBlank() || searchText.trim().isEmpty())) {
            throw new ApiException(BAD_REQUEST, "Search text is blank");
        }
    }

    public void domain(String domain, boolean isSuperAdmin) {
        if (Strings.isNullOrEmpty(domain)) {
            throw new ApiException(BAD_REQUEST, "Custom domain is empty");
        }

        // Hostnames are matched exactly as received from browsers: lowercase and without a trailing dot
        if (!domain.equals(domain.trim().toLowerCase(Locale.ROOT)) || domain.endsWith(".")) {
            throw new ApiException(BAD_REQUEST, "Custom domain must be lowercase, without spaces or a trailing dot");
        }
        if (!CharMatcher.ascii().matchesAllOf(domain)) {
            throw new ApiException(BAD_REQUEST, "Custom domain with international characters must be in its punycode form starting with 'xn--'");
        }

        if (isSuperAdmin) {
            log.debug("Skipping custom domain validation for {}, isSuperAdmin", domain);
            return;
        }

        if (env.isSelfHostLike()) {
            log.debug("Skipping custom domain validation for {}, self-hosted", domain);
            return;
        }

        if (domain.equals(configApp.domain()) || domain.endsWith("." + configApp.domain())) {
            throw new ApiException(BAD_REQUEST, "'" + domain + "' domain is reserved");
        }

        if (config.skipCheckForAllDomains()) {
            log.debug("Skipping custom domain validation for {}, skipCheckForAllDomains true", domain);
            return;
        }

        if (Optional.ofNullable(config.skipCheckForDomains()).orElse(ImmutableSet.of()).contains(domain)) {
            log.info("Skipping custom domain validation for {}, skipCheckForDomains match", domain);
            return;
        }

        if (!InternetDomainName.isValid(domain)) {
            throw new ApiException(BAD_REQUEST, "Custom domain name appears to be invalid.");
        }
        if (!InternetDomainName.from(domain).isUnderPublicSuffix()) {
            throw new ApiException(BAD_REQUEST, "Custom domain doesn't appear to have a public suffix. If this is an error, please contact support team.");
        }

        if (config.reservedDomains().contains(domain)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "'" + domain + "' domain is reserved");
        }

        Lookup lookup = null;
        try {
            lookup = new Lookup(domain, Type.CNAME);
        } catch (TextParseException ex) {
            throw new ApiException(BAD_REQUEST, "Custom domain name appears to be invalid.", ex);
        }
        org.xbill.DNS.Record[] records = Optional.ofNullable(lookup.run()).orElse(new org.xbill.DNS.Record[]{});
        switch (lookup.getResult()) {
            case Lookup.SUCCESSFUL:
                break;
            case Lookup.HOST_NOT_FOUND:
            case Lookup.TYPE_NOT_FOUND:
            case Lookup.UNRECOVERABLE:
                throw new ApiException(BAD_REQUEST, "Custom domain doesn't appear to have the correct DNS entry. Please set a CNAME record in your DNS to " + config.sniDomain());
            case Lookup.TRY_AGAIN:
                throw new ApiException(INTERNAL_SERVER_ERROR, "Failed to validate Custom Domain DNS entry");
        }
        boolean isCanonical = records.length > 0 && Arrays.stream(records)
                .allMatch(r -> r.getType() == Type.CNAME
                        && r instanceof CNAMERecord
                        && config.sniDomain().equals(((CNAMERecord) r).getTarget().toString(true)));
        if (!isCanonical) {
            throw new ApiException(BAD_REQUEST, "Custom domain doesn't appear to have the correct DNS CNAME record in your DNS to " + config.sniDomain());
        }
    }

    /**
     * Requires a DNS record tied to the account. The CNAME record is the same for every account, so it does not prove
     * ownership of a domain that another account has used before.
     */
    public void domainOwnership(String domain, String accountId, boolean isSuperAdmin) {
        if (isSuperAdmin
                || env.isSelfHostLike()
                || config.skipCheckForAllDomains()
                || Optional.ofNullable(config.skipCheckForDomains()).orElse(ImmutableSet.of()).contains(domain)) {
            log.debug("Skipping custom domain ownership validation for {}", domain);
            return;
        }

        String recordName = "_clearflask." + domain;
        String recordValue = domainOwnershipValue(domain, accountId);
        if (!lookupTxtRecords(recordName).contains(recordValue)) {
            throw new ApiException(BAD_REQUEST, "Custom domain was used before. To confirm you own it, add a TXT record in your DNS named "
                    + recordName + " with value " + recordValue + " and try again");
        }
    }

    @VisibleForTesting
    public static String domainOwnershipValue(String domain, String accountId) {
        return "clearflask-verify=" + Hashing.sha256()
                .hashString(domain + "|" + accountId, StandardCharsets.UTF_8)
                .toString().substring(0, 32);
    }

    @VisibleForTesting
    protected ImmutableSet<String> lookupTxtRecords(String name) {
        Lookup lookup;
        try {
            lookup = new Lookup(name, Type.TXT);
        } catch (TextParseException ex) {
            throw new ApiException(BAD_REQUEST, "Custom domain name appears to be invalid.", ex);
        }
        // Do not cache, otherwise a record added after a failed attempt would not be seen
        Cache cache = new Cache();
        cache.setMaxCache(0);
        cache.setMaxNCache(0);
        cache.setMaxEntries(0);
        lookup.setCache(cache);
        org.xbill.DNS.Record[] records = Optional.ofNullable(lookup.run()).orElse(new org.xbill.DNS.Record[]{});
        if (lookup.getResult() == Lookup.TRY_AGAIN) {
            throw new ApiException(INTERNAL_SERVER_ERROR, "Failed to validate Custom Domain DNS entry");
        }
        return Arrays.stream(records)
                .filter(TXTRecord.class::isInstance)
                .map(r -> String.join("", ((TXTRecord) r).getStrings()))
                .collect(ImmutableSet.toImmutableSet());
    }

    public void subdomain(String subdomain, boolean isSuperAdmin) {
        if (subdomain.length() < SUBDOMAIN_MIN_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Subdomain is too short, must be at least " + SUBDOMAIN_MIN_LENGTH + " character(s)");
        }
        if (subdomain.length() > SUBDOMAIN_MAX_LENGTH) {
            throw new ApiException(BAD_REQUEST, "Subdomain is too long, must be at most " + SUBDOMAIN_MAX_LENGTH + " characters");
        }
        if (!subdomainPredicate.test(subdomain)) {
            throw new ApiException(BAD_REQUEST, "Subdomain can only contain lowercase letters, numbers and dashes in the middle");
        }

        if (isSuperAdmin || env.isSelfHostLike()) {
            log.debug("Skipping reserved subdomain validation for {}", subdomain);
            return;
        }

        if (config.reservedSubdomains().contains(subdomain)) {
            throw new ApiException(Response.Status.BAD_REQUEST, "'" + subdomain + "' subdomain is reserved");
        }
    }

    public String richHtml(String html, String identifierType, String identifierId, String projectId, boolean silenceViolations) {
        return richHtml(html, identifierType, identifierId, projectId, false, silenceViolations);
    }

    private String richHtml(String html, String identifierType, String identifierId, String projectId, boolean isExternal, boolean silenceViolations) {
        if (!config.htmlSanitizerEnabled()) {
            return html;
        }
        StringBuilder sanitizedHtmlBuilder = new StringBuilder();

        Map<String, Set<String>> discarded = Maps.newHashMap();
        HtmlChangeListener<Map<String, Set<String>>> htmlChangeListener = new HtmlChangeListener<>() {
            @Override
            public void discardedTag(Map<String, Set<String>> discarded, String elementName) {
                discarded.putIfAbsent(elementName, Sets.newHashSet());
            }

            @Override
            public void discardedAttributes(Map<String, Set<String>> discarded, String elementName, String... attributeNames) {
                discarded.getOrDefault(elementName, Sets.newHashSet()).addAll(Arrays.asList(attributeNames));
            }
        };
        HtmlStreamRenderer renderer = HtmlStreamRenderer.create(
                sanitizedHtmlBuilder,
                badHtml -> {
                    if (LogUtil.rateLimitAllowLog("sanitizer-html-error")) {
                        log.warn("Error in HTML parsing for {} id {}: '{}'",
                                identifierType, identifierId, badHtml);
                    }
                    sanitizedHtmlBuilder.append(config.htmlSanitizerInvalidHtmlMessage());
                });
        PolicyFactory policy = richHtmlPolicyFactory.and(contentSignUrlsPolicy(projectId));
        HtmlSanitizer.Policy htmlPolicy = policy.apply(renderer, htmlChangeListener, discarded);
        HtmlSanitizer.sanitize(html, isExternal ? new ExternalHtmlPolicy(htmlPolicy) : htmlPolicy);

        // Replaced by another element
        REPLACED_ELEMENTS.forEach(elementName -> discarded.remove(elementName, ImmutableSet.of()));

        if (!discarded.isEmpty()) {
            log.info("HTML Policy violation(s) for {} {} id {}, element-attribute violations(s): {}",
                    projectId, identifierType, identifierId, discarded);
        }
        return sanitizedHtmlBuilder.toString();
    }

    /**
     * Same as {@link #richHtml}, for content from elsewhere that is about to be stored instead of displayed. Images are
     * signed again when displayed, see {@link #content}.
     */
    public String richHtmlToStore(String html, String identifierType, String identifierId, String projectId, boolean silenceViolations) {
        return removeImageSignatures(richHtml(html, identifierType, identifierId, projectId, true, silenceViolations));
    }

    /**
     * - Only allow images uploaded to our service
     * - Attach S3 presigned URL query params.
     */
    private PolicyFactory contentSignUrlsPolicy(String projectId) {
        Map<String, Optional<String>> signedUrls = Maps.newHashMap();
        AtomicInteger signedUrlsLength = new AtomicInteger();
        return new HtmlPolicyBuilder()
                .allowAttributes("src")
                .matching((elementName, attributeName, value) -> {
                    if (signedUrlsLength.get() >= SIGNED_URLS_MAX_LENGTH
                            || (listSignedUrlsLength != null && listSignedUrlsLength.get() >= SIGNED_URLS_RESPONSE_MAX_LENGTH)) {
                        // Does not load, but unlike a removed image it is not lost if the content is edited and saved
                        return contentStore.parseContentUrl(value)
                                .filter(contentUrl -> projectId.equals(contentUrl.getProjectId()))
                                .map(ContentStore.ContentUrl::getUrl)
                                .orElse(null);
                    }
                    Optional<String> signedUrlOpt = signedUrls.computeIfAbsent(value, url -> contentStore.signUrl(projectId, url));
                    signedUrlOpt.ifPresent(signedUrl -> {
                        signedUrlsLength.addAndGet(signedUrl.length());
                        if (listSignedUrlsLength != null) {
                            listSignedUrlsLength.addAndGet(signedUrl.length());
                        }
                    });
                    return signedUrlOpt.orElse(null);
                })
                .onElements("img")

                .allowAttributes("width")
                .matching(IS_NUMERIC_PATTERN)
                .onElements("img")

                .allowAttributes("align")
                .matching(true, "left", "middle", "right")
                .onElements("img")

                .allowElements((elementName, attrs) -> attrs.containsAll(ImmutableSet.of("src")) ? elementName : null, "img")
                // Stored links may be from before the install was moved between them, they are replaced above
                .allowUrlProtocols("https", "http")
                .allowElements("img")
                .toFactory();
    }

    public Optional<String> signCoverImg(String projectId, String coverImg) {
        if (Strings.isNullOrEmpty(coverImg)) {
            return Optional.empty();
        }
        return contentStore.signUrl(projectId, coverImg);
    }

    /** Drops anything that was not uploaded to our service and renews the presigned URL. */
    public String signPicUrl(String projectId, String picUrl) {
        if (Strings.isNullOrEmpty(picUrl) || !isPicUrlValid(picUrl)) {
            return null;
        }
        return contentStore.signUrl(projectId, picUrl).orElse(null);
    }

    /**
     * Links to images chosen by admins, such as a logo, are stored with the signature they were uploaded with, which
     * expires. Images not hosted by us are left as is.
     */
    public String signImageUrl(String projectId, String imageUrl) {
        if (Strings.isNullOrEmpty(imageUrl)) {
            return imageUrl;
        }
        return contentStore.signUrl(projectId, imageUrl).orElse(imageUrl);
    }

    /**
     * Signs links to uploaded images in otherwise untouched, unsanitized HTML or template, including inline CSS and JS.
     */
    public String signImages(String projectId, String html) {
        if (Strings.isNullOrEmpty(html)) {
            return html;
        }
        return EMBEDDED_URL_PATTERN.matcher(html).replaceAll(match -> {
            // Only escape if it was already, a script or a stylesheet needs the link as is
            boolean isEscaped = match.group().contains("&amp;");
            return Matcher.quoteReplacement(contentStore
                    .signUrl(projectId, match.group().replace("&amp;", "&"))
                    .map(signedUrl -> isEscaped ? signedUrl.replace("&", "&amp;") : signedUrl)
                    .orElseGet(match::group));
        });
    }

    /** @return Text as it is displayed, must be escaped before adding it to HTML */
    public String richHtmlToPlaintext(String html) {
        PlaintextReceiver receiver = new PlaintextReceiver();
        HtmlSanitizer.sanitize(html, new ForwardingHtmlPolicy(HtmlToPlaintextPolicyFactory.apply(receiver)) {
            @Override
            public void openTag(String elementName, List<String> attrs) {
                receiver.separate(elementName);
                super.openTag(elementName, attrs);
            }

            @Override
            public void closeTag(String elementName) {
                receiver.separate(elementName);
                super.closeTag(elementName);
            }
        });
        return receiver.text.toString();
    }

    private static class PlaintextReceiver implements HtmlStreamEventReceiver {
        private static final ImmutableSet<String> SEPARATE_ELEMENTS = ImmutableSet.of(
                "address", "article", "aside", "blockquote", "br", "dd", "div", "dl", "dt", "footer", "form",
                "h1", "h2", "h3", "h4", "h5", "h6", "header", "hr", "li", "main", "nav", "ol", "p", "pre",
                "section", "table", "td", "th", "tr", "ul");

        private final StringBuilder text = new StringBuilder();
        private boolean isSeparated;

        private void separate(String elementName) {
            isSeparated |= SEPARATE_ELEMENTS.contains(elementName);
        }

        @Override
        public void text(String text) {
            if (isSeparated) {
                if (CharMatcher.whitespace().matchesAllOf(text)) {
                    return;
                }
                if (this.text.length() > 0 && this.text.charAt(this.text.length() - 1) != '\n') {
                    this.text.append('\n');
                }
                isSeparated = false;
            }
            this.text.append(text);
        }

        @Override
        public void openDocument() {
        }

        @Override
        public void closeDocument() {
        }

        @Override
        public void openTag(String elementName, List<String> attrs) {
        }

        @Override
        public void closeTag(String elementName) {
        }
    }

    /**
     * Content from elsewhere has links without the attributes that ours have, links relative to where it came from and
     * images that are not hosted by us. The latter are replaced with a link.
     */
    private class ExternalHtmlPolicy extends ForwardingHtmlPolicy {
        private boolean isWithinLink;

        private ExternalHtmlPolicy(HtmlSanitizer.Policy policy) {
            super(policy);
        }

        @Override
        public void openTag(String elementName, List<String> attrs) {
            if ("a".equals(elementName)) {
                isWithinLink = openLink(getAttribute(attrs, "href"));
            } else if ("img".equals(elementName) && contentStore.parseContentUrl(getAttribute(attrs, "src")).isEmpty()) {
                String url = getAttribute(attrs, "src");
                String alt = getAttribute(attrs, "alt").trim();
                boolean isLinked = !isWithinLink && WEB_URL_PATTERN.matcher(url).lookingAt() && openLink(url);
                super.text(alt.isEmpty() ? "image" : alt);
                if (isLinked) {
                    super.closeTag("a");
                }
            } else {
                super.openTag(elementName, attrs);
            }
        }

        @Override
        public void closeTag(String elementName) {
            if ("a".equals(elementName)) {
                isWithinLink = false;
            }
            super.closeTag(elementName);
        }

        /** Always opens an element, closed by the caller. A link without a valid address only keeps its text. */
        private boolean openLink(String url) {
            boolean isAbsolute = ABSOLUTE_URL_PATTERN.matcher(url).lookingAt();
            super.openTag("a", isAbsolute
                    ? Lists.newArrayList("href", url, "rel", "noreferrer noopener ugc", "target", "_blank")
                    : Lists.newArrayList());
            return isAbsolute;
        }

        private String getAttribute(List<String> attrs, String name) {
            for (int i = 0; i + 1 < attrs.size(); i += 2) {
                if (name.equals(attrs.get(i))) {
                    return Strings.nullToEmpty(attrs.get(i + 1));
                }
            }
            return "";
        }
    }

    private static class ForwardingHtmlPolicy implements HtmlSanitizer.Policy {
        private final HtmlSanitizer.Policy policy;

        private ForwardingHtmlPolicy(HtmlSanitizer.Policy policy) {
            this.policy = policy;
        }

        @Override
        public void openDocument() {
            policy.openDocument();
        }

        @Override
        public void closeDocument() {
            policy.closeDocument();
        }

        @Override
        public void openTag(String elementName, List<String> attrs) {
            policy.openTag(elementName, attrs);
        }

        @Override
        public void closeTag(String elementName) {
            policy.closeTag(elementName);
        }

        @Override
        public void text(String text) {
            policy.text(text);
        }
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(Sanitizer.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
