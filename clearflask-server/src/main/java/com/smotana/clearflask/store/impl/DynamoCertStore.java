// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.impl;

import com.amazonaws.services.dynamodbv2.document.spec.DeleteItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.GetItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.PutItemSpec;
import com.amazonaws.services.dynamodbv2.document.spec.UpdateItemSpec;
import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.store.CertStore;
import com.smotana.clearflask.store.CertStore.KeypairModel.KeypairType;
import com.smotana.clearflask.store.DnsStore;
import com.smotana.clearflask.util.Extern;
import com.smotana.clearflask.web.ApiException;
import io.dataspray.singletable.Expression;
import io.dataspray.singletable.SingleTable;
import io.dataspray.singletable.TableSchema;
import lombok.extern.slf4j.Slf4j;
import rx.Observable;
import rx.functions.Action1;

import javax.ws.rs.BadRequestException;
import javax.ws.rs.core.Response;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@Slf4j
@Singleton
public class DynamoCertStore implements CertStore {

    public interface Config {
        @DefaultValue("^_acme-challenge\\.clearflask\\.com$")
        String allowedDnsHostRegex();

        Observable<String> allowedDnsHostRegexObservable();
    }

    @Inject
    private Config config;
    @Inject
    private SingleTable singleTable;
    @Inject(optional = true)
    private DnsStore dnsStore;

    private TableSchema<KeypairModel> keypairSchema;
    private TableSchema<ChallengeModel> challengeSchema;
    private TableSchema<CertModel> certSchema;
    private Predicate<String> allowedHostPredicate;

    @Inject
    private void setup() {
        keypairSchema = singleTable.parseTableSchema(KeypairModel.class);
        challengeSchema = singleTable.parseTableSchema(ChallengeModel.class);
        certSchema = singleTable.parseTableSchema(CertModel.class);

        Action1<String> compileAllowedDnsHostRegex = r -> allowedHostPredicate = Pattern.compile(r).asPredicate();
        config.allowedDnsHostRegexObservable().subscribe(compileAllowedDnsHostRegex);
        compileAllowedDnsHostRegex.call(config.allowedDnsHostRegex());
    }

    @Extern
    @Override
    public Optional<KeypairModel> getKeypair(KeypairType type, String id) {
        return Optional.ofNullable(keypairSchema.fromItem(keypairSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(keypairSchema.primaryKey(Map.of(
                        "id", id,
                        "type", type))))));
    }

    @Extern
    @Override
    public void setKeypair(KeypairModel keypair) {
        keypairSchema.table().putItem(new PutItemSpec()
                .withItem(keypairSchema.toItem(keypair)));
    }

    @Extern
    @Override
    public void deleteKeypair(KeypairType type, String id) {
        keypairSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(keypairSchema.primaryKey(Map.of(
                        "id", id,
                        "type", type))));
    }

    @Extern
    @Override
    public Optional<ChallengeModel> getHttpChallenge(String key) {
        return Optional.ofNullable(challengeSchema.fromItem(challengeSchema.table().getItem(new GetItemSpec()
                .withPrimaryKey(challengeSchema.primaryKey(Map.of(
                        "key", key))))));
    }

    @Extern
    @Override
    public void setHttpChallenge(ChallengeModel challenge) {
        challengeSchema.table().putItem(new PutItemSpec()
                .withItem(challengeSchema.toItem(challenge)));
    }

    @Extern
    @Override
    public void deleteHttpChallenge(String key) {
        challengeSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(challengeSchema.primaryKey(Map.of(
                        "key", key))));
    }

    @Override
    public Optional<String> getDnsChallenge(String host) {
        if (dnsStore == null) {
            throw new ApiException(Response.Status.NOT_IMPLEMENTED);
        }
        if (!isHostAllowed(host)) {
            throw new BadRequestException("Host not allowed for DNS challenge: " + host);
        }
        return dnsStore.getTxtRecord(host);
    }

    @Override
    public void setDnsChallenge(String host, String value) {
        if (dnsStore == null) {
            throw new ApiException(Response.Status.NOT_IMPLEMENTED);
        }
        if (!isHostAllowed(host)) {
            throw new BadRequestException("Host not allowed for DNS challenge: " + host);
        }
        dnsStore.upsertTxtRecord(host, value);
    }

    @Override
    public void deleteDnsChallenge(String host, String value) {
        if (dnsStore == null) {
            throw new ApiException(Response.Status.NOT_IMPLEMENTED);
        }
        if (!isHostAllowed(host)) {
            throw new BadRequestException("Host not allowed for DNS challenge: " + host);
        }
        dnsStore.deleteTxtRecord(host, value);
    }

    private boolean isHostAllowed(String host) {
        // A regex $ also matches in front of a trailing line break
        return host.chars().noneMatch(c -> Character.isWhitespace(c) || Character.isISOControl(c))
                && allowedHostPredicate.test(host);
    }

    @Extern
    @Override
    public Optional<CertModel> getCert(String domain, boolean consistentRead) {
        return Optional.ofNullable(certSchema.fromItem(certSchema.table().getItem(new GetItemSpec()
                        .withPrimaryKey(certSchema.primaryKey(Map.of(
                                "domain", domain)))
                        .withConsistentRead(consistentRead))))
                .filter(cert -> cert.getExpiresAt().isAfter(Instant.now()));
    }

    @Extern
    @Override
    public void setCert(CertModel cert) {
        certSchema.table().putItem(new PutItemSpec()
                .withItem(certSchema.toItem(cert)));
    }

    @Override
    public void setCertRetryAfter(String domain, Instant retryAfter) {
        Expression expression = certSchema.expressionBuilder()
                .set("retryAfter", retryAfter)
                .conditionExists()
                .build();
        certSchema.table().updateItem(new UpdateItemSpec()
                .withPrimaryKey(certSchema.primaryKey(Map.of(
                        "domain", domain)))
                .withUpdateExpression(expression.updateExpression().orElse(null))
                .withConditionExpression(expression.conditionExpression().orElse(null))
                .withNameMap(expression.nameMap().orElse(null))
                .withValueMap(expression.valMap().orElse(null)));
    }

    @Extern
    @Override
    public void deleteCert(String domain) {
        certSchema.table().deleteItem(new DeleteItemSpec()
                .withPrimaryKey(certSchema.primaryKey(Map.of(
                        "domain", domain))));
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(CertStore.class).to(DynamoCertStore.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
