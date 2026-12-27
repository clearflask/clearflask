// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.elastic;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableSet;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.name.Names;
import com.google.inject.util.Modules;
import com.kik.config.ice.ConfigSystem;
import com.smotana.clearflask.store.elastic.ElasticUtil.ConfigSearch;
import com.smotana.clearflask.testutil.AbstractTest;
import com.smotana.clearflask.util.DefaultServerSecret;
import com.smotana.clearflask.util.ServerSecret;
import com.smotana.clearflask.util.ServerSecretTest;
import org.apache.lucene.search.TotalHits;
import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.action.search.SearchRequest;
import org.elasticsearch.action.search.SearchResponse;
import org.elasticsearch.client.RestHighLevelClient;
import org.elasticsearch.rest.RestStatus;
import org.elasticsearch.search.DocValueFormat;
import org.elasticsearch.search.SearchHit;
import org.elasticsearch.search.SearchHits;
import org.elasticsearch.search.builder.SearchSourceBuilder;
import org.elasticsearch.search.sort.SortOrder;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;

import java.util.Optional;
import java.util.stream.IntStream;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

public class ElasticUtilTest extends AbstractTest {

    @Inject
    private ElasticUtil elasticUtil;
    @Inject
    private RestHighLevelClient elastic;
    @Inject
    @com.google.inject.name.Named("cursor")
    private ServerSecret serverSecret;

    private final ConfigSearch configSearch = mock(ConfigSearch.class);
    private final ArgumentCaptor<SearchRequest> request = ArgumentCaptor.forClass(SearchRequest.class);

    @Override
    protected void configure() {
        super.configure();
        bind(RestHighLevelClient.class).toInstance(mock(RestHighLevelClient.class));
        install(Modules.override(
                ElasticUtil.module(),
                DefaultServerSecret.module(Names.named("cursor"))
        ).with(new AbstractModule() {
            @Override
            protected void configure() {
                install(ConfigSystem.overrideModule(DefaultServerSecret.Config.class, Names.named("cursor"), om ->
                        om.override(om.id().sharedKey()).withValue(ServerSecretTest.getRandomSharedKey())));
            }
        }));
    }

    @Before
    public void setupMocks() throws Exception {
        when(configSearch.pageSizeMax()).thenReturn(100);
        SearchHit[] hits = IntStream.range(0, 10).mapToObj(i -> {
            SearchHit hit = new SearchHit(i);
            hit.sortValues(new Object[]{7}, new DocValueFormat[]{DocValueFormat.RAW});
            return hit;
        }).toArray(SearchHit[]::new);
        SearchResponse response = mock(SearchResponse.class);
        when(response.getHits()).thenReturn(new SearchHits(hits, new TotalHits(20_000L, TotalHits.Relation.EQUAL_TO), 0f));
        when(elastic.search(request.capture(), any())).thenReturn(response);
    }

    @Test(timeout = 10_000L)
    public void sortedPagesDoNotSkipTies() {
        assertEquals("10", search(Optional.empty(), "votes"));
        assertEquals("20", search(Optional.of("10"), "votes"));
        assertEquals(10, request.getValue().source().from());
        assertNull(request.getValue().source().searchAfter());

        // Past the limit of what can be skipped
        assertEquals("9990", search(Optional.of("9980"), "votes"));
        assertEquals("[7]", search(Optional.of("9990"), "votes"));
        assertEquals("[7]", search(Optional.of("[8]"), "votes"));
        assertEquals(1, request.getValue().source().searchAfter().length);
        assertNull(search(Optional.of("9990")));
    }

    @Test
    public void recognizesExistingIndex() {
        assertTrue(elasticUtil.isIndexAlreadyExistsException(new ElasticsearchStatusException(
                "Elasticsearch exception [type=resource_already_exists_exception, reason=index [a] already exists]", RestStatus.BAD_REQUEST)));
        assertFalse(elasticUtil.isIndexAlreadyExistsException(new ElasticsearchStatusException(
                "Elasticsearch exception [type=invalid_index_name_exception, reason=bad]", RestStatus.BAD_REQUEST)));
    }

    private String search(Optional<String> cursorOpt, String... sortFields) {
        return elasticUtil.searchWithCursor(new SearchRequest("index").source(new SearchSourceBuilder()),
                        cursorOpt.map(serverSecret::encryptString), ImmutableList.copyOf(sortFields), Optional.of(SortOrder.DESC),
                        false, Optional.of(10), configSearch, ImmutableSet.of())
                .getCursorOpt()
                .map(serverSecret::decryptString)
                .orElse(null);
    }
}
