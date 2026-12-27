// SPDX-FileCopyrightText: 2026 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.elastic;

import org.elasticsearch.ElasticsearchStatusException;
import org.elasticsearch.rest.RestStatus;
import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class ElasticUtilTest {

    @Test
    public void recognizesExistingIndex() {
        ElasticUtil util = new ElasticUtil();
        assertTrue(util.isIndexAlreadyExistsException(new ElasticsearchStatusException(
                "Elasticsearch exception [type=resource_already_exists_exception, reason=index [a] already exists]", RestStatus.BAD_REQUEST)));
        assertFalse(util.isIndexAlreadyExistsException(new ElasticsearchStatusException(
                "Elasticsearch exception [type=invalid_index_name_exception, reason=bad]", RestStatus.BAD_REQUEST)));
    }
}
