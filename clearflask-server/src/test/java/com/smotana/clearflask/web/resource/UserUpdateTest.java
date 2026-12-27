// SPDX-FileCopyrightText: 2026 Matus Faro <matus@matus.io>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.web.resource;

import com.smotana.clearflask.store.ContentStore;
import com.smotana.clearflask.core.AuthorUpdater;
import com.smotana.clearflask.api.model.Onboarding;
import com.smotana.clearflask.api.model.UserCreateAdmin;
import com.google.common.collect.ImmutableList;
import com.google.common.collect.ImmutableMap;
import com.google.common.collect.ImmutableSet;
import com.google.common.util.concurrent.Futures;
import com.smotana.clearflask.api.model.EmailSignup;
import com.smotana.clearflask.api.model.TransactionCreateAdmin;
import com.smotana.clearflask.api.model.UserSearchAdmin;
import com.smotana.clearflask.api.model.UserUpdate;
import com.smotana.clearflask.api.model.UserUpdateAdmin;
import com.smotana.clearflask.core.push.NotificationService;
import com.smotana.clearflask.store.ProjectStore;
import com.smotana.clearflask.store.TokenVerifyStore;
import com.smotana.clearflask.store.UserStore;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore;
import com.smotana.clearflask.util.PasswordUtil;
import com.smotana.clearflask.web.ApiException;
import com.smotana.clearflask.web.security.ExtendedSecurityContext;
import com.smotana.clearflask.web.security.Role;
import com.smotana.clearflask.web.security.Sanitizer;
import com.smotana.clearflask.web.security.SignupEmailChallenge;
import org.junit.Before;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import javax.ws.rs.core.Response;
import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

import static org.junit.Assert.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** Who can change the credentials of a portal user, and what happens to existing access when they do. */
public class UserUpdateTest {

    private static final String PROJECT_ID = "project";
    private static final String OWN_EMAIL = "own@example.com";

    private final UserStore userStore = mock(UserStore.class);
    private final ContentStore contentStore = mock(ContentStore.class);
    private final AuthorUpdater authorUpdater = mock(AuthorUpdater.class);
    private final ProjectStore projectStore = mock(ProjectStore.class);
    private final VoteStore voteStore = mock(VoteStore.class);
    private final TokenVerifyStore tokenVerifyStore = mock(TokenVerifyStore.class);
    private final NotificationService notificationService = mock(NotificationService.class);
    private final ExtendedSecurityContext securityContext = mock(ExtendedSecurityContext.class);
    private final SignupEmailChallenge signupEmailChallenge = mock(SignupEmailChallenge.class);
    private final PasswordUtil passwordUtil = new PasswordUtil();
    private final UserResource resource = new UserResource();
    private EmailSignup emailSignup;

    @Before
    public void setup() throws Exception {
        UserStore.UserSession session = new UserStore.UserSession("session", PROJECT_ID, "me", 1L, null);
        ExtendedSecurityContext.ExtendedPrincipal principal = mock(ExtendedSecurityContext.ExtendedPrincipal.class);
        when(principal.getAuthenticatedUserSessionOpt()).thenReturn(Optional.of(session));
        when(securityContext.getUserPrincipal()).thenReturn(principal);

        ProjectStore.Project project = mock(ProjectStore.Project.class, RETURNS_DEEP_STUBS);
        when(project.getIntercomEmailToIdentityFun()).thenReturn(email -> "hash");
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getNotificationMethods().getEmail())
                .thenAnswer(call -> emailSignup);
        when(projectStore.getProject(PROJECT_ID, true)).thenReturn(Optional.of(project));
        emailSignup(EmailSignup.VerificationEnum.NONE, null);

        user("me", null, OWN_EMAIL);
        user("other", null, "other@example.com");
        when(userStore.updateUser(any(UserModel.class), any(UserUpdate.class), anyBoolean()))
                .thenAnswer(call -> new UserStore.UserAndIndexingFuture(call.getArgument(0), Futures.immediateFuture(null)));
        when(userStore.updateUser(anyString(), anyString(), any(UserUpdateAdmin.class)))
                .thenAnswer(call -> new UserStore.UserAndIndexingFuture(userStore.getUser(PROJECT_ID, call.getArgument(1)).get(), Futures.immediateFuture(null)));
        when(tokenVerifyStore.tryAcquireVerificationEmail(eq("userUpdateEmailVerify"), eq(PROJECT_ID), anyString())).thenReturn(true);
        when(tokenVerifyStore.createToken(anyString())).thenReturn(new TokenVerifyStore.Token("target", "code", 1L));

        UserResource.Config config = mock(UserResource.Config.class);
        when(config.sendOnEmailChangedEmailIfLastChangeGreaterThan()).thenReturn(Duration.ofDays(7));
        resource.securityContext = securityContext;
        resource.sanitizer = mock(Sanitizer.class);
        inject("config", config);
        inject("userStore", userStore);
        inject("projectStore", projectStore);
        inject("voteStore", voteStore);
        inject("tokenVerifyStore", tokenVerifyStore);
        inject("notificationService", notificationService);
        inject("passwordUtil", passwordUtil);
        inject("signupEmailChallenge", signupEmailChallenge);
        inject("contentStore", contentStore);
        inject("authorUpdater", authorUpdater);
    }

    @Test
    public void passwordIsHashedAndEndsOtherSessions() {
        String planted = "$pbkdf2-sha512$2147483647$AAAA$AAAA";
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().password(planted).build());
        assertHashed(planted, "me", update("me").getPassword());
        verify(userStore).revokeSessions(PROJECT_ID, "me", Optional.of("session"));
    }

    @Test
    public void passwordCanBeRemoved() {
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().password("").build());
        assertEquals("", update("me").getPassword());
        verify(userStore).revokeSessions(PROJECT_ID, "me", Optional.of("session"));
    }

    @Test
    public void adminPasswordIsHashedAndEndsAllSessions() {
        loginAs(Role.PROJECT_ADMIN);
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().password("pw").build());
        assertHashed("pw", "other", updateAdmin("other").getPassword());
        verify(userStore).revokeSessions(PROJECT_ID, "other", Optional.empty());
    }

    @Test
    public void unrelatedUpdateKeepsSessions() {
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().name("name").email(OWN_EMAIL).build());
        assertNull(update("me").getPassword());
        verify(userStore, never()).revokeSessions(any(), any(), any());
        verifyNoInteractions(notificationService);
    }

    @Test
    public void emailChangeEndsOtherSessionsAndNotifiesPreviousAddress() {
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email("new@example.com").build());
        assertEquals("new@example.com", update("me").getEmail());
        verify(userStore).revokeSessions(PROJECT_ID, "me", Optional.of("session"));
        verify(notificationService).onEmailChanged(any(), any(), eq(OWN_EMAIL), eq(true), eq(false));
    }

    @Test
    public void adminEmailChangeNotifiesPreviousAddress() {
        loginAs(Role.PROJECT_ADMIN);
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().email("new@example.com").build());
        verify(userStore).revokeSessions(PROJECT_ID, "other", Optional.empty());
        verify(notificationService).onEmailChanged(any(), any(), eq("other@example.com"), eq(false), eq(false));
    }

    @Test
    public void emailChangeOutsideAllowedDomainsIsRejected() {
        emailSignup(EmailSignup.VerificationEnum.NONE, ImmutableList.of("example.com"));
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.userUpdate(PROJECT_ID, "me",
                UserUpdate.builder().email("me@other.com").build()));
        assertNotUpdated();
    }

    @Test
    public void emailChangeNeedsCodeWhenVerificationIsRequired() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        UserUpdate request = UserUpdate.builder().name("name").email("new@example.com").build();
        resource.userUpdate(PROJECT_ID, "me", request);
        verify(notificationService).onEmailVerify(any(), eq("new@example.com"), eq("code"));
        assertNull(update("me").getEmail());
        assertEquals("name", update("me").getName());
        verify(userStore, never()).revokeSessions(any(), any(), any());

        UserUpdate requestWithCode = request.toBuilder().emailVerification("code").build();
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.userUpdate(PROJECT_ID, "me", requestWithCode));

        when(tokenVerifyStore.useToken("code", "userUpdateEmailVerify/" + PROJECT_ID + "/me/new@example.com")).thenReturn(true);
        resource.userUpdate(PROJECT_ID, "me", requestWithCode);
        verify(userStore).updateUser(argThat((UserModel u) -> "me".equals(u.getUserId())), argThat((UserUpdate u) -> "new@example.com".equals(u.getEmail())), eq(true));
        verify(notificationService).onEmailChanged(any(), any(), eq(OWN_EMAIL), eq(true), eq(true));
    }

    @Test
    public void undoingARecentEmailChangeGivesTheReplacedAddressNoWayBack() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        UserModel hijacked = userStore.getUser(PROJECT_ID, "me").get().toBuilder()
                .email("hijacker@example.com").emailVerified(true).emailChangedAt(Instant.now().minus(Duration.ofDays(1))).build();
        when(userStore.getUser(PROJECT_ID, "me")).thenReturn(Optional.of(hijacked));
        when(tokenVerifyStore.useToken("code", "userUpdateEmailVerify/" + PROJECT_ID + "/me/" + OWN_EMAIL)).thenReturn(true);
        UserUpdate undo = UserUpdate.builder().email(OWN_EMAIL).emailVerification("code").build();
        resource.userUpdate(PROJECT_ID, "me", undo);
        verify(notificationService).onEmailChanged(any(), any(), eq("hijacker@example.com"), eq(false), eq(true));

        when(userStore.getUser(PROJECT_ID, "me")).thenReturn(Optional.of(hijacked.toBuilder()
                .emailChangedAt(Instant.now().minus(Duration.ofDays(8))).build()));
        resource.userUpdate(PROJECT_ID, "me", undo);
        verify(notificationService).onEmailChanged(any(), any(), eq("hijacker@example.com"), eq(true), eq(true));
    }

    @Test
    public void codeIsNotSentAgainWithinCooldown() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        when(tokenVerifyStore.tryAcquireVerificationEmail("userUpdateEmailVerify", PROJECT_ID, "new@example.com")).thenReturn(false);
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email("new@example.com").build());
        assertNull(update("me").getEmail());
        verifyNoInteractions(notificationService);
    }

    @Test
    public void codeForNewEmailLeavesAccountRecoveryAlone() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email("new@example.com").build());
        verify(notificationService).onEmailVerify(any(), eq("new@example.com"), any());
        verify(tokenVerifyStore, never()).tryAcquireRecoveryEmail(any());
    }

    @Test
    public void refusedChallengeDoesNotUseUpTheCooldown() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        doThrow(new ApiException(Response.Status.TOO_MANY_REQUESTS)).when(signupEmailChallenge).require(any(), eq(PROJECT_ID));
        assertStatus(Response.Status.TOO_MANY_REQUESTS, () -> resource.userUpdate(PROJECT_ID, "me",
                UserUpdate.builder().email("new@example.com").build()));
        verify(tokenVerifyStore, never()).tryAcquireVerificationEmail(any(), any(), any());
        verifyNoInteractions(notificationService);
    }

    @Test
    public void emailCannotBeRemovedWhenVerificationIsRequired() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.userUpdate(PROJECT_ID, "me",
                UserUpdate.builder().email("").build()));
        assertNotUpdated();
    }

    @Test
    public void domainCaseDoesNotMatter() {
        emailSignup(EmailSignup.VerificationEnum.NONE, ImmutableList.of("Example.com"));
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email("New@EXAMPLE.com").build());
        verify(tokenVerifyStore).createToken("userUpdateEmailVerify/" + PROJECT_ID + "/me/new@example.com");
    }

    @Test
    public void guestCannotAddEmailWhenSignupIsClosed() {
        user("me", null, null);
        emailSignup = EmailSignup.builder().verification(EmailSignup.VerificationEnum.NONE).mode(EmailSignup.ModeEnum.LOGINONLY).build();
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.userUpdate(PROJECT_ID, "me",
                UserUpdate.builder().email("new@example.com").build()));
        assertNotUpdated();
    }

    @Test
    public void moderatorCannotChangeCredentialsOrModeratorsOfOthers() {
        loginAs(Role.PROJECT_MODERATOR);
        for (UserUpdateAdmin update : ImmutableList.of(
                UserUpdateAdmin.builder().email("mod@evil.com").build(),
                UserUpdateAdmin.builder().email("").build(),
                UserUpdateAdmin.builder().password("pw").build(),
                UserUpdateAdmin.builder().isMod(true).build())) {
            assertStatus(Response.Status.FORBIDDEN, () -> resource.userUpdateAdmin(PROJECT_ID, "other", update.toBuilder()
                    .transactionCreate(new TransactionCreateAdmin(10L, null)).build()));
        }
        assertNotUpdated();
        verifyNoInteractions(voteStore);

        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder()
                .name("name").email("other@example.com").isMod(false).build());
        assertEquals("name", updateAdmin("other").getName());
    }

    @Test
    public void moderatorCanChangeOwnCredentialsUnlessExternal() {
        loginAs(Role.PROJECT_MODERATOR);
        resource.userUpdateAdmin(PROJECT_ID, "me", UserUpdateAdmin.builder().email("new@example.com").password("pw").build());
        verify(userStore).revokeSessions(PROJECT_ID, "me", Optional.of("session"));
        verify(notificationService).onEmailChanged(any(), any(), eq(OWN_EMAIL), eq(true), eq(false));

        user("me", "account", OWN_EMAIL);
        assertStatus(Response.Status.FORBIDDEN, () -> resource.userUpdateAdmin(PROJECT_ID, "me",
                UserUpdateAdmin.builder().email("new@example.com").build()));
    }

    @Test
    public void adminCanAppointModerator() {
        loginAs(Role.PROJECT_ADMIN);
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().isMod(true).build());
        assertEquals(Boolean.TRUE, updateAdmin("other").getIsMod());
    }

    @Test
    public void appointingModeratorRevokesUnprovenAccessFirst() {
        loginAs(Role.PROJECT_ADMIN);
        when(userStore.revokeUnprovenAccess(any())).thenAnswer(call -> Optional.of(call.getArgument(0)));
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().isMod(true).build());
        InOrder order = inOrder(userStore, notificationService);
        order.verify(userStore).revokeUnprovenAccess(any());
        order.verify(userStore).updateUser(eq(PROJECT_ID), eq("other"), any(UserUpdateAdmin.class));
        order.verify(notificationService).onModInvite(any(), any());

        user("guest", null, null);
        resource.userUpdateAdmin(PROJECT_ID, "guest", UserUpdateAdmin.builder().isMod(true).build());
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().name("name").build());
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().isMod(false).build());
        verify(userStore, times(1)).revokeUnprovenAccess(any());
    }

    @Test
    public void appointingModeratorUnderNewEmailRevokesAfterEmailChange() {
        loginAs(Role.PROJECT_ADMIN);
        UserModel changed = userStore.getUser(PROJECT_ID, "other").get().toBuilder().email("new@example.com").build();
        when(userStore.updateUser(anyString(), anyString(), any(UserUpdateAdmin.class)))
                .thenReturn(new UserStore.UserAndIndexingFuture(changed, Futures.immediateFuture(null)));
        when(userStore.revokeUnprovenAccess(changed)).thenReturn(Optional.of(changed));
        resource.userUpdateAdmin(PROJECT_ID, "other", UserUpdateAdmin.builder().isMod(true).email("new@example.com").password("pw").build());
        InOrder order = inOrder(userStore, notificationService);
        order.verify(userStore).updateUser(PROJECT_ID, "other", UserUpdateAdmin.builder().email("new@example.com").build());
        order.verify(userStore).revokeUnprovenAccess(changed);
        order.verify(userStore).updateUser(eq(PROJECT_ID), eq("other"), argThat((UserUpdateAdmin u) -> u.getIsMod() == Boolean.TRUE && u.getPassword() != null));
        order.verify(notificationService).onModInvite(any(), eq(changed));
    }

    @Test
    public void moderatorCannotDeleteOtherModeratorsOrTeammates() {
        loginAs(Role.PROJECT_MODERATOR);
        UserModel other = userStore.getUser(PROJECT_ID, "other").get();
        when(userStore.getUser(PROJECT_ID, "other")).thenReturn(Optional.of(other.toBuilder().isMod(true).build()));
        user("teammate", "account", "teammate@example.com");
        when(projectStore.getProject(PROJECT_ID, true).get().isAdmin("account")).thenReturn(true);
        assertStatus(Response.Status.FORBIDDEN, () -> resource.userDeleteAdmin(PROJECT_ID, "other"));
        assertStatus(Response.Status.FORBIDDEN, () -> resource.userDeleteAdmin(PROJECT_ID, "teammate"));
        verify(userStore, never()).deleteUsers(any(), any());

        user("spammer", "guid", "spam@example.com");
        resource.userDeleteAdmin(PROJECT_ID, "spammer");
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("spammer"));
        UserModel me = userStore.getUser(PROJECT_ID, "me").get();
        when(userStore.getUser(PROJECT_ID, "me")).thenReturn(Optional.of(me.toBuilder().isMod(true).build()));
        when(voteStore.voteListByUser(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(), Optional.empty()));
        when(voteStore.expressListByUser(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(), Optional.empty()));
        when(voteStore.fundListByUser(any(), any(), any())).thenReturn(new VoteStore.ListResponse<>(ImmutableList.of(), Optional.empty()));
        resource.userDeleteAdmin(PROJECT_ID, "me");
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("me"));
        loginAs(Role.PROJECT_ADMIN);
        resource.userDeleteAdmin(PROJECT_ID, "other");
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("other"));
    }

    @Test
    public void deletedUserIsUnsubscribedFromCategories() {
        loginAs(Role.PROJECT_ADMIN);
        UserModel other = userStore.getUser(PROJECT_ID, "other").get().toBuilder().subscribedCategoryIds(ImmutableSet.of("category")).build();
        when(userStore.getUsers(PROJECT_ID, ImmutableList.of("other"))).thenReturn(ImmutableMap.of("other", other));
        resource.userDeleteAdmin(PROJECT_ID, "other");
        verify(voteStore).vote(PROJECT_ID, "other", "category", VoteStore.VoteValue.None);
    }

    @Test
    public void memberMatchedByImportCanChangeCredentials() {
        user("me", "gh-123", OWN_EMAIL);
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().name("name").email("new@example.com").password("pw").build());
        assertEquals("new@example.com", update("me").getEmail());
        user("me", "guid", OWN_EMAIL);
        assertStatus(Response.Status.BAD_REQUEST, () -> resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().password("pw").build()));
    }

    @Test
    public void adminResponseHasNoIntercomIdentity() {
        user("other", "guid", "other@example.com");
        assertNull(resource.userGetAdmin(PROJECT_ID, "other").getIntercomIdentity());
        user("me", "guid", OWN_EMAIL);
        assertEquals("hash", resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().emailNotify(true).build()).getIntercomIdentity());
    }

    @Test(timeout = 10_000L)
    public void bulkDeleteFollowsAllPages() {
        when(userStore.searchUsers(any(), any(), anyBoolean(), eq(Optional.empty()), any()))
                .thenReturn(new UserStore.SearchUsersResponse(ImmutableList.of("a", "b"), Optional.of("cursor"), 3L, false));
        when(userStore.searchUsers(any(), any(), anyBoolean(), eq(Optional.of("cursor")), any()))
                .thenReturn(new UserStore.SearchUsersResponse(ImmutableList.of("c"), Optional.empty(), 3L, false));
        resource.userDeleteBulkAdmin(PROJECT_ID, UserSearchAdmin.builder().build());
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("a", "b", "c"));
    }

    @Test(timeout = 10_000L)
    public void bulkDeleteOnlyDeletesActualMatches() {
        when(userStore.searchUsers(any(), any(), anyBoolean(), any(), any()))
                .thenReturn(new UserStore.SearchUsersResponse(ImmutableList.of("a", "b", "c", "gone"), Optional.empty(), 4L, false));
        when(userStore.getUsers(eq(PROJECT_ID), any())).thenReturn(ImmutableMap.of(
                "a", storedUser("a", null, "John@acme.com"),
                "b", storedUser("b", null, "jane@acme.com"),
                "c", storedUser("c", null, "other@example.com").toBuilder().isMod(true).build()));
        resource.userDeleteBulkAdmin(PROJECT_ID, UserSearchAdmin.builder().searchText("john@acme.com").build());
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("a"));
        resource.userDeleteBulkAdmin(PROJECT_ID, UserSearchAdmin.builder().isMod(false).build());
        verify(userStore).deleteUsers(PROJECT_ID, ImmutableList.of("a", "b"));
        resource.userDeleteBulkAdmin(PROJECT_ID, UserSearchAdmin.builder().searchText("nobody").build());
        verify(userStore, times(2)).deleteUsers(any(), any());
    }

    @Test
    public void changedSpellingOfEmailIsNoNewEmail() {
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email(OWN_EMAIL.toUpperCase()).build());
        assertEquals(OWN_EMAIL.toUpperCase(), update("me").getEmail());
        verify(userStore, never()).revokeSessions(any(), any(), any());
        verifyNoInteractions(notificationService);
    }

    @Test
    public void lookAlikeEmailIsNewEmail() {
        user("me", null, "ceo@w\u0131kimedia.org");
        emailSignup(EmailSignup.VerificationEnum.REQUIRED, null);
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().email("ceo@wikimedia.org").build());
        verify(tokenVerifyStore).createToken("userUpdateEmailVerify/" + PROJECT_ID + "/me/ceo@wikimedia.org");
        assertNull(update("me").getEmail());
    }

    @Test
    public void failedDeletionCanBeRepeated() {
        when(voteStore.voteListByUser(any(), any(), any())).thenThrow(new IllegalStateException("throttled"));
        assertThrows(IllegalStateException.class, () -> resource.userDelete(PROJECT_ID, "me"));
        verify(userStore).revokeSessions(PROJECT_ID, "me", Optional.of("session"));
        verify(userStore, never()).revokeSessions(PROJECT_ID, "me", Optional.empty());
        verify(userStore, never()).deleteUsers(any(), any());
    }

    @Test
    public void removedPictureIsDeleted() {
        UserModel before = storedUser("me", null, OWN_EMAIL).toBuilder().pic("uploaded").picUrl("https://example.com/pic").build();
        UserModel after = before.toBuilder().pic("").picUrl("").build();
        when(userStore.getUser(PROJECT_ID, "me")).thenReturn(Optional.of(before));
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().name("me").build());
        verifyNoInteractions(contentStore);
        doReturn(new UserStore.UserAndIndexingFuture(after, Futures.immediateFuture(null)))
                .when(userStore).updateUser(any(UserModel.class), any(UserUpdate.class), anyBoolean());
        doThrow(new IllegalStateException("denied")).when(contentStore).deleteProfilePics(any(), any());
        resource.userUpdate(PROJECT_ID, "me", UserUpdate.builder().pic("").picUrl("").build());
        verify(contentStore).deleteProfilePics(PROJECT_ID, ImmutableList.of("me"));
        verify(authorUpdater).onUserUpdated(before, after);
    }

    @Test
    public void createdDateIsKept() {
        loginAs(Role.PROJECT_ADMIN);
        Instant created = Instant.parse("2021-03-04T00:00:00Z");
        UserCreateAdmin create = UserCreateAdmin.builder().name("Ann").email("ann@example.com").created(created).build();
        when(userStore.genUserId(any())).thenReturn("ann");
        assertEquals(created, resource.userCreateAdmin(PROJECT_ID, create).getCreated());
        for (Instant invalid : new Instant[]{Instant.now().plus(Duration.ofHours(1)), Instant.EPOCH, Instant.parse("0001-01-01T00:00:00Z")}) {
            Instant createdNow = resource.userCreateAdmin(PROJECT_ID, create.toBuilder().created(invalid).build()).getCreated();
            assertTrue(Duration.between(createdNow, Instant.now()).abs().getSeconds() < 60);
        }

        // Would be refused as someone from before the rules were narrowed
        ProjectStore.Project project = projectStore.getProject(PROJECT_ID, true).get();
        when(project.getVersionedConfigAdmin().getConfig().getUsers().getOnboarding().getVisibility()).thenReturn(Onboarding.VisibilityEnum.PRIVATE);
        when(project.getModel().getAccessRestrictedAt()).thenReturn(Instant.now().minus(Duration.ofDays(1)));
        emailSignup(EmailSignup.VerificationEnum.NONE, ImmutableList.of("acme.com"));
        assertTrue(resource.userCreateAdmin(PROJECT_ID, create).getCreated().isAfter(Instant.now().minusSeconds(60)));
    }

    private void loginAs(String role) {
        when(securityContext.isUserInRole(role)).thenReturn(true);
    }

    private void emailSignup(EmailSignup.VerificationEnum verification, ImmutableList<String> allowedDomains) {
        emailSignup = EmailSignup.builder()
                .mode(EmailSignup.ModeEnum.SIGNUPANDLOGIN)
                .verification(verification)
                .allowedDomains(allowedDomains)
                .build();
    }

    private void user(String userId, String ssoGuid, String email) {
        when(userStore.getUser(PROJECT_ID, userId)).thenReturn(Optional.of(storedUser(userId, ssoGuid, email)));
    }

    private static UserModel storedUser(String userId, String ssoGuid, String email) {
        return new UserModel(
                PROJECT_ID, userId, ssoGuid, null, userId, email,
                null, null, null, null, true, 0, null, null, null, Instant.now(),
                null, null, null, null, null, null, null, ImmutableSet.of());
    }

    private UserUpdate update(String userId) {
        ArgumentCaptor<UserUpdate> captor = ArgumentCaptor.forClass(UserUpdate.class);
        verify(userStore).updateUser(argThat((UserModel u) -> userId.equals(u.getUserId())), captor.capture(), anyBoolean());
        return captor.getValue();
    }

    private UserUpdateAdmin updateAdmin(String userId) {
        ArgumentCaptor<UserUpdateAdmin> captor = ArgumentCaptor.forClass(UserUpdateAdmin.class);
        verify(userStore).updateUser(eq(PROJECT_ID), eq(userId), captor.capture());
        return captor.getValue();
    }

    private void assertHashed(String password, String userId, String stored) {
        assertTrue(stored, stored.startsWith("$pbkdf2-sha512$210000$"));
        assertTrue(passwordUtil.verify(PasswordUtil.Type.USER, password, userId, stored));
    }

    private void assertNotUpdated() {
        verify(userStore, never()).updateUser(any(), any(UserUpdate.class), anyBoolean());
        verify(userStore, never()).updateUser(any(), any(), any(UserUpdateAdmin.class));
    }

    private static void assertStatus(Response.Status status, Runnable call) {
        assertEquals(status, assertThrows(ApiException.class, call::run).getStatus());
    }

    private void inject(String name, Object value) throws Exception {
        Field field = UserResource.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(resource, value);
    }
}
