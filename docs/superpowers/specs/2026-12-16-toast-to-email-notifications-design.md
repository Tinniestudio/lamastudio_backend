# Toast → Email Notification Migration

**Date:** 2026-12-16
**Repos affected:** `server` (api-service), `tinniestudio-client-web`
**Status:** Approved design, pending implementation plan

## Problem

`tinniestudio-client-web` surfaces nearly all user feedback through Toastify popups —
successes, failures, and routine UI acknowledgments alike. The product goal (recorded in
`tinniestudio-client-web/CLAUDE.md`) is to remove toast feedback entirely and have the
important, "main" operations (login, signup, card payment, subscription switch, and similar
account/security/billing actions) notified via email instead, using the backend's existing
notification system rather than an on-page popup.

Toast feedback for **errors/failures stays** — email is too slow for synchronous feedback
(e.g. a user sitting on the login page after a wrong password can't wait on their inbox). Only
`toast.success(...)` call sites are in scope; `toast.error(...)` call sites are explicitly
out of scope and keep their current inline/toast treatment.

## Existing infrastructure (no new plumbing needed)

The backend already has a complete event → template → channel → delivery pipeline:

- `DomainEnums.NotificationEventType` — the set of events the system knows how to notify about.
- `NotificationTemplate` (table `notification_templates`, unique on `(event_type, channel)`) —
  holds the title/body copy per event per channel, admin-editable via
  `AdminNotificationTemplateController`. **Templates for existing event types are not seeded by
  migration** — they're created manually through the admin API. `NotificationServiceImpl.
  sendNotification(...)` silently no-ops (just a `log.debug`) if no active template exists for
  an event type, so adding an event type without also ensuring a template exists would look like
  nothing happened — no toast, no email, no error.
- `NotificationServiceImpl.sendNotification(userId, eventType, referenceType, referenceId,
  placeholders)` — looks up templates for the event, applies placeholders, and for
  `NotificationChannel.EMAIL` templates calls `ResendEmailService.sendEmail(...)` directly
  (not written to the `notifications` table — that table is for in-app/bell notifications only).
- `NotificationPreferenceRepository` — per-user, per-(channel, eventType) opt-out, already
  respected by `sendNotification`.

This design adds new `NotificationEventType` values for the actions below, and — because
templates aren't normally seeded by migration — a dedicated migration that seeds a default
`EMAIL` template for each *new* event type, so the feature works immediately on deploy without
requiring a manual admin step first. `DEVICE_LOGGED_OUT` already exists end-to-end (event type,
template convention, and the `NotificationConsumer.handleDeviceLoggedOut` call site) — it needs
no backend change, only its frontend toast removed.

## New NotificationEventType values and call sites

| Event type | Backend call site | Replaces toast(s) |
|---|---|---|
| `LOGIN_SUCCESS` | `AuthService.login(...)` (password path) and the Google OAuth success path in `OAuth2Service` | `LoginClient.tsx:89,121` |
| `PASSWORD_CHANGED` | `UserProfileServiceImpl.changePassword(...)` | `ProfilePanelSecurity.tsx:85` |
| `PASSWORD_RESET_COMPLETED` | `AuthService.resetPassword(...)` | `ResetPasswordClient.tsx:35` |
| `PROFILE_UPDATED` | `UserProfileServiceImpl.updateProfile(...)` | `AccountClient.tsx:55` |
| `AVATAR_UPDATED` | `UserProfileServiceImpl.setAvatarByUrl(...)` and `confirmAvatarUpload(...)` | `AccountClient.tsx:65`, `ProfilePanelAvatar.tsx:65,82,133` |
| `SUBSCRIPTION_STARTED` | `SubscriptionServiceImpl.confirmPaymentSetup(...)`, new-subscriber/trial branch | `SubscriptionPlansPanel.tsx:117,145` (plan pick + "Card saved — trial started") |
| `SUBSCRIPTION_PLAN_CHANGED` | `SubscriptionServiceImpl.switchPlan(...)` | `SubscriptionPlansPanel.tsx:117` (existing-subscriber branch — same toast text, different backend path) |
| `SUBSCRIPTION_AUTO_RENEW_ENABLED` | `SubscriptionServiceImpl.enableCard(...)` | `ProfilePanelSubscription.tsx:183` ("Auto-renewal turned back on") **and** `BillingGate.tsx:124` ("Card re-enabled!") — same backend method, one event, one email covering both UI entry points |
| `SUBSCRIPTION_AUTO_RENEW_DISABLED` | `SubscriptionServiceImpl.disableCard(...)` | `ProfilePanelSubscription.tsx:170` ("Auto-renewal turned off...") |
| `PAYMENT_METHOD_SAVED` | `SubscriptionServiceImpl.confirmPaymentSetup(...)`, existing-subscriber/retry-with-new-card branch | `ProfilePanelSubscription.tsx:207`, `BillingGate.tsx:101` (both "Card saved!") |
| `PAYMENT_SUCCEEDED` | `SubscriptionServiceImpl.retryPayment(...)` | `BillingGate.tsx:112` ("Payment succeeded!") |

`DEVICE_LOGGED_OUT` (existing, unchanged) replaces `ProfilePanelSecurity.tsx:54`.

Note on `SubscriptionPlansPanel.tsx:117`: the same toast text is reached via two different
mutation branches (new subscription vs. plan switch for an existing subscriber) — the backend
call site determines whether `SUBSCRIPTION_STARTED` or `SUBSCRIPTION_PLAN_CHANGED` fires; the
frontend toast removal is the same either way.

Exact call-site line numbers for the Java side (which method branch fires which event, request
object shapes, placeholder values) are left to the implementation plan — this table establishes
the mapping, not line-level patches.

## Frontend: full toast.success disposition

Every `toast.success(...)` call site in `tinniestudio-client-web`, and its disposition:

**Removed, replaced by email (see table above):**
Login (`LoginClient.tsx:89,121`), password changed (`ProfilePanelSecurity.tsx:85`), password
reset completed (`ResetPasswordClient.tsx:35`), device signed out (`ProfilePanelSecurity.tsx:54`
— existing event), profile updated (`AccountClient.tsx:55`), avatar updated
(`AccountClient.tsx:65`, `ProfilePanelAvatar.tsx:65,82,133`), subscription started
(`SubscriptionPlansPanel.tsx:117,145`), plan changed (`SubscriptionPlansPanel.tsx:117`),
auto-renew enabled (`ProfilePanelSubscription.tsx:183`, `BillingGate.tsx:124`), auto-renew
disabled (`ProfilePanelSubscription.tsx:170`), card saved (`ProfilePanelSubscription.tsx:207`,
`BillingGate.tsx:101`), payment succeeded (`BillingGate.tsx:112`).

**Removed, no replacement (goes silent):**
- `AccountClient.tsx:118` — "Verification link sent": redundant with the verification email
  itself, which is the real notification (`AuthService` already calls
  `emailService.sendVerificationEmail(...)`).
- `RegisterClient.tsx:53` — "Registration successful! Verify your email...": same reasoning —
  `register()` already sends the verification email; a second "signup successful" email would
  be a near-duplicate.
- `VerifyEmailClient.tsx:33` — "Email verified successfully": the user is actively in the
  verification flow (just clicked an email link); no value in another email.
- `ForgotPasswordClient.tsx:30` — "Check your inbox! If an account exists...": the reset-link
  email already sent by `AuthService` is the real notification.
- `DownloadBanner.tsx:35` — "Welcome to TinnieStudio! Check your inbox...": same reasoning,
  points at an email that's already sent separately.
- `useToggleFavorite.ts:85` — "Added/removed from list": explicitly excluded — a favorite can
  be toggled rapidly (user double-checking, browsing quickly), and emailing every toggle would
  be a spam vector unrelated to the "main operations" this migration targets.

`toast.error(...)` call sites across the app are unchanged — errors keep inline/synchronous
feedback since email cannot serve as real-time error feedback.

## Migration (template seeding)

A new Flyway migration seeds one default `EMAIL`-channel `NotificationTemplate` row per new
event type (title + body copy derived from the toast text being replaced, written as proper
email copy rather than a one-line popup message — e.g. "Login successful!" becomes a short
"We noticed a new sign-in to your TinnieStudio account" email body). `is_active = true` so
these work immediately post-deploy. Copy can be refined later via the existing admin template
UI without another migration — the row just needs to exist.

## Error handling / edge cases

- `sendNotification` already isolates failures per-template (a failed email send for one event
  doesn't roll back the triggering action, logged and swallowed) — no new error handling needed
  on the backend side.
- If a user has disabled the `EMAIL` channel for a given event type via
  `NotificationPreference`, they get neither a toast (removed) nor an email (suppressed) for
  that action — this is a pre-existing, intentional behavior of the preference system, not a
  new gap introduced by this change. Worth calling out explicitly since it's a visible behavior
  change for anyone who has an existing preference row disabling one of these channels/events
  today (unlikely, since these event types are new, but the mechanism already exists).
- Frontend: removing a `toast.success(...)` call also means removing any now-dead imports
  (`toast` from the relevant library) where a file's only remaining `toast` usage was the
  removed success call — files that still have `toast.error(...)` keep the import.

## Testing

- **Backend**: new unit tests per changed service method, following the existing pattern seen
  in `NotificationServiceTest`/`NotificationConsumerTest` — verify `sendNotification` is called
  with the correct `eventType` and placeholders from each call site (login, password change,
  password reset, profile update, avatar update, subscription start/switch/auto-renew,
  payment). A migration test (or manual `flyway migrate` run) confirms the new templates insert
  cleanly against the `(event_type, channel)` unique constraint.
- **Frontend**: per the project's established testing approach (no test framework is installed
  in `tinniestudio-client-web`), verification is `tsc --noEmit` + `eslint` + manual exercise of
  each changed flow in a browser — not a new automated test suite.

## Out of scope

- `tinniestudio-partner-web` and `tinniestudio-admin-web` toast usage — this migration is scoped
  to `tinniestudio-client-web` only, per the originating `CLAUDE.md` note.
- In-app (bell/`NotificationBell`) notifications for these new event types — only the `EMAIL`
  channel template is seeded; an `IN_APP` template could be added later independently if wanted.
- Rewriting the admin template UI or notification preference UX.
