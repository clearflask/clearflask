// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.gitlab;

import com.google.inject.AbstractModule;
import com.google.inject.Inject;
import com.google.inject.Module;
import com.google.inject.Singleton;
import com.kik.config.ice.ConfigSystem;
import com.kik.config.ice.annotations.DefaultValue;
import com.smotana.clearflask.security.limiter.rate.RateLimiter;
import com.smotana.clearflask.util.LogUtil;
import lombok.extern.slf4j.Slf4j;
import org.gitlab4j.api.Constants.TokenType;
import org.gitlab4j.api.GitLabApi;
import rx.Observable;

import java.time.Duration;
import java.util.stream.Stream;

@Slf4j
@Singleton
public class GitLabClientProviderImpl implements GitLabClientProvider {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10L);
    private static final Duration READ_TIMEOUT = Duration.ofSeconds(30L);

    public interface Config {
        @DefaultValue("true")
        boolean perInstanceRateLimiterEnabled();

        @DefaultValue("PT1H")
        Duration perInstanceRateLimiterPrechargedPeriod();

        Observable<Duration> perInstanceRateLimiterPrechargedPeriodObservable();

        @DefaultValue("PT1H")
        Duration perInstanceRateLimiterCapacity();

        Observable<Duration> perInstanceRateLimiterCapacityObservable();

        @DefaultValue("1")
        double perInstanceRateLimiterQpsBase();

        Observable<Double> perInstanceRateLimiterQpsBaseObservable();
    }

    @Inject
    private Config config;
    @Inject
    private RateLimiter rateLimiter;

    @Inject
    private void setup() {
        Stream.of(
                        config.perInstanceRateLimiterPrechargedPeriodObservable(),
                        config.perInstanceRateLimiterQpsBaseObservable(),
                        config.perInstanceRateLimiterCapacityObservable())
                .forEach(o -> o.subscribe(v -> rateLimiter.clearAll()));
    }

    @Override
    public GitLabClient getClient(String projectId, String gitlabInstanceUrl, String accessToken) {
        GitLabApi api = withTimeouts(new GitLabApi(gitlabInstanceUrl, TokenType.OAUTH2_ACCESS, accessToken));
        return new GitLabClient(
                api,
                () -> actionTryAcquire(projectId, gitlabInstanceUrl));
    }

    /** There are none by default. */
    static GitLabApi withTimeouts(GitLabApi api) {
        return api.withRequestTimeout((int) CONNECT_TIMEOUT.toMillis(), (int) READ_TIMEOUT.toMillis());
    }

    private boolean actionTryAcquire(String projectId, String gitlabInstanceUrl) {
        if (!config.perInstanceRateLimiterEnabled()) {
            return true;
        }
        boolean success = rateLimiter.tryAcquire(
                "gitlab-instance-" + projectId + "-" + gitlabInstanceUrl,
                1,
                config.perInstanceRateLimiterPrechargedPeriod().getSeconds(),
                config.perInstanceRateLimiterQpsBase(),
                config.perInstanceRateLimiterCapacity().getSeconds());
        if (!success && LogUtil.rateLimitAllowLog("gitlab-client-provider-ratelimited")) {
            log.warn("GitLab per-instance rate-limiter kicked in for instance {}", gitlabInstanceUrl);
        }

        return success;
    }

    public static Module module() {
        return new AbstractModule() {
            @Override
            protected void configure() {
                bind(GitLabClientProvider.class).to(GitLabClientProviderImpl.class).asEagerSingleton();
                install(ConfigSystem.configModule(Config.class));
            }
        };
    }
}
