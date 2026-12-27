// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.store.github;

import com.smotana.clearflask.store.CommentStore;
import com.smotana.clearflask.store.IdeaStore;
import com.smotana.clearflask.store.MockModelUtil;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.util.MarkdownAndQuillUtil;
import org.junit.Test;
import org.kohsuke.github.GHEventPayload.IssueComment;
import org.kohsuke.github.GitHub;

import java.io.StringReader;
import java.lang.reflect.Field;
import java.util.Optional;
import java.util.function.Supplier;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.*;

/** Comments mirrored to GitHub by our own app must not be imported back. */
public class GitHubCommentEchoTest {

    @Test
    public void commentPostedByOurAppIsSkipped() throws Exception {
        GitHubStoreImpl store = new GitHubStoreImpl();
        GitHubStoreImpl.Config config = mock(GitHubStoreImpl.Config.class);
        when(config.enabled()).thenReturn(true);
        GitHubClientProvider clientProvider = mock(GitHubClientProvider.class);
        when(clientProvider.getAppId()).thenReturn("123");
        IdeaStore ideaStore = mock(IdeaStore.class);
        when(ideaStore.getIdea(any(), any())).thenReturn(Optional.of(MockModelUtil.getRandomIdea()));
        when(ideaStore.genDeterministicIdeaIdForGithubIssue(anyLong(), anyLong(), anyLong())).thenReturn("idea");
        CommentStore commentStore = mock(CommentStore.class);
        when(commentStore.genDeterministicCommentIdForGithubIssueComment(anyLong())).thenReturn("comment");
        when(commentStore.createCommentAndUpvoteIfNotExists(any())).thenReturn(Optional.of(mock(CommentStore.CommentAndIndexingFuture.class)));
        UserStore userStore = mock(UserStore.class);
        when(userStore.importCreateOrGet(any(), any(), any(Supplier.class), any(Supplier.class), anyBoolean()))
                .thenReturn(MockModelUtil.getRandomUser());
        MarkdownAndQuillUtil markdownAndQuillUtil = mock(MarkdownAndQuillUtil.class);
        when(markdownAndQuillUtil.markdownToQuill(any(), any(), any(), any())).thenReturn("hi");
        set(store, "config", config);
        set(store, "gitHubClientProvider", clientProvider);
        set(store, "ideaStore", ideaStore);
        set(store, "commentStore", commentStore);
        set(store, "userStore", userStore);
        set(store, "markdownAndQuillUtil", markdownAndQuillUtil);

        Project project = mock(Project.class, RETURNS_DEEP_STUBS);
        when(project.getProjectId()).thenReturn("p");
        when(project.getGitHubIntegration().get().getCommentSync()).thenReturn(true);

        send(store, project, ",\"performed_via_github_app\":{\"id\":123}");
        verify(commentStore, never()).createCommentAndUpvoteIfNotExists(any());

        int count = 0;
        for (String app : new String[]{"", ",\"performed_via_github_app\":null", ",\"performed_via_github_app\":{\"id\":456}"}) {
            send(store, project, app);
            verify(commentStore, times(++count)).createCommentAndUpvoteIfNotExists(any());
        }
        assertEquals(3, count);
    }

    private static void send(GitHubStoreImpl store, Project project, String commentFields) throws Exception {
        String payload = "{\"action\":\"created\",\"issue\":{\"id\":1,\"number\":1},\"repository\":{\"id\":1,\"name\":\"r\",\"owner\":{\"login\":\"o\"}}"
                + ",\"comment\":{\"id\":1,\"body\":\"hi\",\"user\":{\"id\":1,\"login\":\"u\"}" + commentFields + "}}";
        store.ghIssueCommentEvent(project, GitHub.offline().parseEventPayload(new StringReader(payload), IssueComment.class), payload);
    }

    private static void set(Object target, String fieldName, Object value) throws Exception {
        Field field = GitHubStoreImpl.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(target, value);
    }
}
