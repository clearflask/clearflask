# Admin signup email verification

Status: approved by the owner for release on 2026-12-26.

## Behaviour

Property: `com.smotana.clearflask.web.security.AdminEmailVerification$Config.mode`.
Values: `off`, `optional`, `mandatory`; default `mandatory` for new admin signups.

| Mode | Send at signup | Continue before verifying | Account settings |
| --- | --- | --- | --- |
| off | No | Yes | Verified/unverified status and manual verification |
| optional | Yes | Yes | Verified/unverified status and resend |
| mandatory | Yes | Verification screen only | Resend, verification completion and logout available |

Portal user signup is unchanged. Password signup and OAuth signup both participate. All new OAuth accounts also prove mailbox ownership using the verification email; provider names and returned email strings do not set the verified flag.

Persist a server-owned email verification flag, expose verification status and effective access requirements to the authenticated owner, and never accept verification state in signup/profile request bodies. Existing accounts must not be marked verified automatically. Owner decision: preserve existing admin access. Legacy accounts remain visibly unverified (null persisted flag) but are not gated by mandatory mode; all newly created accounts persist an explicit false flag until ownership is proved. Persist the signup requirement separately so accounts created in off or optional mode retain access when mandatory mode is later enabled. Invitation acceptance still requires verification for legacy accounts.

## Verification and account ownership

Use a distinct purpose in the existing hashed, expiring, single-use token store. Bind each token to the account ID and its canonical email, not email alone. Verification requires an authenticated matching account and an explicit POST. An unsolicited email click must not verify an attacker-created account in another user's browser. Links show a confirmation page; GET requests and email scanners do not consume tokens. Put the token in a URL fragment and remove it from browser history before requests to avoid server request-log and referrer leakage.

Persist resend cooldowns atomically per account, combine them with existing request/IP rate limits, return useful retry guidance, and allow delivery retries after transport failures. Verification links expire; invalid, expired and reused links get a recoverable UI and resend action. Verification completion refreshes the account from the server and unlocks access without a second signup.

Mandatory gating is enforced server-side for dashboard/project administration and API keys, with a small explicit allowlist for account binding, verification, resend, logout and recovery. The dashboard and signup pages use the same effective requirement. Superadmin assignment does not bypass verification for new unverified signups.

## Invitation security and email identity

Every project-admin grant requires verified mailbox ownership, including when signup verification mode is off or optional. Signup with an invitation creates no membership and consumes no invitation until verification succeeds; preserve pending invitation context and validate it again at final acceptance. Reject wrong-account verification and mismatched invitation emails without consuming either invitation or unrelated tokens. Check verified identity at the shared store boundary, not only in REST resource handlers.

Canonicalize admin email identity consistently for registration, lookup and invitation comparison. Preserve original address for display and password hash compatibility. Use canonical ownership claims with conditional writes so case variants cannot register a second admin identity. Legacy case-duplicate accounts need explicit collision handling; never merge accounts or assign verification based on matching strings.

## Implementation map

- Account store/model: persisted verification state, conditional verification update, durable resend cooldown and canonical identity uniqueness.
- `AdminEmailVerification`: mode policy, token purpose/binding, resend and verification orchestration.
- Account REST/OpenAPI: verify and resend endpoints, effective account verification state. Regenerate all API clients and include endpoint references in main, admin and docs specifications.
- Authentication filter: restricted access for accounts gated by mandatory verification, covering session, API-key, OAuth and superadmin paths.
- Notification service: dedicated admin verification template with a configured application origin.
- Frontend: verification confirmation/waiting/error page; signup/login routing; account settings badge and resend; optional non-blocking notice; preserve pending invitation/return context.
- Documentation: property values/defaults, SMTP setup, existing-user rollout and invitation enforcement.

## Validation and review gate

1. Unit/store tests: all modes, server-owned flag, legacy records, authenticated token/account/email binding, expiry/replay, concurrent redemption/resend, durable throttling, mail failure, verified OAuth trust checks, canonical collisions, unchanged password compatibility.
2. Resource/auth tests: mandatory account can only bind/verify/resend/logout/recover; API-key and superadmin routes cannot bypass the gate; optional/off can continue; both invitation redemption paths reject unverified identities and case variants, preserve invitations on rejection and grant access only after proof.
3. Frontend tests: status/resend states, submit/error/loading/cooldown, mandatory redirects, optional continuation, off behaviour, refresh/new tab, expired/wrong-account links and successful completion.
4. Run the required full Java 17 build and appropriate integration tests.
5. Run a real local ClearFlask server and frontend with isolated storage and a local SMTP inbox. Walk through each mode in a browser: signup, received mail, verify, continue onboarding, settings/resend, logout/login, duplicate signup, wrong password and invitation flows. Exercise API requests directly to confirm UI controls cannot be bypassed.
6. Capture screenshots of signup, mandatory verification, optional continuation, unverified settings/resend, verification success and verified settings. Include test outcomes and any remaining limitations.
7. Present screenshots and evidence to the owner.

## Validation evidence (in progress)

- Final `mvn -o clean install -DskipITs` passes for all eight modules (Java 17): 433 backend tests and 21 frontend UI tests, plus Connect smoke tests and ban-list checks. Integration tests remain excluded by `-DskipITs`; the real local browser flow is still pending the approval below.
- Focused security suite: 43 passing tests covering signup policy, persisted state, invitation ownership, session/API-key gating, expired tokens and concurrent redemption.
- Added conditional token deletion after the concurrent embedded DynamoDB test exposed multiple successful redemptions without a condition; the test now admits exactly one success.
- Real SMTP socket test confirms acknowledgement arrives before verification delivery returns; disabled and rate-limited delivery fails explicitly. Both delivery tests pass.
- Frontend verification and settings tests: 15 passing, including optional/off continuation, mandatory gating, invitation return, explicit confirmation, wrong account, expiry, resend failure and cooldown.
- Real local browser walkthrough (2026-11-21) on the platform stack with isolated volumes and a captured SMTP inbox, one fresh account per mode:
  - Mandatory: signup lands on the verification screen and the verification email arrives. Before verification the session can bind, but project config, billing, account updates and superadmin endpoints all return 403 "Verify your email address to continue"; navigating to `/dashboard` redirects back to `/verify-email`. A wrong password shows "Email or password incorrect". Opening the link while signed in shows an explicit confirm button; confirming shows "Email verified", continues to onboarding, unlocks the gated endpoints, and settings show the verified badge.
  - Optional: signup continues straight to onboarding with a "We sent you a verification email" notice and a Verify email action; settings show "Not verified" with resend under cooldown.
  - Off: signup continues with no notice and no verification email (only the welcome email is sent); settings offer "Send verification email".
  - Mode change: an account created in off mode keeps full access after the server is switched to mandatory (`emailVerificationRequired=false`), matching the persisted signup requirement.
  - Duplicate signup with an existing email is rejected with "Email already in use".
  - Screenshots: signup form, mandatory verification screen, confirm-from-link, verified, verified settings, optional continuation, optional onboarding, home, roadmap and mobile settings with the full-width banner, off settings.
- Fixed during the walkthrough: (1) on plain-HTTP hosts without a registrable domain (localhost, IP addresses) the legacy domain-cookie clean-up was emitted after the session cookie with the same name, so the browser deleted the new session and sign-in was lost on reload. Fixed separately on master (clean-up first) with a regression test; affects self-host installs served over HTTP on an IP or localhost, not HTTPS deployments. (2) The optional-mode notice was injected into the first layout section, which on Settings is the narrow menu and on Roadmap is a single column, so it rendered squeezed. It is now a full-width banner slot on `Layout` between the toolbar and the sections, independent of section arrangement. Measured in the browser on home, feedback, explore, roadmap, changelog, users, account and project settings: one banner, full viewport width (1280px), 49px tall, no page overflow; at 390px wide it wraps to three lines at full width.
- Second browser walkthrough (2026-12-26) on current master, against a real server, database and local mail catcher:
  - Invitations: signing up with a different email is refused; signing up with the invited email grants nothing until the mailbox is proved; verifying alone grants nothing until the invitation is accepted; an account created in off mode cannot accept before verifying.
  - Links: tampered tokens, links of another account and case variants of a registered email are refused; a used link is harmless; resend and its cooldown work.
  - Modes: optional and off continue to the dashboard; switching to mandatory later does not lock out existing accounts.
- Fixed during that walkthrough: (1) an unverified user reopening their invitation saw "Invitation expired", viewing an invitation is now allowed; (2) new self-hosted installs could not register any account because a registration CAPTCHA was required by default while the CAPTCHA provider is disabled, it is now opt-in; (3) Google sign-in links to an existing verified account when Google asserts that the email is verified.
- Not walked through in the browser: Google and GitHub signup.
