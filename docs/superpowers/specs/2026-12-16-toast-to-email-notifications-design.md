# Toast → Email Notification Migration

**Date:** 2026-12-16 (revised during implementation planning)
**Repos affected:** `server` (api-service), `tinniestudio-client-web`
**Status:** Approved design, pending implementation plan

## Problem

`tinniestudio-client-web` surfaces nearly all user feedback through Toastify popups
successes, failures, and routine UI acknowledgments alike. The product goal (recorded in
`tinniestudio-client-web/CLAUDE.md`) is to remove toast feedback entirely and have the
important, "main" operations (login, signup, card payment, subscription switch, and similar
account/security/billing actions) notified via email instead of an on-page popup.

Toast feedback for **errors/failures stays** email is too slow for synchronous feedback
(e.g. a user sitting on the login page after a wrong password can't wait on their inbox). Only
`toast.success(...)` call sites are in scope; `toast.error(...)` call sites are explicitly
out of scope and keep their current inline/toast treatment.

## Revision note

The original version of this doc assumed every new email would go through the backend's
`NotificationService`/`NotificationEventType`/`NotificationTemplate` pipeline. While mapping
exact call sites during implementation planning, two things came up that changed the approach:

1. **`PASSWORD_CHANGED` already exists.** `UserProfileServiceImpl.changePassword(...)` already
   calls `EmailService.sendPasswordChangedEmail(...)` today. The
   `ProfilePanelSecurity.tsx:85` toast is redundant with an email that's already sent same
   situation as the verification/reset-link toasts, not a new event to build.
2. **The codebase has two separate transactional-email mechanisms**, not one:
   - `EmailService` (`modules/auth/service/EmailService.java`) plain `@Async` methods with
     hardcoded HTML, called directly from the triggering service. Used today for verification,
     password-reset-link, and password-changed emails.
   - `NotificationService`/`NotificationTemplate` DB-stored, admin-editable copy, per-user
     channel preferences, routed through RabbitMQ + `NotificationConsumer`. Used today for
     content/ticket/account-moderation events and `DEVICE_LOGGED_OUT`.

   `EmailService` already has `sendSubscriptionActivatedEmail(...)` and
   `sendPaymentFailedEmail(...)` methods, but **neither is ever called**
   `SubscriptionServiceImpl`/`StripeServiceImpl` don't inject `EmailService` at all. These read
   as unfinished work: methods written for exactly the subscription moments this project cares
   about, never wired up.

   Decision: for every genuinely-new event below, extend `EmailService` with a new method
   (same style as the existing ones) and call it directly from the triggering service
   finishing the already-started pattern rather than building the heavier
   `NotificationEventType`/migration/RabbitMQ/`NotificationConsumer` path. Trade-off accepted:
   these new emails have no per-user opt-out and no admin-editable copy (`EmailService` has
   neither) acceptable since none of the _existing_ `EmailService` emails have that either,
   and reusing the established pattern loses no capability users of this app have ever had.

`DEVICE_LOGGED_OUT` is unaffected by this revision it already exists end-to-end on the
`NotificationService` path and needs no backend change, only its frontend toast removed.

## New EmailService methods and call sites

| New method on `EmailService`                                                                         | Called from                                                                                             | Replaces toast(s)                                                                                                                                                                  |
| ---------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `sendLoginNotificationEmail(to, name)`                                                               | `AuthService.login(...)` (password path) and the Google OAuth success path in `OAuth2Service`           | `LoginClient.tsx:89,121`                                                                                                                                                           |
| `sendPasswordResetCompletedEmail(to, name)`                                                          | `AuthService.resetPassword(...)`                                                                        | `ResetPasswordClient.tsx:35`                                                                                                                                                       |
| `sendProfileUpdatedEmail(to, name)`                                                                  | `UserProfileServiceImpl.updateProfile(...)`                                                             | `AccountClient.tsx:55`                                                                                                                                                             |
| `sendAvatarUpdatedEmail(to, name)`                                                                   | `UserProfileServiceImpl.setAvatarByUrl(...)` and `confirmAvatarUpload(...)`                             | `AccountClient.tsx:65`, `ProfilePanelAvatar.tsx:65,82,133`                                                                                                                         |
| `sendSubscriptionActivatedEmail(to, name, planName)` _(already exists, currently dead now wired up)_ | `SubscriptionServiceImpl.confirmPaymentSetup(...)`, new-subscriber/trial branch, and `.switchPlan(...)` | `SubscriptionPlansPanel.tsx:117,145` (both branches of this toast)                                                                                                                 |
| `sendAutoRenewEnabledEmail(to, name)`                                                                | `SubscriptionServiceImpl.enableCard(...)`                                                               | `ProfilePanelSubscription.tsx:183` ("Auto-renewal turned back on") **and** `BillingGate.tsx:124` ("Card re-enabled!") same backend method, one email covering both UI entry points |
| `sendAutoRenewDisabledEmail(to, name, endDate)`                                                      | `SubscriptionServiceImpl.disableCard(...)`                                                              | `ProfilePanelSubscription.tsx:170` ("Auto-renewal turned off...")                                                                                                                  |
| `sendPaymentMethodSavedEmail(to, name)`                                                              | `SubscriptionServiceImpl.confirmPaymentSetup(...)`, existing-subscriber/retry-with-new-card branch      | `ProfilePanelSubscription.tsx:207`, `BillingGate.tsx:101` (both "Card saved!")                                                                                                     |
| `sendPaymentSucceededEmail(to, name)`                                                                | `SubscriptionServiceImpl.retryPayment(...)`                                                             | `BillingGate.tsx:112` ("Payment succeeded!")                                                                                                                                       |

`DEVICE_LOGGED_OUT` (existing `NotificationService` path, unchanged) replaces
`ProfilePanelSecurity.tsx:54`. `PASSWORD_CHANGED` needs no new code the existing
`sendPasswordChangedEmail(...)` call already covers `ProfilePanelSecurity.tsx:85`; only the
toast is removed.

`SubscriptionPlansPanel.tsx:117`'s toast is reached via two different mutation branches (new
subscription vs. plan switch for an existing subscriber) both call the same
`sendSubscriptionActivatedEmail(...)`, since "your plan is now X" reads the same either way.

Exact line numbers and request/response shapes for each call site are implementation-plan
detail, not re-litigated here.

## Frontend: full toast.success disposition

Every `toast.success(...)` call site in `tinniestudio-client-web`, and its disposition:

**Removed, replaced by email (see table above):**
Login (`LoginClient.tsx:89,121`), password changed (`ProfilePanelSecurity.tsx:85` already
covered by the existing `sendPasswordChangedEmail`), password reset completed
(`ResetPasswordClient.tsx:35`), device signed out (`ProfilePanelSecurity.tsx:54` existing
`NotificationService` event), profile updated (`AccountClient.tsx:55`), avatar updated
(`AccountClient.tsx:65`, `ProfilePanelAvatar.tsx:65,82,133`), subscription started/plan changed
(`SubscriptionPlansPanel.tsx:117,145`), auto-renew enabled
(`ProfilePanelSubscription.tsx:183`, `BillingGate.tsx:124`), auto-renew disabled
(`ProfilePanelSubscription.tsx:170`), card saved (`ProfilePanelSubscription.tsx:207`,
`BillingGate.tsx:101`), payment succeeded (`BillingGate.tsx:112`).

**Removed, no replacement (goes silent):**

- `AccountClient.tsx:118` "Verification link sent": redundant with the verification email
  itself, which is the real notification (`AuthService` already calls
  `emailService.sendVerificationEmail(...)`).
- `RegisterClient.tsx:53` "Registration successful! Verify your email...": same reasoning
  `register()` already sends the verification email; a second "signup successful" email would
  be a near-duplicate.
- `VerifyEmailClient.tsx:33` "Email verified successfully": the user is actively in the
  verification flow (just clicked an email link); no value in another email.
- `ForgotPasswordClient.tsx:30` "Check your inbox! If an account exists...": the reset-link
  email already sent by `AuthService` is the real notification.
- `DownloadBanner.tsx:35` "Welcome to TinnieStudio! Check your inbox...": same reasoning,
  points at an email that's already sent separately.
- `useToggleFavorite.ts:85` "Added/removed from list": explicitly excluded a favorite can
  be toggled rapidly (user double-checking, browsing quickly), and emailing every toggle would
  be a spam vector unrelated to the "main operations" this migration targets.

`toast.error(...)` call sites across the app are unchanged errors keep inline/synchronous
feedback since email cannot serve as real-time error feedback.

## Error handling / edge cases

- Every existing `EmailService` call site wraps the call in a try/catch that logs and swallows
  failures (e.g. `changePassword`'s `catch (Exception ex) { log.warn(...) }`), since
  `@Async` methods can still throw before scheduling. New call sites follow the same shape
  a failed email must never fail the triggering action (login, payment, profile update).
- These new emails have no per-user opt-out, unlike the `NotificationService` path's
  `NotificationPreference` mechanism consistent with every other `EmailService` email today
  (verification, reset-link, password-changed), none of which are user-toggleable either.
- Frontend: removing a `toast.success(...)` call also means removing any now-dead imports
  (`toast` from the relevant library) where a file's only remaining `toast` usage was the
  removed success call files that still have `toast.error(...)` keep the import.

## Testing

- **Backend**: unit tests per changed service method verifying the right `EmailService` method
  is called with the right arguments (Mockito `verify(emailService).sendX(...)`), following the
  existing test style in this codebase (`@ExtendWith(MockitoExtension.class)`,
  `@Mock`/`@InjectMocks`). No migration or `NotificationConsumer` changes, so no new tests needed
  there.
- **Frontend**: per the project's established testing approach (no test framework is installed
  in `tinniestudio-client-web`), verification is `tsc --noEmit` + `eslint` + manual exercise of
  each changed flow in a browser not a new automated test suite.

## Out of scope

- `tinniestudio-partner-web` and `tinniestudio-admin-web` toast usage this migration is scoped
  to `tinniestudio-client-web` only, per the originating `CLAUDE.md` note.
- Adding per-user opt-out or admin-editable copy for these new emails (would require moving them
  onto the `NotificationService` path instead not pursued here, see Revision note above).
- Rewriting the admin template UI or notification preference UX.
