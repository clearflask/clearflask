// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.security;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.api.model.IdeaVote;
import com.smotana.clearflask.api.model.IdeaWithVote;
import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.web.ApiException;
import lombok.extern.slf4j.Slf4j;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

@Slf4j
public class SanitizerTest extends AbstractTest {

    private static final String PROJECT_ID = "my-project-id";

    @Inject
    private Sanitizer sanitizer;
    @Inject
    private ContentStore contentStoreMock;

    @Override
    protected void configure() {
        super.configure();

        bindMock(ContentStore.class);

        install(Modules.override(
                Sanitizer.module()
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(Sanitizer.Config.class, om -> {
                    om.override(om.id().htmlSanitizerEnabled()).withValue(true);
                }));
            }
        }));
    }

    @Before
    public void setup() throws Exception {
        super.setup();
        Mockito.when(contentStoreMock.getScheme()).thenReturn("https");
    }

    @Test(timeout = 10_000L)
    public void testAllFormats() throws Exception {
        String html = "<div><strong>  a</strong></div><div><s>b</s></div><div><em>c</em></div><div><u>d</u></div><div><br></div><div><br></div><ul><li>e</li><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>f</u></s></em></strong></a></li></ul><ol><li>g</li><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>h</u></s></em></strong></a></li></ol><ul data-checked=\"false\"><li>i</li></ul><ul data-checked=\"true\"><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>j</u></s></em></strong></a></li></ul><blockquote>k</blockquote><blockquote><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>l</u></s></em></strong></a></blockquote><pre class=\"ql-syntax\" spellcheck=\"false\">m\nn\n</pre><div><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a></div><div><br></div><div><br></div>";
        String expectedHtml = html
                // Quill is strongly for keeping HTML5 tag without trailing slash
                // while OWASP is strongly for interoperability with XHTML
                .replace("<br>", "<br />");
        assertSanitize("Expected same", expectedHtml, html);
    }

    @Test(timeout = 10_000L)
    public void testA() throws Exception {
        assertSanitize("Should be no change",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>");
        assertSanitize("Expected mailto protocol to be allowed and @ symbol to be escaped",
                "<a href=\"mailto:example&#64;example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"mailto:example@example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>");
        assertSanitize("Should be no change with tel protocol",
                "<a href=\"tel:12345678\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"tel:12345678\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>");

        assertSanitize("Uppercase element name should be lowercased",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<A href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>");

        assertSanitize("Expected protocol mismatch to drop a",
                "o",
                "<a href=\"javascript://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>");

        assertSanitize("Expected target to be replaced",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_not_blank\">o</a>");

        assertSanitize("Expected rel to be unchanged",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noopener ugc noreferrer\" target=\"_blank\">o</a>");
        assertSanitize("Expected rel to be updated",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener\" target=\"_blank\">o</a>");
        assertSanitize("Expected rel to be updated",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener  ugc\" target=\"_blank\">o</a>");
        assertSanitize("Expected rel to be updated",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a>",
                "<a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc nofollow\" target=\"_blank\">o</a>");
    }

    @Test(timeout = 10_000L)
    public void testToPlaintext() throws Exception {
        String html = "<div><strong>  a</strong></div><div><s>b</s></div><div><em>c</em></div><div><u>d</u></div><div><br></div><div><br></div><ul><li>e</li><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>f</u></s></em></strong></a></li></ul><ol><li>g</li><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>h</u></s></em></strong></a></li></ol><ul data-checked=\"false\"><li>i</li></ul><ul data-checked=\"true\"><li class=\"ql-indent-1\"><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>j</u></s></em></strong></a></li></ul><blockquote>k</blockquote><blockquote><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\"><strong><em><s><u>l</u></s></em></strong></a></blockquote><pre class=\"ql-syntax\" spellcheck=\"false\">m\nn\n</pre><div><a href=\"http://mock.localhost.com:3000/example.com\" rel=\"noreferrer noopener ugc\" target=\"_blank\">o</a></div><div><br></div><div><br></div>";
        String expectedPlaintext = "  a\nb\nc\nd\ne\nf\ng\nh\ni\nj\nk\nl\nm\nn\no";
        assertEquals(expectedPlaintext, sanitizer.richHtmlToPlaintext(html));

        assertEquals("I can't log in & it's \"broken\"\nemail me@x.com, a=b\nc <b>\none\ntwo",
                sanitizer.richHtmlToPlaintext("<p>I can't log in &amp; it's \"<strong>bro</strong>ken\"</p>\n<p>email me@x.com, a=b<br>c &lt;b&gt;</p><ul><li>one</li><li>two</li></ul><script>x</script>"));
        assertEquals("", sanitizer.richHtmlToPlaintext(null));
    }

    @Test(timeout = 10_000L)
    public void testSignImageUrl() throws Exception {
        Mockito.when(contentStoreMock.signUrl(PROJECT_ID, "https://upload/a.jpeg?sig=old")).thenReturn(Optional.of("https://upload/a.jpeg?sig=new"));

        assertEquals("https://upload/a.jpeg?sig=new", sanitizer.signImageUrl(PROJECT_ID, "https://upload/a.jpeg?sig=old"));
        assertEquals("https://example.com/b.jpeg", sanitizer.signImageUrl(PROJECT_ID, "https://example.com/b.jpeg"));
        assertEquals("", sanitizer.signImageUrl(PROJECT_ID, ""));
        assertNull(sanitizer.signImageUrl(PROJECT_ID, null));
    }

    @Test(timeout = 10_000L)
    public void testModelsSignPicUrls() throws Exception {
        String stored = "https://upload/a.jpeg?sig=old";
        String signed = "https://upload/a.jpeg?sig=new";
        Mockito.when(contentStoreMock.signUrl(PROJECT_ID, stored)).thenReturn(Optional.of(signed));

        UserStore.UserModel user = new UserStore.UserModel(
                PROJECT_ID, "user-id", null, null, null, null, null, null, null, null, false, 0L, null, null, null,
                Instant.EPOCH, "uploaded", stored, null, null, null, null, null, ImmutableSet.of());
        assertEquals(signed, user.toUser(sanitizer).getPicUrl());
        assertEquals(signed, user.toUserMe(email -> null, sanitizer).getPicUrl());
        assertEquals(signed, user.toUserMeWithBalance(email -> null, sanitizer).getPicUrl());
        assertEquals(signed, user.toUserAdmin(sanitizer).getPicUrl());
    }

    @Test(timeout = 10_000L)
    public void testSignImages() throws Exception {
        Mockito.when(contentStoreMock.signUrl(PROJECT_ID, "https://upload/a.jpeg?d=1&sig=old")).thenReturn(Optional.of("https://upload/a.jpeg?d=2&sig=$1"));

        assertEquals("<p class=\"x\">a</p><img width=\"3\" src=\"https://upload/a.jpeg?d=2&amp;sig=$1\"><img src=\"https://example.com/b.jpeg?a&amp;b$1\">",
                sanitizer.signImages(PROJECT_ID, "<p class=\"x\">a</p><img width=\"3\" src=\"https://upload/a.jpeg?d=1&amp;sig=old\"><img src=\"https://example.com/b.jpeg?a&amp;b$1\">"));
        Mockito.when(contentStoreMock.signUrl(PROJECT_ID, "https://upload/a.jpeg")).thenReturn(Optional.of("https://upload/a.jpeg?d=2&sig=new"));
        for (String template : ImmutableList.of(
                "{% if x %}<img src='%s' alt=\"{{ name }}\">{% endif %}",
                "<img src=%s>",
                "<img srcset=\"%s 1x, https://example.com/b.jpeg 2x\">",
                "<style>body { background: url(%s) }</style>",
                "<div style=\"background: url(&quot;%s&quot;)\"></div>",
                "<script>const a = \"%s\" && `%s`;</script>",
                "<a href=\"%s\">%s</a>")) {
            assertEquals(template.replace("%s", "https://upload/a.jpeg?d=2&sig=new"),
                    sanitizer.signImages(PROJECT_ID, template.replace("%s", "https://upload/a.jpeg")));
        }
        String longUrl = "https://example.com/" + "a".repeat(1_000_000);
        assertEquals(longUrl, sanitizer.signImages(PROJECT_ID, longUrl));
        assertEquals("{{TEXT}} src=\"x\"", sanitizer.signImages(PROJECT_ID, "{{TEXT}} src=\"x\""));
        assertNull(sanitizer.signImages(PROJECT_ID, null));
    }

    @Test(timeout = 10_000L)
    public void testMigratePToDiv() throws Exception {
        assertSanitize("Should be no change",
                "<div>a</div>",
                "<p>a</p>");
    }

    @Test(timeout = 10_000L)
    public void testPastedFormatsAreKept() throws Exception {
        assertSanitize("Unsupported levels should become the closest one",
                "<h2>a</h2><h2>b</h2><h3>c</h3><h4>d</h4><h4>e</h4>",
                "<h1>a</h1><h1>b</h1><h3>c</h3><h5>d</h5><h6>e</h6>");
        assertSanitize("Should be no change",
                "<blockquote class=\"ql-indent-1\">a</blockquote>",
                "<blockquote class=\"ql-indent-1\">a</blockquote>");
    }

    @Test(timeout = 10_000L)
    public void testExternalLinksAndImages() throws Exception {
        String attributes = " rel=\"noreferrer noopener ugc\" target=\"_blank\"";
        assertEquals("<div><a href=\"https://e.com/a?b&#61;1&amp;c&#61;2\"" + attributes + ">docs</a> <a href=\"mailto:a&#64;b.com\"" + attributes + ">mail</a></div>",
                store("<p><a href=\"https://e.com/a?b=1&amp;c=2\">docs</a> <a href='mailto:a@b.com' target=_top title=x>mail</a></p>"));
        for (String href : new String[]{"/issues/1", "#a", "//e.com/a", "javascript:alert(1)", "https:a", ""}) {
            assertEquals(href, "docs", store("<a href=\"" + href + "\">docs</a>"));
        }
        assertEquals("<a href=\"https://e.com/1.png\"" + attributes + ">shot &lt;b&gt;</a><a href=\"https://e.com/2.png\"" + attributes + ">image</a>",
                store("<img alt=\"shot &lt;b&gt;\" src=\"https://e.com/1.png\"><img width=300 src=\"https://e.com/2.png\" />"));
        assertEquals("<a href=\"https://ci.com\"" + attributes + ">build</a>",
                store("<a href=\"https://ci.com\"><img alt=\"build\" src=\"https://e.com/badge.svg\"></a>"));
        assertEquals("shot", store("<img alt=\"shot\" src=\"/1.png\">"));
        // Only when imported
        assertSanitize("Should be dropped", "o", "<a href=\"https://e.com\">o</a><img alt=\"a\" src=\"https://e.com/1.png\">");
    }

    private String store(String html) {
        // The order of link relations is random
        return sanitizer.richHtmlToStore(html, "msg", "id", PROJECT_ID, true)
                .replaceAll("rel=\"(?=[^\"]*noreferrer)(?=[^\"]*noopener)(?=[^\"]*ugc)[^\"]*\"", "rel=\"noreferrer noopener ugc\"");
    }

    @Test(timeout = 10_000L)
    public void testImg() throws Exception {
        String uploadDomain = "upload.clearflask.com";
        String signedQuery = "?signed";
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString()))
                .thenAnswer(i -> {
                    String matchProjectId = i.getArgument(0);
                    String url = i.getArgument(1);
                    assertEquals(PROJECT_ID, matchProjectId);
                    if (url.startsWith("https://" + uploadDomain + "/" + matchProjectId + "/")) {
                        return Optional.of(url + signedQuery);
                    } else {
                        return Optional.empty();
                    }
                });

        assertSanitize("Should be signed",
                "o<img src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be signed, with all attributes",
                "o<img width=\"43\" align=\"right\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img width=\"43\" align=\"right\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be signed, width attribute is allowed",
                "o<img width=\"43\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img width=\"43\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be signed, with width attribute dropped",
                "o<img src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img width=\"3oh\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be signed, align attribute is allowed",
                "o<img align=\"middle\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img align=\"middle\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be signed, with align attribute dropped",
                "o<img src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg" + signedQuery + "\" />",
                "o<img align=\"center\" src=\"https://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be unsigned, projectId mismatch",
                "o",
                "o<img src=\"https://" + uploadDomain + "/some-other-project-id/user-id/image.jpeg\" />");
        assertSanitize("Should be unsigned, domain mismatch",
                "o",
                "o<img src=\"https://some.other.clearflask.com/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be unsigned, protocol mismatch",
                "o",
                "o<img src=\"http://" + uploadDomain + "/" + PROJECT_ID + "/user-id/image.jpeg\" />");
        assertSanitize("Should be unsigned, data url not allowed",
                "o",
                "o<img src=\"data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z/C/HgAGgwJ/lK3Q6wAAAABJRU5ErkJggg==\" />");
    }

    @Test(timeout = 10_000L)
    public void testImgSignedLengthIsLimited() throws Exception {
        String signature = "?" + "s".repeat(2500);
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString()))
                .thenAnswer(i -> Optional.of(i.<String>getArgument(1) + signature));
        Mockito.when(contentStoreMock.parseContentUrl(Mockito.anyString())).thenAnswer(i -> {
            String url = i.getArgument(0);
            return Optional.of(new ContentStore.ContentUrl(url, "key", "a.jpeg", null,
                    url.contains("/other/") ? "other" : PROJECT_ID, "user", ContentStore.ContentType.JPEG));
        });

        StringBuilder html = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            html.append("<img src=\"https://upload/").append(i).append(".jpeg\" />");
        }
        html.append("<img src=\"https://upload/other/a.jpeg\" />");
        String sanitized = sanitizer.richHtml(html.toString(), "msg", "id", PROJECT_ID, false);
        assertTrue("Length " + sanitized.length(), sanitized.length() < 60_000);
        assertTrue(sanitized.contains("https://upload/0.jpeg?s"));
        // Kept so that an edit does not lose it
        assertTrue(sanitized.contains("\"https://upload/99.jpeg\""));
        assertFalse(sanitized.contains("/other/"));

        // The same link is signed once
        Mockito.clearInvocations(contentStoreMock);
        sanitizer.richHtml("<img src=\"https://upload/a.jpeg\" />".repeat(5), "msg", "id", PROJECT_ID, false);
        Mockito.verify(contentStoreMock, Mockito.times(1)).signUrl(PROJECT_ID, "https://upload/a.jpeg");
    }

    @Test(timeout = 10_000L)
    public void testImgSignedLengthIsLimitedWithinList() throws Exception {
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString()))
                .thenAnswer(i -> Optional.of(i.<String>getArgument(1) + "?" + "s".repeat(2500)));
        Mockito.when(contentStoreMock.parseContentUrl(Mockito.anyString())).thenAnswer(i -> Optional.of(contentUrl(i.getArgument(0))));
        StringBuilder html = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            html.append("<img src=\"https://upload/").append(i).append(".jpeg\" />");
        }
        Sanitizer listSanitizer = sanitizer.forList();
        long length = 0;
        String last = "";
        for (int i = 0; i < 200; i++) {
            last = listSanitizer.richHtml(html.toString(), "msg", "id", PROJECT_ID, false);
            length += last.length();
        }
        assertTrue("Length " + length, length < 2_000_000);
        assertEquals(html.toString(), last);
        // Others are not affected
        assertTrue(sanitizer.richHtml(html.toString(), "msg", "id", PROJECT_ID, false).contains("?s"));
        assertTrue(sanitizer.forList().richHtml(html.toString(), "msg", "id", PROJECT_ID, false).contains("?s"));
    }

    @Test(timeout = 10_000L)
    public void testRichHtmlToStoreIsNotSigned() throws Exception {
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString()))
                .thenAnswer(i -> Optional.of(i.<String>getArgument(1) + "?a=b&c=d"));
        Mockito.when(contentStoreMock.parseContentUrl(Mockito.anyString())).thenAnswer(i -> Optional.of(contentUrl(i.getArgument(0))));
        String html = "<div>a?b</div><img src=\"https://upload/a.jpeg\" />";
        assertTrue(sanitizer.richHtml(html, "msg", "id", PROJECT_ID, false).contains("a.jpeg?a"));
        assertEquals(html, sanitizer.richHtmlToStore(html + "<script>c</script>", "msg", "id", PROJECT_ID, true));
    }

    @Test(timeout = 10_000L)
    public void testContentImageSignaturesAreNotCountedNorStored() throws Exception {
        Mockito.when(contentStoreMock.parseContentUrl(Mockito.anyString())).thenAnswer(i -> {
            String url = i.getArgument(0);
            return url.startsWith("https://upload/") ? Optional.of(contentUrl(url)) : Optional.empty();
        });
        String signature = "?X-Amz-Algorithm&#61;AWS4&amp;X-Amz-Security-Token=" + "s$\\".repeat(800);
        String html = "<div>a?b</div><img src=\"https://upload/%d.jpeg%s\" width=\"5\">";
        StringBuilder signed = new StringBuilder();
        StringBuilder unsigned = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            signed.append(String.format(html, i, signature));
            unsigned.append(String.format(html, i, ""));
        }
        assertEquals(unsigned.toString(), sanitizer.content(signed.toString()));
        assertEquals(unsigned.toString(), sanitizer.content(unsigned.toString()));
        assertNull(sanitizer.content(null));

        String other = "<img src='https://other/a.jpeg?b=c$1'><a href=\"https://upload/a.jpeg?s=t\">https://upload/a.jpeg?s=t</a>";
        assertEquals(other, sanitizer.content(other));
        assertThrows(ApiException.class, () -> sanitizer.content("<img src=\"https://other/a.jpeg" + signature.repeat(5) + "\">"));
        assertThrows(ApiException.class, () -> sanitizer.content(signed + "a".repeat(10_000)));

        // Stored response is short other than the signatures
        assertEquals(unsigned.toString().repeat(5), sanitizer.limitStoredResponse(signed.toString().repeat(5)));
        // Does not take quadratic time
        sanitizer.content("<img src=\"https://upload/a.jpeg\"" + " src=".repeat(500));
        assertThrows(ApiException.class, () -> sanitizer.content((" src" + " ".repeat(1000)).repeat(2_000)));
    }

    private static ContentStore.ContentUrl contentUrl(String url) {
        return new ContentStore.ContentUrl(url, "key", "a.jpeg", null, PROJECT_ID, "user", ContentStore.ContentType.JPEG);
    }

    @Test(timeout = 10_000L)
    public void testOversizedStoredValuesAreCut() throws Exception {
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString())).thenReturn(Optional.empty());
        IdeaStore.IdeaModel idea = MockModelUtil.getRandomIdea().toBuilder()
                .authorName("n".repeat(380_000))
                .responseAuthorName("n".repeat(380_000))
                .statusId("s".repeat(380_000))
                .response("r".repeat(380_000))
                .build();
        IdeaWithVote result = idea.toIdeaWithVote(IdeaVote.builder().build(), sanitizer);
        assertEquals("n".repeat(100), result.getAuthorName());
        assertEquals("n".repeat(100), result.getResponseAuthorName());
        assertNull(result.getStatusId());
        assertEquals("r".repeat(50_000), result.getResponse());

        String longName = "Maria Fernanda González de la Cruz Hernández";
        assertEquals(longName, idea.toBuilder().authorName(longName).build().getAuthorName());
        assertEquals("n".repeat(99), Sanitizer.limitStoredName("n".repeat(99) + "\uD83D\uDC40"));
        assertNull(Sanitizer.limitStoredName(null));
    }

    @Test(timeout = 10_000L)
    public void testExternalUrl() throws Exception {
        for (String url : new String[]{null, "", "https://site.atlassian.net/browse/CF-1", "HTTP://localhost:8080"}) {
            sanitizer.externalUrl(url);
        }
        for (String url : new String[]{"javascript:alert(1)", "example.com", "https://", "https://a b", "https://a/" + "b".repeat(5000)}) {
            assertThrows(url, ApiException.class, () -> sanitizer.externalUrl(url));
        }
        sanitizer.searchTextForDelete(null);
        sanitizer.searchTextForDelete("");
        sanitizer.searchTextForDelete("a");
        assertThrows(ApiException.class, () -> sanitizer.searchTextForDelete("  "));
        assertThrows(ApiException.class, () -> sanitizer.searchTextForDelete("\u2003"));
        assertThrows(ApiException.class, () -> sanitizer.searchTextForDelete("\u0001"));
    }

    @Test(timeout = 10_000L)
    public void testUserPic() throws Exception {
        String url = "https://upload.clearflask.com/pic.jpeg";
        Mockito.when(contentStoreMock.parseContentUrl(Mockito.anyString())).thenReturn(Optional.empty());
        Mockito.when(contentStoreMock.parseContentUrl(url)).thenReturn(Optional.of(new ContentStore.ContentUrl(
                url, "key", "pic.jpeg", null, PROJECT_ID, "user", ContentStore.ContentType.JPEG)));
        Mockito.when(contentStoreMock.signUrl(Mockito.anyString(), Mockito.anyString())).thenReturn(Optional.empty());
        Mockito.when(contentStoreMock.signUrl(PROJECT_ID, url)).thenReturn(Optional.of(url + "?signed"));

        sanitizer.userPic(PROJECT_ID, "user", null, null);
        sanitizer.userPic(PROJECT_ID, "user", "", "");
        sanitizer.userPic(PROJECT_ID, "user", "uploaded", url);
        assertUserPicRejected("user", "uploaded", "https://example.com/pic.gif");
        assertUserPicRejected("other", "uploaded", url);
        assertUserPicRejected("user", "a".repeat(51), null);
        assertUserPicRejected("user", "uploaded", url + "?" + "a".repeat(4096));

        assertEquals(url + "?signed", sanitizer.signPicUrl(PROJECT_ID, url));
        assertNull(sanitizer.signPicUrl(PROJECT_ID, "https://example.com/pic.gif"));
        assertNull(sanitizer.signPicUrl(PROJECT_ID, null));
        assertNull(sanitizer.signPicUrl(PROJECT_ID, url + "?" + "a".repeat(4096)));
    }

    private void assertUserPicRejected(String userId, String pic, String picUrl) {
        assertThrows(ApiException.class, () -> sanitizer.userPic(PROJECT_ID, userId, pic, picUrl));
    }

    void assertSanitize(String message, String expHtml, String inpHtml) {
        assertEquals(message,
                expHtml.replaceAll("noreferrer|noopener|ugc", "{REL}"),
                sanitizer.richHtml(inpHtml, "msg", "'" + message + "'", PROJECT_ID, false)
                        // rel attribute is returned in random order
                        .replaceAll("noreferrer|noopener|ugc", "{REL}"));
    }
}
