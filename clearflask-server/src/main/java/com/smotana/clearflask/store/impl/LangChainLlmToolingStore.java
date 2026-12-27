package com.smotana.clearflask.store.impl;

import com.google.common.base.Charsets;
import com.google.common.base.Strings;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.io.Resources;
import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.Template;
import com.smotana.clearflask.api.model.IdeaSearchAdmin;
import com.smotana.clearflask.api.model.IdeaSearchAdmin.SortByEnum;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.LlmToolingStore;
import com.smotana.clearflask.util.LogUtil;
import com.smotana.clearflask.web.security.Sanitizer;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.model.Tokenizer;
import dev.langchain4j.model.openai.OpenAiChatModelName;
import dev.langchain4j.model.openai.OpenAiTokenizer;
import dev.langchain4j.service.tool.DefaultToolExecutor;
import dev.langchain4j.service.tool.ToolExecution;
import dev.langchain4j.service.tool.ToolExecutor;
import lombok.Value;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

@Slf4j
@Singleton
public class LangChainLlmToolingStore implements LlmToolingStore {

    /** Counts differ little between models */
    static final Tokenizer TOKENIZER = new OpenAiTokenizer(OpenAiChatModelName.GPT_4_O_MINI);
    private static final int DESCRIPTION_MAX_LENGTH = 1000;
    private static final int RESPONSE_MAX_LENGTH = 500;

    public interface Config {
        /** Posts that do not fit are left out of the result. */
        @DefaultValue("20000")
        int maxResultTokens();
    }

    @Inject
    private Config config;
    @Inject
    private Gson gson;
    @Inject
    private IdeaStore ideaStore;
    @Inject
    private Sanitizer sanitizer;
    @Inject
    private Mustache.Compiler mustache;

    private String templateStrToolSearchPosts;
    private ImmutableMap<String, ToolExecutor> toolExecutorByName;
    private ImmutableList<ToolSpecification> toolSpecifications;

    @Inject
    public void setup() throws Exception {
        templateStrToolSearchPosts = Resources.toString(Thread.currentThread().getContextClassLoader().getResource("llm/toolSearchPosts.mustache"), Charsets.UTF_8);
        ImmutableMap.Builder<String, ToolExecutor> toolExecutorByNameBuilder = ImmutableMap.builder();
        ImmutableList.Builder<ToolSpecification> toolSpecificationsBuilder = ImmutableList.builder();
        for (Method method : LlmToolingStore.class.getDeclaredMethods()) {
            if (method.isAnnotationPresent(Tool.class)) {
                toolExecutorByNameBuilder.put(method.getName(), new DefaultToolExecutor(this, method));
                ToolSpecification toolSpecification = ToolSpecifications.toolSpecificationFrom(method);
                toolSpecificationsBuilder.add(toolSpecification);
                log.info("Loaded LLM tool: {}", toolSpecification);
            }
        }
        this.toolExecutorByName = toolExecutorByNameBuilder.build();
        this.toolSpecifications = toolSpecificationsBuilder.build();
    }

    @Override
    public ImmutableList<ToolSpecification> getTools() {
        return toolSpecifications;
    }

    @Override
    public ToolExecution runTool(String projectId, ToolExecutionRequest request) {
        ToolExecutor toolExecutor = toolExecutorByName.get(request.name());
        String result;
        if (toolExecutor == null) {
            result = "Error: there is no such tool";
        } else {
            try {
                result = toolExecutor.execute(withoutNullArguments(request), projectId);
            } catch (RuntimeException ex) {
                // Let the model try again
                if (LogUtil.rateLimitAllowLog("LangChainLlmToolingStore-arguments")) {
                    log.info("LLM requested tool {} with invalid arguments: {}", request.name(), ex.getClass().getSimpleName());
                }
                result = "Error: invalid arguments: " + ex.getMessage();
            }
        }
        if (Strings.nullToEmpty(result).isBlank()) {
            // ToolExecution cannot have blank result
            result = "empty result";
        }
        log.info("Executed tool {} project {} result length {}", request.name(), projectId, result.length());
        return ToolExecution.builder()
                .request(request)
                .result(result)
                .build();
    }

    /** The executor accepts optional arguments left out, but not set to null. */
    private ToolExecutionRequest withoutNullArguments(ToolExecutionRequest request) {
        if (Strings.isNullOrEmpty(request.arguments())) {
            return request;
        }
        JsonObject arguments = gson.fromJson(request.arguments(), JsonObject.class);
        if (arguments == null) {
            return request;
        }
        JsonObject argumentsWithoutNull = new JsonObject();
        arguments.entrySet().stream()
                .filter(entry -> !entry.getValue().isJsonNull())
                .forEach(entry -> argumentsWithoutNull.add(entry.getKey(), entry.getValue()));
        return ToolExecutionRequest.builder()
                .id(request.id())
                .name(request.name())
                .arguments(argumentsWithoutNull.toString())
                .build();
    }

    @Override
    public String searchPosts(String projectId, SortByEnum sortBy, String search, List<String> filterCategoryIds, String filterAuthorId, Long limit) {
        ImmutableList<String> postIds = ideaStore.searchIdeas(projectId, IdeaSearchAdmin.builder()
                                .sortBy(sortBy)
                                .filterCategoryIds(filterCategoryIds)
                                .filterAuthorId(filterAuthorId)
                                .searchText(search)
                                .limit(limit)
                                .build(),
                        false, Optional.empty())
                .getIdeaIds();
        ImmutableMap<String, IdeaModel> postsById = ideaStore.getIdeas(projectId, postIds);
        ImmutableList<IdeaModel> posts = postIds.stream()
                .map(postsById::get)
                .filter(Objects::nonNull)
                .collect(ImmutableList.toImmutableList());
        log.info("Tool searchPosts found {} posts", posts.size());

        Template template = mustache
                .defaultValue("")
                .compile(templateStrToolSearchPosts);
        ImmutableList.Builder<String> renderedPostsBuilder = ImmutableList.builder();
        int renderedPosts = 0;
        long tokens = 0;
        for (IdeaModel post : posts) {
            String renderedPost = template.execute(new PostContext(post));
            tokens += TOKENIZER.estimateTokenCountInText(renderedPost);
            if (tokens > config.maxResultTokens()) {
                break;
            }
            renderedPostsBuilder.add(renderedPost);
            renderedPosts++;
        }
        String result = posts.isEmpty()
                ? "No results found based on the provided criteria\n"
                : "Posts in the order requested" + (sortBy == null ? "" : ", sorted by " + sortBy) + "\n---\n" + String.join("---\n", renderedPostsBuilder.build());
        if (renderedPosts < posts.size()) {
            result += "---\nLeft out " + (posts.size() - renderedPosts) + " more posts as there is too much data\n";
        }
        log.trace("Tool searchPosts results:\n{}", result);
        return result;
    }

    @Value
    private class PostContext {
        IdeaModel post;

        String getDescriptionAsText() {
            return shorten(post.getDescriptionAsText(sanitizer), DESCRIPTION_MAX_LENGTH);
        }

        String getResponseAsText() {
            return shorten(post.getResponseAsText(sanitizer), RESPONSE_MAX_LENGTH);
        }

        private String shorten(String text, int maxLength) {
            // Within quotes on a single line, so that it cannot be mistaken for the other fields
            String line = Strings.nullToEmpty(text)
                    .replaceAll("[\\r\\n]+", " ")
                    .replace('"', '\'');
            return line.length() <= maxLength ? line : line.substring(0, maxLength) + "... (shortened)";
        }
    }


    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(LlmToolingStore.class).to(LangChainLlmToolingStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
