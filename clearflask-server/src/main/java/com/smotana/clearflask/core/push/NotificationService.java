// SPDX-FileCopyrightText: 2019-2022 Matus Faro <matus@smotana.com>
// SPDX-License-Identifier: Apache-2.0
package com.smotana.clearflask.core.push;

import com.google.common.collect.ImmutableList;
import com.smotana.clearflask.api.model.ConfigAdmin;
import com.smotana.clearflask.api.model.NotifySubscribers;
import com.smotana.clearflask.store.CommentStore.CommentModel;
import com.smotana.clearflask.store.IdeaStore.IdeaModel;
import com.smotana.clearflask.store.ProjectStore.InvitationModel;
import com.smotana.clearflask.store.ProjectStore.Project;
import com.smotana.clearflask.store.UserStore.UserModel;
import com.smotana.clearflask.store.VoteStore.TransactionModel;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Value;

import java.time.Instant;
import java.util.Optional;

import static com.smotana.clearflask.store.AccountStore.Account;

public interface NotificationService {

    void onStatusOrResponseChanged(ConfigAdmin configAdmin, IdeaModel idea, boolean statusChanged, boolean responseChanged, Optional<UserModel> senderOpt);

    void onCreditChanged(ConfigAdmin configAdmin, UserModel user, TransactionModel transaction);

    void onCommentReply(ConfigAdmin configAdmin, IdeaModel idea, Optional<CommentModel> parentCommentOpt, CommentModel comment, UserModel sender);

    void onForgotPassword(ConfigAdmin configAdmin, UserModel user);

    void onAccountSignup(Account account);

    void onAdminForgotPassword(Account account, String resetToken);

    void onAdminForgotPasswordOauth(Account account);

    void onTrialEnding(Account account, Instant trialEnd);

    void onTrialEnded(Account account, boolean hasPaymentMethod);

    void onInvoicePaymentSuccess(String accountId, String accountEmail, String invoiceIdStr, Optional<String> hostedInvoiceUrlOpt, boolean isCardExpiringSoon);

    /** @param confirmUrlOpt where the customer can confirm the payment, if the bank requires it */
    void onPaymentFailed(String accountId, String accountEmail, double amount, boolean requiresAction, boolean hasPaymentMethod, Optional<String> confirmUrlOpt);

    void onModInvite(ConfigAdmin configAdmin, UserModel user);

    void onTeammateInvite(InvitationModel invitation);

    /** @param canRecover Whether the previous address receives a link to sign back in */
    void onEmailChanged(ConfigAdmin configAdmin, UserModel user, String oldEmail, boolean canRecover, boolean newEmailVerified);

    void onEmailVerify(ConfigAdmin configAdmin, String email, String token);

    void onEmailLogin(ConfigAdmin configAdmin, UserModel user, String token);

    void onPostCreated(Project project, IdeaModel idea, NotifySubscribers notifySubscribers, UserModel author);

    void onPostCreatedOnBehalfOf(Project project, IdeaModel idea, UserModel author);

    void onDigest(Account account, Digest projects);

    void onProjectDeletionImminent(Account account);

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class Digest {
        String from;
        String to;
        ImmutableList<DigestProject> projects;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class DigestProject {
        UserModel author;
        String name;
        String link;
        ImmutableList<DigestSection> sections;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class DigestSection {
        String sectionName;
        ImmutableList<DigestItem> items;
    }

    @Value
    @Builder(toBuilder = true)
    @AllArgsConstructor
    class DigestItem {
        String text;
        String link;
    }
}
