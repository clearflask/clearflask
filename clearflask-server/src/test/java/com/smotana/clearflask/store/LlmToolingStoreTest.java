package com.smotana.clearflask.store;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.gson.Gson;
import com.google.inject.Inject;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.store.impl.LangChainLlmToolingStore;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.MustacheProvider;
import com.smotana.clearflask.web.security.Sanitizer;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.model.openai.OpenAiChatModelName;
import dev.langchain4j.model.openai.OpenAiTokenizer;
import lombok.extern.slf4j.Slf4j;
import org.junit.Test;

import java.lang.reflect.Method;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@Slf4j
public class LlmToolingStoreTest extends AbstractTest {

    @Inject
    private LlmToolingStore store;

    @Inject
    private Gson gson;
    @Inject
    private IdeaStore mockIdeaStore;

    @Override
    protected void configure() {
        super.configure();

        install(LangChainLlmToolingStore.module());

        bindMock(IdeaStore.class);
        bindMock(ContentStore.class);
        install(Sanitizer.module());
        install(MustacheProvider.module());
    }

    @Test(timeout = 30_000L)
    public void test() throws Exception {
        String projectId = "smotana-xie";
        ImmutableMap<String, IdeaStore.IdeaModel> posts = ImmutableMap.of(
                "some-idea-1-fgwed", MockModelUtil.getRandomIdea().toBuilder()
                        .projectId(projectId)
                        .ideaId("some-idea-1-fgwed")
                        .authorName("John Doe")
                        .authorUserId("john-doe")
                        .authorIsMod(true)
                        .created(Instant.ofEpochMilli(123L))
                        .response("some response")
                        .commentCount(4L)
                        .voteValue(123L)
                        .votersCount(324L)
                        .responseAuthorUserId("bob-a")
                        .responseAuthorName("Bob A")
                        .categoryId("some-category-id-1")
                        .statusId("some-status-id-1")
                        .tagIds(ImmutableSet.of("tag-id-1", "tag-id-2"))
                        .build(),
                "some-idea-2-fsdaf", MockModelUtil.getRandomIdea().toBuilder()
                        .projectId(projectId)
                        .ideaId("some-idea-2-fsdaf")
                        .authorName(null)
                        .authorUserId("taylor-s")
                        .authorIsMod(null)
                        .created(Instant.ofEpochMilli(123L))
                        .response(null)
                        .responseAuthorUserId(null)
                        .responseAuthorName(null)
                        .responseEdited(null)
                        .voteValue(null)
                        .votersCount(null)
                        .categoryId("some-category-id-2")
                        .statusId(null)
                        .tagIds(ImmutableSet.of())
                        .build());
        when(this.mockIdeaStore.searchIdeas(anyString(), any(IdeaSearchAdmin.class), anyBoolean(), any(Optional.class))).thenReturn(new IdeaStore.SearchResponse(
                posts.keySet().asList(), Optional.empty(), 2L, false));
        when(this.mockIdeaStore.getIdeas(anyString(), any(ImmutableCollection.class))).thenReturn(posts);

        String resultActual = store.runTool(projectId, ToolExecutionRequest.builder()
                        .name("searchPosts")
                        .arguments(withParameterNames(gson.toJson(ImmutableMap.of(
                                "sortBy", "TOP",
                                "limit", 10)))).build())
                .result();

        assertEquals(getTestResource("searchPosts-result-expected.txt"), resultActual);
    }

    @Test(timeout = 30_000L)
    public void responseWithoutAuthorIsIncluded() throws Exception {
        mockPosts(post("post").toBuilder().response("<div>some response</div>").responseAuthorUserId(null).responseAuthorName(null).build());
        String result = searchPosts("{\"sortBy\":\"TOP\",\"limit\":10}");
        assertTrue(result, result.contains("response:\"some response\"\nresponseAuthor:isMod\n"));
    }

    @Test(timeout = 30_000L)
    public void orderOfSearchIsKept() throws Exception {
        IdeaStore.IdeaModel first = post("first").toBuilder().funded(500L).fundersCount(3L).expressionsValue(4d).build();
        IdeaStore.IdeaModel second = post("second");
        mockPosts(first, second);
        when(this.mockIdeaStore.getIdeas(anyString(), any(ImmutableCollection.class))).thenReturn(ImmutableMap.of("second", second, "first", first));
        String result = searchPosts("{\"sortBy\":\"TOP\",\"limit\":10}");
        assertTrue(result, result.indexOf("postId:first") > 0 && result.indexOf("postId:first") < result.indexOf("postId:second"));
        assertTrue(result, result.contains("funded:500\nfunders:3\nreactionsValue:4"));
    }

    @Test(timeout = 30_000L)
    public void longResultsAreShortened() throws Exception {
        mockPosts(IntStream.range(0, 100)
                .mapToObj(i -> post("post" + i).toBuilder().description("\u6F22".repeat(10_000)).response("\u5B57".repeat(10_000)).build())
                .toArray(IdeaStore.IdeaModel[]::new));
        String result = searchPosts("{\"sortBy\":\"NEW\",\"limit\":100}");
        assertTrue(result.contains("\u6F22".repeat(1000) + "... (shortened)"));
        assertTrue(result.contains("postId:post5\n"));
        assertTrue(result.substring(result.length() - 100), result.matches("(?s).*\n---\nLeft out [1-9]\\d more posts as there is too much data\n"));
        int tokens = new OpenAiTokenizer(OpenAiChatModelName.GPT_4_O_MINI).estimateTokenCountInText(result);
        assertTrue("" + tokens, tokens < 21_000);
    }

    @Test(timeout = 30_000L)
    public void invalidArgumentsAreReportedToModel() throws Exception {
        mockPosts(post("post"));
        assertTrue(searchPosts("{\"sortBy\":\"TOP\",\"search\":null,\"filterCategoryIds\":null,\"limit\":10}").contains("postId:post"));
        for (String arguments : new String[]{
                "{\"sortBy\":\"VOTES\",\"limit\":10}",
                "{\"sortBy\":\"TOP\",\"limit\":10.5}",
                "{\"sortBy\":\"TOP\"",
                "[]",
        }) {
            String result = searchPosts(arguments);
            assertTrue(result, result.startsWith("Error: invalid arguments"));
        }
        assertTrue(store.runTool("project", ToolExecutionRequest.builder().name("other").arguments("{}").build()).result().startsWith("Error"));
    }

    private String searchPosts(String arguments) {
        return store.runTool("project", ToolExecutionRequest.builder().name("searchPosts").arguments(withParameterNames(arguments)).build()).result();
    }

    /** Names are only available if compiled with them, otherwise the model is given arg1 and so on. */
    private String withParameterNames(String arguments) {
        Method method = Stream.of(LlmToolingStore.class.getDeclaredMethods()).filter(m -> m.getName().equals("searchPosts")).findAny().orElseThrow();
        List<String> names = List.of("projectId", "sortBy", "search", "filterCategoryIds", "filterAuthorId", "limit");
        for (int i = 0; i < names.size(); i++) {
            arguments = arguments.replace("\"" + names.get(i) + "\"", "\"" + method.getParameters()[i].getName() + "\"");
        }
        return arguments;
    }

    private IdeaStore.IdeaModel post(String ideaId) {
        return MockModelUtil.getRandomIdea().toBuilder().projectId("project").ideaId(ideaId).build();
    }

    private void mockPosts(IdeaStore.IdeaModel... posts) {
        ImmutableMap<String, IdeaStore.IdeaModel> postsById = Stream.of(posts).collect(ImmutableMap.toImmutableMap(IdeaStore.IdeaModel::getIdeaId, post -> post));
        when(this.mockIdeaStore.searchIdeas(anyString(), any(IdeaSearchAdmin.class), anyBoolean(), any(Optional.class))).thenReturn(new IdeaStore.SearchResponse(
                postsById.keySet().asList(), Optional.empty(), posts.length, false));
        when(this.mockIdeaStore.getIdeas(anyString(), any(ImmutableCollection.class))).thenReturn(postsById);
    }
}