# Toast → Email Notification Migration Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Replace Toastify success-feedback in `tinniestudio-client-web` for the "main" account/security/billing actions with backend-sent emails, and remove every other `toast.success(...)` call with no replacement — while leaving all `toast.error(...)` call sites untouched.

**Architecture:** Nine new plain `@Async` methods on the backend's existing `EmailService` (same style as its current `sendPasswordChangedEmail`/`sendVerificationEmail` methods — hardcoded HTML, called directly from the triggering service, no DB template, no per-user preference). One already-written-but-dead method (`sendSubscriptionActivatedEmail`) gets wired up for the first time. Four backend service classes (`AuthService`, `UserProfileServiceImpl`, `SubscriptionServiceImpl`) call these at the point where the corresponding toast fires today. On the frontend, `toast.success(...)` calls are deleted file by file; `toast.error(...)` and its import are left alone unless a file's *only* remaining `toast` usage was the deleted call, in which case the import goes too.

**Tech Stack:** Spring Boot / Java (api-service), JUnit 5 + Mockito + AssertJ (backend tests), Next.js / React / TypeScript (tinniestudio-client-web), no frontend test framework (verify via `tsc --noEmit` + `eslint` + manual).

**Spec:** `docs/superpowers/specs/2026-12-16-toast-to-email-notifications-design.md` (mirrored in both repos)

---

## Corrections made while planning (read before starting)

Two corrections to the spec's event table, discovered by reading the real call sites — the plan below already reflects these, but they're easy to reintroduce if you re-derive from the spec summary alone:

1. **`LOGIN_SUCCESS` fires from `AuthService.login()` and `AuthService.resolveDeviceLimit()` only** — not from `OAuth2Service`. `LoginClient.tsx:121`'s toast is the device-limit-resolution success path, not a Google OAuth callback; `googleSignIn()` is a full-page redirect with no toast on return, so there's no existing toast there to replace.
2. **`SubscriptionPlansPanel.tsx:117`'s toast is NOT the same event as the trial-start toast at line 145.** Its real text is `"Plan switch scheduled — takes effect at your next renewal."`, fired from the `switchPlan()` branch (existing subscriber) — not `"Card saved — your 30-day trial has started!"` (new-subscriber branch, line 145). These need two different methods: `sendPlanSwitchScheduledEmail` (new) for `switchPlan()`, and `sendSubscriptionActivatedEmail` (already exists, dead — now wired) for `confirmPaymentSetup()`'s new-subscriber branch. `switchPlan()` only sets `pendingPlanId` — the plan doesn't actually change until the next `processRenewal()` — so the email must say "scheduled," never "activated now."

---

## Task 1: Add new EmailService methods

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/auth/service/EmailService.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/auth/service/EmailServiceTest.java`

This task only adds the nine new methods and their tests — nothing calls them yet. Each method follows the existing `sendPasswordChangedEmail` pattern exactly: `@Async`, plain inline HTML, `resendEmailService.sendEmail(new EmailRequest(...))`.

- [ ] **Step 1: Write failing tests for all nine new methods**

Add to the end of `EmailServiceTest.java`, right before the closing `}` of the class:

```java
    @Test
    @DisplayName("sendLoginNotificationEmail sends a new-sign-in notice")
    void sendLoginNotificationEmail() {
        emailService.sendLoginNotificationEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("sign-in");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendPasswordResetCompletedEmail confirms a completed reset")
    void sendPasswordResetCompletedEmail() {
        emailService.sendPasswordResetCompletedEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("reset");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendProfileUpdatedEmail confirms a profile update")
    void sendProfileUpdatedEmail() {
        emailService.sendProfileUpdatedEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("profile");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendAvatarUpdatedEmail confirms an avatar update")
    void sendAvatarUpdatedEmail() {
        emailService.sendAvatarUpdatedEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("avatar");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendPlanSwitchScheduledEmail names the new plan and says it's scheduled")
    void sendPlanSwitchScheduledEmail() {
        emailService.sendPlanSwitchScheduledEmail("user@example.com", "Jane Doe", "GOLD");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("GOLD");
        assertThat(req.html()).contains("GOLD");
        assertThat(req.html()).contains("scheduled");
    }

    @Test
    @DisplayName("sendAutoRenewEnabledEmail confirms auto-renew is back on")
    void sendAutoRenewEnabledEmail() {
        emailService.sendAutoRenewEnabledEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Auto-renewal");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendAutoRenewDisabledEmail includes the access end date")
    void sendAutoRenewDisabledEmail() {
        emailService.sendAutoRenewDisabledEmail("user@example.com", "Jane Doe", "Jan 15, 2027");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Auto-renewal");
        assertThat(req.html()).contains("Jan 15, 2027");
    }

    @Test
    @DisplayName("sendPaymentMethodSavedEmail confirms a saved card")
    void sendPaymentMethodSavedEmail() {
        emailService.sendPaymentMethodSavedEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Payment method");
        assertThat(req.html()).contains("Jane Doe");
    }

    @Test
    @DisplayName("sendPaymentSucceededEmail confirms a successful payment")
    void sendPaymentSucceededEmail() {
        emailService.sendPaymentSucceededEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor.forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Payment");
        assertThat(req.html()).contains("Jane Doe");
    }
```

- [ ] **Step 2: Run the tests to confirm they fail**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.auth.service.EmailServiceTest"` (from the `server/` directory)
Expected: FAIL — compile error, `EmailService` has no method `sendLoginNotificationEmail` (and the other eight).

- [ ] **Step 3: Add the nine methods to EmailService.java**

Insert after the existing `sendNewTicketAlert` method (before the `resolveName` helper and the closing `}`):

```java
    @Async
    public void sendLoginNotificationEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>We noticed a new sign-in to your TinnieStudio account. If this was you, no action is needed.</p>"
            + "<p>If you don't recognize this activity, please reset your password immediately.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "New sign-in to your TinnieStudio account", html));
    }

    @Async
    public void sendPasswordResetCompletedEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your password was successfully reset. If you did not request this change, please contact support immediately.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your password has been reset", html));
    }

    @Async
    public void sendProfileUpdatedEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your TinnieStudio profile was just updated. If this wasn't you, please review your account security.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your profile was updated", html));
    }

    @Async
    public void sendAvatarUpdatedEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your TinnieStudio avatar was just updated.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your avatar was updated", html));
    }

    @Async
    public void sendPlanSwitchScheduledEmail(String to, String name, String newPlanName) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your plan switch to <strong>" + newPlanName + "</strong> is scheduled and will take effect at your next renewal.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Plan switch scheduled — " + newPlanName, html));
    }

    @Async
    public void sendAutoRenewEnabledEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Auto-renewal has been turned back on for your TinnieStudio subscription.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Auto-renewal turned on", html));
    }

    @Async
    public void sendAutoRenewDisabledEmail(String to, String name, String endDate) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Auto-renewal has been turned off for your TinnieStudio subscription. You'll keep full access until <strong>" + endDate + "</strong>.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Auto-renewal turned off", html));
    }

    @Async
    public void sendPaymentMethodSavedEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your payment method was saved successfully.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Payment method saved", html));
    }

    @Async
    public void sendPaymentSucceededEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
            + "<p>Your payment was processed successfully. Thanks for staying with TinnieStudio!</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Payment successful", html));
    }
```

- [ ] **Step 4: Run the tests to confirm they pass**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.auth.service.EmailServiceTest"`
Expected: PASS — all 13 tests (4 existing + 9 new) green.

- [ ] **Step 5: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/auth/service/EmailService.java api-service/src/test/java/com/tinniestudio/api/auth/service/EmailServiceTest.java
git commit -m "feat: add EmailService methods for login, password-reset, profile, and subscription/payment notifications"
```

---

## Task 2: Wire AuthService (login, device-limit resolution, password reset)

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/auth/service/AuthService.java`
- Test: `api-service/src/test/java/com/tinniestudio/api/auth/service/AuthServiceTest.java`

`AuthService` already has `EmailService emailService` injected — no constructor change needed.

- [ ] **Step 1: Extend `login_success` to assert the new email call, and add it as a new failing assertion**

In `AuthServiceTest.java`, add this line to the end of the existing `login_success` test (right after `verify(sessionService).createSession(eq(user.getId()), any(), any());`):

```java
        verify(emailService).sendLoginNotificationEmail(eq(user.getEmail()), any());
```

- [ ] **Step 2: Add the same assertion to `resolveDeviceLimit_success_revokesSelectedSessionAndCreatesNew`**

Add this line right after `verify(sessionService).createSession(eq(userId), any(), any());` in that test:

```java
        verify(emailService).sendLoginNotificationEmail(eq("jane@example.com"), any());
```

- [ ] **Step 3: Add a new test for `resetPassword`**

Add this new test method anywhere among the other `@Test` methods in the file:

```java
    @Test
    @DisplayName("resetPassword: success updates password and sends confirmation email")
    void resetPassword_success() {
        User user = buildActiveUser();
        user.setPasswordResetToken("reset-token-123");
        user.setPasswordResetTokenExpiry(java.time.Instant.now().plus(1, java.time.temporal.ChronoUnit.HOURS));

        com.tinniestudio.api.modules.auth.dto.ResetPasswordRequest request =
                new com.tinniestudio.api.modules.auth.dto.ResetPasswordRequest();
        request.setToken("reset-token-123");
        request.setNewPassword("NewPassword1!");

        when(userRepository.findByPasswordResetToken("reset-token-123")).thenReturn(Optional.of(user));
        when(passwordEncoder.encode("NewPassword1!")).thenReturn("encoded-new-password");

        authService.resetPassword(request);

        assertThat(user.getPasswordHash()).isEqualTo("encoded-new-password");
        assertThat(user.getPasswordResetToken()).isNull();
        verify(userRepository).save(user);
        verify(emailService).sendPasswordResetCompletedEmail(eq(user.getEmail()), any());
    }

    @Test
    @DisplayName("resetPassword: expired token throws InvalidTokenException and sends no email")
    void resetPassword_expiredToken_throwsAndSendsNoEmail() {
        User user = buildActiveUser();
        user.setPasswordResetToken("reset-token-123");
        user.setPasswordResetTokenExpiry(java.time.Instant.now().minus(1, java.time.temporal.ChronoUnit.HOURS));

        com.tinniestudio.api.modules.auth.dto.ResetPasswordRequest request =
                new com.tinniestudio.api.modules.auth.dto.ResetPasswordRequest();
        request.setToken("reset-token-123");
        request.setNewPassword("NewPassword1!");

        when(userRepository.findByPasswordResetToken("reset-token-123")).thenReturn(Optional.of(user));

        assertThatThrownBy(() -> authService.resetPassword(request))
                .isInstanceOf(com.tinniestudio.api.modules.auth.exception.InvalidTokenException.class);

        verifyNoInteractions(emailService);
    }
```

- [ ] **Step 4: Run tests to confirm they fail**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.auth.service.AuthServiceTest"`
Expected: FAIL — `login_success` and `resolveDeviceLimit_success_...` fail on the new `verify(emailService)` line (no such interaction yet); the two new `resetPassword_*` tests fail too.

- [ ] **Step 5: Wire the calls into AuthService.java**

In `login(...)`, change:

```java
        log.info("User logged in: {}", user.getEmail());
        return authProfileService.getProfile(user.getId(), sessionId, "Login successful");
```

to:

```java
        log.info("User logged in: {}", user.getEmail());
        emailService.sendLoginNotificationEmail(user.getEmail(), resolveDisplayName(user));
        return authProfileService.getProfile(user.getId(), sessionId, "Login successful");
```

In `resolveDeviceLimit(...)`, change:

```java
        publishDeviceLoggedOutNotification(userId, evictedDeviceName);

        log.info("User {} resolved device limit by signing out session {}", user.getEmail(), sessionIdToRevoke);
        return authProfileService.getProfile(userId, newSessionId, "Login successful");
```

to:

```java
        publishDeviceLoggedOutNotification(userId, evictedDeviceName);

        emailService.sendLoginNotificationEmail(user.getEmail(), resolveDisplayName(user));
        log.info("User {} resolved device limit by signing out session {}", user.getEmail(), sessionIdToRevoke);
        return authProfileService.getProfile(userId, newSessionId, "Login successful");
```

In `resetPassword(...)`, change:

```java
        user.setPasswordHash(passwordEncoder.encode(request.getNewPassword()));
        user.setPasswordResetToken(null);
        user.setPasswordResetTokenExpiry(null);
        userRepository.save(user);
        log.info("Password reset for user: {}", user.getEmail());
```

to:

```java
        user.setPasswordHash(passwordEncoder.encode(request.getNewPassword()));
        user.setPasswordResetToken(null);
        user.setPasswordResetTokenExpiry(null);
        userRepository.save(user);
        emailService.sendPasswordResetCompletedEmail(user.getEmail(), resolveDisplayName(user));
        log.info("Password reset for user: {}", user.getEmail());
```

- [ ] **Step 6: Run tests to confirm they pass**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.auth.service.AuthServiceTest"`
Expected: PASS — all tests green, including the new and modified ones.

- [ ] **Step 7: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/auth/service/AuthService.java api-service/src/test/java/com/tinniestudio/api/auth/service/AuthServiceTest.java
git commit -m "feat: send login and password-reset-completed emails from AuthService"
```

---

## Task 3: Wire UserProfileServiceImpl (profile update, avatar update)

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/user/service/UserProfileServiceImpl.java`
- Test: Create `api-service/src/test/java/com/tinniestudio/api/modules/user/service/UserProfileServiceImplTest.java`

`UserProfileServiceImpl` already has `EmailService emailService` injected — no constructor change needed. No test file exists yet for this class, so this task creates one from scratch, covering only the three methods this task touches (not every existing method — that's pre-existing untested code, out of scope here).

- [ ] **Step 1: Write the failing test file**

Create `api-service/src/test/java/com/tinniestudio/api/modules/user/service/UserProfileServiceImplTest.java`:

```java
package com.tinniestudio.api.modules.user.service;

import com.tinniestudio.api.modules.auth.service.EmailService;
import com.tinniestudio.api.modules.auth.user.service.SessionService;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.billing.service.CapabilityService;
import com.tinniestudio.api.modules.user.dto.AvatarConfirmRequest;
import com.tinniestudio.api.modules.user.dto.UpdateProfileRequest;
import com.tinniestudio.api.modules.user.repository.UserProfileRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.entity.User;
import com.tinniestudio.api.shared.entity.UserProfile;
import com.tinniestudio.api.shared.storage.StorageService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class UserProfileServiceImplTest {

    @Mock private UserRepository userRepository;
    @Mock private UserProfileRepository userProfileRepository;
    @Mock private SessionService sessionService;
    @Mock private PasswordEncoder passwordEncoder;
    @Mock private EmailService emailService;
    @Mock private StorageService storageService;
    @Mock private UserSubscriptionRepository userSubscriptionRepository;
    @Mock private CapabilityService capabilityService;

    private AppProperties appProperties;
    private UserProfileServiceImpl service;

    @BeforeEach
    void setUp() {
        // Cdn.baseUrl defaults to "http://localhost:3000" via its own field initializer — no
        // override needed; only confirmAvatarUpload_sendsEmail below depends on it.
        appProperties = new AppProperties();
        service = new UserProfileServiceImpl(
                userRepository,
                userProfileRepository,
                sessionService,
                passwordEncoder,
                emailService,
                storageService,
                appProperties,
                userSubscriptionRepository,
                capabilityService
        );
    }

    private User buildUser(UUID userId) {
        User user = new User();
        user.setId(userId);
        user.setEmail("jane@example.com");
        user.setFirstName("Jane");
        return user;
    }

    @Test
    @DisplayName("updateProfile: sends a profile-updated email after saving")
    void updateProfile_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserProfile profile = new UserProfile();
        profile.setUser(user);

        UpdateProfileRequest request = new UpdateProfileRequest();
        request.setFirstName("Janet");

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));
        when(userProfileRepository.findByUserId(userId)).thenReturn(Optional.of(profile));
        when(userSubscriptionRepository.findByUserIdAndStatus(eq(userId), any())).thenReturn(Optional.empty());
        when(sessionService.getActiveSessions(userId)).thenReturn(java.util.List.of());
        when(capabilityService.canWatch(userId)).thenReturn(false);

        service.updateProfile(userId, request);

        assertThat(user.getFirstName()).isEqualTo("Janet");
        verify(emailService).sendProfileUpdatedEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("setAvatarByUrl: sends an avatar-updated email after saving")
    void setAvatarByUrl_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);

        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.setAvatarByUrl(userId, "https://example.com/avatar.png");

        assertThat(user.getAvatarUrl()).isEqualTo("https://example.com/avatar.png");
        verify(emailService).sendAvatarUpdatedEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("confirmAvatarUpload: sends an avatar-updated email after saving")
    void confirmAvatarUpload_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        AvatarConfirmRequest request = new AvatarConfirmRequest();
        request.setStorageKey("avatars/" + userId + "/photo.jpg");

        when(storageService.objectExists(request.getStorageKey())).thenReturn(true);
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        String cdnUrl = service.confirmAvatarUpload(userId, request);

        // AppProperties.Cdn.baseUrl defaults to "http://localhost:3000" (see AppProperties.java) —
        // confirmAvatarUpload reads appProperties.getCdn().getBaseUrl(), not the top-level baseUrl
        // set above, so the expected prefix here is the Cdn default, left unset deliberately.
        assertThat(cdnUrl).isEqualTo("http://localhost:3000/" + request.getStorageKey());
        verify(emailService).sendAvatarUpdatedEmail(eq("jane@example.com"), any());
    }
}
```

- [ ] **Step 2: Run the tests to confirm they fail**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.user.service.UserProfileServiceImplTest"`
Expected: FAIL — `Wanted but not invoked` on each `sendXEmail` verify (the calls don't exist in the implementation yet).

- [ ] **Step 3: Wire the calls into UserProfileServiceImpl.java**

In `updateProfile(...)`, change:

```java
        userRepository.save(user);
        userProfileRepository.save(profile);

        UserSubscription sub = userSubscriptionRepository
```

to:

```java
        userRepository.save(user);
        userProfileRepository.save(profile);
        emailService.sendProfileUpdatedEmail(user.getEmail(),
            user.getFirstName() != null ? user.getFirstName() : user.getEmail());

        UserSubscription sub = userSubscriptionRepository
```

In `setAvatarByUrl(...)`, change:

```java
    public String setAvatarByUrl(UUID userId, String avatarUrl) {
        validateAvatarUrl(avatarUrl);
        User user = loadUser(userId);
        user.setAvatarUrl(avatarUrl);
        userRepository.save(user);
        return avatarUrl;
    }
```

to:

```java
    public String setAvatarByUrl(UUID userId, String avatarUrl) {
        validateAvatarUrl(avatarUrl);
        User user = loadUser(userId);
        user.setAvatarUrl(avatarUrl);
        userRepository.save(user);
        emailService.sendAvatarUpdatedEmail(user.getEmail(),
            user.getFirstName() != null ? user.getFirstName() : user.getEmail());
        return avatarUrl;
    }
```

In `confirmAvatarUpload(...)`, change:

```java
        String cdnUrl = appProperties.getCdn().getBaseUrl() + "/" + request.getStorageKey();
        User user = loadUser(userId);
        user.setAvatarUrl(cdnUrl);
        userRepository.save(user);
        return cdnUrl;
    }
```

to:

```java
        String cdnUrl = appProperties.getCdn().getBaseUrl() + "/" + request.getStorageKey();
        User user = loadUser(userId);
        user.setAvatarUrl(cdnUrl);
        userRepository.save(user);
        emailService.sendAvatarUpdatedEmail(user.getEmail(),
            user.getFirstName() != null ? user.getFirstName() : user.getEmail());
        return cdnUrl;
    }
```

- [ ] **Step 4: Run the tests to confirm they pass**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.user.service.UserProfileServiceImplTest"`
Expected: PASS — all 3 tests green.

- [ ] **Step 5: Run the full UserProfileServiceImpl-adjacent test suite to check for regressions**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.user.*"`
Expected: PASS — no other test in this package references these three methods in a way this change would break (confirmed: no existing test file covered `UserProfileServiceImpl` before this task).

- [ ] **Step 6: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/user/service/UserProfileServiceImpl.java api-service/src/test/java/com/tinniestudio/api/modules/user/service/UserProfileServiceImplTest.java
git commit -m "feat: send profile- and avatar-updated emails from UserProfileServiceImpl"
```

---

## Task 4: Wire SubscriptionServiceImpl (subscription start/switch/auto-renew, payment)

**Files:**
- Modify: `api-service/src/main/java/com/tinniestudio/api/modules/billing/service/SubscriptionServiceImpl.java`
- Test: Create `api-service/src/test/java/com/tinniestudio/api/modules/billing/service/SubscriptionServiceImplTest.java`

`SubscriptionServiceImpl` does **not** currently inject `EmailService` — this task adds it as a new constructor field (via `@RequiredArgsConstructor`, so no explicit constructor to edit, but the generated constructor's parameter order changes — nothing else in the codebase constructs this class directly with `new SubscriptionServiceImpl(...)` today, confirmed by `grep -rln "new SubscriptionServiceImpl("` returning nothing, so this is safe).

- [ ] **Step 1: Write the failing test file**

Create `api-service/src/test/java/com/tinniestudio/api/modules/billing/service/SubscriptionServiceImplTest.java`:

```java
package com.tinniestudio.api.modules.billing.service;

import com.tinniestudio.api.modules.auth.service.EmailService;
import com.tinniestudio.api.modules.billing.dto.PaymentSetupConfirmRequest;
import com.tinniestudio.api.modules.billing.repository.PaymentRepository;
import com.tinniestudio.api.modules.billing.repository.SubscriptionPlanRepository;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.user.repository.UserProfileRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.entity.DomainEnums.SubscriptionStatus;
import com.tinniestudio.api.shared.entity.SubscriptionPlan;
import com.tinniestudio.api.shared.entity.User;
import com.tinniestudio.api.shared.entity.UserSubscription;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class SubscriptionServiceImplTest {

    @Mock private SubscriptionPlanRepository planRepository;
    @Mock private UserSubscriptionRepository subscriptionRepository;
    @Mock private PaymentRepository paymentRepository;
    @Mock private UserRepository userRepository;
    @Mock private UserProfileRepository userProfileRepository;
    @Mock private CouponService couponService;
    @Mock private StripeService stripeService;
    @Mock private EmailService emailService;

    private AppProperties appProperties;
    private SubscriptionServiceImpl service;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        AppProperties.Subscription sub = new AppProperties.Subscription();
        sub.setRenewalPeriodDays(30);
        appProperties.setSubscription(sub);
        service = new SubscriptionServiceImpl(
                planRepository,
                subscriptionRepository,
                paymentRepository,
                userRepository,
                userProfileRepository,
                couponService,
                stripeService,
                appProperties,
                emailService
        );
    }

    private User buildUser(UUID userId) {
        User user = new User();
        user.setId(userId);
        user.setEmail("jane@example.com");
        user.setFirstName("Jane");
        return user;
    }

    @Test
    @DisplayName("confirmPaymentSetup: new subscriber sends sendSubscriptionActivatedEmail with the plan name")
    void confirmPaymentSetup_newSubscriber_sendsActivatedEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setId(UUID.randomUUID());
        plan.setName("GOLD");
        plan.setPrice(java.math.BigDecimal.TEN);
        plan.setMaxDevices(2);

        PaymentSetupConfirmRequest request = new PaymentSetupConfirmRequest();
        request.setSetupIntentId("seti_123");
        request.setPlanId(plan.getId());

        when(stripeService.retrieveSetupIntent("seti_123"))
                .thenReturn(new StripeService.VerifySetupIntentResult("seti_123", "cus_123", "pm_123", true));
        when(stripeService.resolveCustomerOwnerUserId("cus_123")).thenReturn(Optional.of(userId.toString()));
        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.empty());
        when(planRepository.findById(plan.getId())).thenReturn(Optional.of(plan));
        when(userProfileRepository.findById(userId)).thenReturn(Optional.empty());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.confirmPaymentSetup(userId, request);

        verify(emailService).sendSubscriptionActivatedEmail(eq("jane@example.com"), any(), eq("GOLD"));
    }

    @Test
    @DisplayName("confirmPaymentSetup: existing subscriber sends sendPaymentMethodSavedEmail")
    void confirmPaymentSetup_existingSubscriber_sendsPaymentMethodSavedEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserSubscription existing = new UserSubscription();
        existing.setId(UUID.randomUUID());
        existing.setUserId(userId);
        existing.setStatus(SubscriptionStatus.ACTIVE);
        existing.setEndDate(Instant.now().plus(10, java.time.temporal.ChronoUnit.DAYS));
        existing.setAutoRenew(true);

        PaymentSetupConfirmRequest request = new PaymentSetupConfirmRequest();
        request.setSetupIntentId("seti_456");

        when(stripeService.retrieveSetupIntent("seti_456"))
                .thenReturn(new StripeService.VerifySetupIntentResult("seti_456", "cus_456", "pm_456", true));
        when(stripeService.resolveCustomerOwnerUserId("cus_456")).thenReturn(Optional.of(userId.toString()));
        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(existing));
        when(userProfileRepository.findById(userId)).thenReturn(Optional.empty());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.confirmPaymentSetup(userId, request);

        verify(emailService).sendPaymentMethodSavedEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("switchPlan: sends sendPlanSwitchScheduledEmail with the new plan's name")
    void switchPlan_sendsScheduledEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);

        SubscriptionPlan newPlan = new SubscriptionPlan();
        newPlan.setId(UUID.randomUUID());
        newPlan.setName("GOLD");

        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(sub));
        when(planRepository.findById(newPlan.getId())).thenReturn(Optional.of(newPlan));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.switchPlan(userId, newPlan.getId());

        assertThat(sub.getPendingPlanId()).isEqualTo(newPlan.getId());
        verify(emailService).sendPlanSwitchScheduledEmail(eq("jane@example.com"), any(), eq("GOLD"));
    }

    @Test
    @DisplayName("enableCard: sends sendAutoRenewEnabledEmail")
    void enableCard_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);
        sub.setStripeCustomerId("cus_789");
        sub.setStripePaymentMethodId("pm_789");
        sub.setEndDate(Instant.now().plus(10, java.time.temporal.ChronoUnit.DAYS));

        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(sub));
        when(userProfileRepository.findById(userId)).thenReturn(Optional.empty());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.enableCard(userId);

        verify(emailService).sendAutoRenewEnabledEmail(eq("jane@example.com"), any());
    }

    @Test
    @DisplayName("disableCard: sends sendAutoRenewDisabledEmail with a formatted end date")
    void disableCard_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);
        sub.setEndDate(Instant.parse("2027-01-15T00:00:00Z"));

        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(sub));
        when(userProfileRepository.findById(userId)).thenReturn(Optional.empty());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.disableCard(userId);

        verify(emailService).sendAutoRenewDisabledEmail(eq("jane@example.com"), any(), eq("Jan 15, 2027"));
    }

    @Test
    @DisplayName("retryPayment: sends sendPaymentSucceededEmail")
    void retryPayment_sendsEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setId(UUID.randomUUID());
        plan.setPrice(java.math.BigDecimal.TEN);
        plan.setCurrency("usd");

        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);
        sub.setStatus(SubscriptionStatus.PAST_DUE);
        sub.setAutoRenew(true);
        sub.setPlan(plan);
        sub.setStripeCustomerId("cus_999");
        sub.setStripePaymentMethodId("pm_999");

        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(sub));
        when(subscriptionRepository.findByIdForUpdate(sub.getId())).thenReturn(Optional.of(sub));
        when(stripeService.chargeOffSession(eq("cus_999"), eq("pm_999"), any(Long.class), eq("usd"), any()))
                .thenReturn(new StripeService.ChargeResult("pi_999", true, null));
        when(paymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.retryPayment(userId);

        verify(emailService).sendPaymentSucceededEmail(eq("jane@example.com"), any());
    }
}
```

- [ ] **Step 2: Run the tests to confirm they fail**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.billing.service.SubscriptionServiceImplTest"`
Expected: FAIL — compile error, `SubscriptionServiceImpl` has no 9-argument constructor yet (only 8).

- [ ] **Step 3: Add the EmailService field and import to SubscriptionServiceImpl.java**

Change the imports block (add after the existing `import` lines, before the blank line that precedes `@Slf4j`):

```java
import com.tinniestudio.api.modules.auth.service.EmailService;
```

Change the field list:

```java
    private final SubscriptionPlanRepository planRepository;
    private final UserSubscriptionRepository subscriptionRepository;
    private final PaymentRepository paymentRepository;
    private final com.tinniestudio.api.modules.user.repository.UserRepository userRepository;
    private final com.tinniestudio.api.modules.user.repository.UserProfileRepository userProfileRepository;
    private final CouponService couponService;
    private final StripeService stripeService;
    private final com.tinniestudio.api.shared.config.AppProperties appProperties;
```

to:

```java
    private final SubscriptionPlanRepository planRepository;
    private final UserSubscriptionRepository subscriptionRepository;
    private final PaymentRepository paymentRepository;
    private final com.tinniestudio.api.modules.user.repository.UserRepository userRepository;
    private final com.tinniestudio.api.modules.user.repository.UserProfileRepository userProfileRepository;
    private final CouponService couponService;
    private final StripeService stripeService;
    private final com.tinniestudio.api.shared.config.AppProperties appProperties;
    private final EmailService emailService;
```

Also add a shared date formatter next to the other constants, right after the class declaration's field block (used by `disableCard`):

```java
    private static final java.time.format.DateTimeFormatter DATE_FMT =
            java.time.format.DateTimeFormatter.ofPattern("MMM d, yyyy").withZone(java.time.ZoneOffset.UTC);
```

- [ ] **Step 4: Run the test file again to confirm it compiles and the five send-email assertions fail**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.billing.service.SubscriptionServiceImplTest"`
Expected: FAIL — compiles now, but every `verify(emailService).sendX(...)` fails with "Wanted but not invoked" (no call sites wired yet).

- [ ] **Step 5: Wire the five call sites**

In `confirmPaymentSetup(...)`, change the new-subscriber branch's end:

```java
            sub.setPendingCouponId(couponId);
            sub.setPendingDiscountAmount(discountAmount);
            subscriptionRepository.save(sub);

            userProfileRepository.findById(userId).ifPresent(profile -> {
                profile.setPaymentSetup(true);
                userProfileRepository.save(profile);
            });

            log.info("Payment setup completed, trial started: userId={}, trialEndsAt={}", userId, trialEndsAt);
            return;
        }
```

to:

```java
            sub.setPendingCouponId(couponId);
            sub.setPendingDiscountAmount(discountAmount);
            subscriptionRepository.save(sub);

            userProfileRepository.findById(userId).ifPresent(profile -> {
                profile.setPaymentSetup(true);
                userProfileRepository.save(profile);
            });

            userRepository.findById(userId).ifPresent(user ->
                emailService.sendSubscriptionActivatedEmail(user.getEmail(),
                    user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                    plan.getName()));

            log.info("Payment setup completed, trial started: userId={}, trialEndsAt={}", userId, trialEndsAt);
            return;
        }
```

And the existing-subscriber branch right after it:

```java
        UserSubscription sub = existing.get();
        sub.setStripeCustomerId(verified.customerId());
        applyPaymentMethod(sub, verified.paymentMethodId());
    }
```

to:

```java
        UserSubscription sub = existing.get();
        sub.setStripeCustomerId(verified.customerId());
        applyPaymentMethod(sub, verified.paymentMethodId());

        userRepository.findById(userId).ifPresent(user ->
            emailService.sendPaymentMethodSavedEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));
    }
```

In `disableCard(...)`, change:

```java
        sub.setAutoRenew(false);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(false);
            userProfileRepository.save(profile);
        });
        log.info("Card disabled: userId={}, endDate={}", userId, sub.getEndDate());
    }
```

to:

```java
        sub.setAutoRenew(false);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(false);
            userProfileRepository.save(profile);
        });

        String endDate = sub.getEndDate() != null
            ? DATE_FMT.format(sub.getEndDate())
            : "the end of your current period";
        userRepository.findById(userId).ifPresent(user ->
            emailService.sendAutoRenewDisabledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                endDate));

        log.info("Card disabled: userId={}, endDate={}", userId, sub.getEndDate());
    }
```

In `enableCard(...)`, change:

```java
        boolean expired = sub.getEndDate() != null && sub.getEndDate().isBefore(Instant.now());
        sub.setAutoRenew(true);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(true);
            userProfileRepository.save(profile);
        });

        if (expired) {
```

to:

```java
        boolean expired = sub.getEndDate() != null && sub.getEndDate().isBefore(Instant.now());
        sub.setAutoRenew(true);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(true);
            userProfileRepository.save(profile);
        });

        userRepository.findById(userId).ifPresent(user ->
            emailService.sendAutoRenewEnabledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));

        if (expired) {
```

In `retryPayment(...)`, change:

```java
    public void retryPayment(UUID userId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
            .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        if (sub.getStatus() != SubscriptionStatus.PAST_DUE) {
            throw new BadRequestException("Subscription is not past due");
        }
        processRenewal(sub.getId());
    }
```

to:

```java
    public void retryPayment(UUID userId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
            .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        if (sub.getStatus() != SubscriptionStatus.PAST_DUE) {
            throw new BadRequestException("Subscription is not past due");
        }
        processRenewal(sub.getId());

        // processRenewal() doesn't throw or otherwise signal failure if the retried charge is
        // declined again — it swallows that into a PAST_DUE status + log.warn. This email fires
        // unconditionally after processRenewal() returns, mirroring the frontend's pre-existing
        // "Payment succeeded!" toast, which has the exact same always-fires-if-no-exception
        // behavior. Not fixed here — a pre-existing quirk, out of scope for this migration.
        userRepository.findById(userId).ifPresent(user ->
            emailService.sendPaymentSucceededEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));
    }
```

In `switchPlan(...)`, change:

```java
    public void switchPlan(UUID userId, UUID newPlanId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
            .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        SubscriptionPlan newPlan = planRepository.findById(newPlanId)
            .orElseThrow(() -> new ResourceNotFoundException("Plan not found"));
        assertPlanPurchasable(newPlan);
        sub.setPendingPlanId(newPlanId);
        subscriptionRepository.save(sub);
    }
```

to:

```java
    public void switchPlan(UUID userId, UUID newPlanId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
            .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        SubscriptionPlan newPlan = planRepository.findById(newPlanId)
            .orElseThrow(() -> new ResourceNotFoundException("Plan not found"));
        assertPlanPurchasable(newPlan);
        sub.setPendingPlanId(newPlanId);
        subscriptionRepository.save(sub);

        userRepository.findById(userId).ifPresent(user ->
            emailService.sendPlanSwitchScheduledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                newPlan.getName()));
    }
```

- [ ] **Step 6: Run the tests to confirm they pass**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.billing.service.SubscriptionServiceImplTest"`
Expected: PASS — all 6 tests green.

- [ ] **Step 7: Run the broader billing test suite to check for regressions**

Run: `./gradlew :api-service:test --tests "com.tinniestudio.api.modules.billing.*"`
Expected: PASS — no existing billing test constructs `SubscriptionServiceImpl` directly (confirmed earlier), so the new constructor parameter is not a breaking change for any other test.

- [ ] **Step 8: Commit**

```bash
git add api-service/src/main/java/com/tinniestudio/api/modules/billing/service/SubscriptionServiceImpl.java api-service/src/test/java/com/tinniestudio/api/modules/billing/service/SubscriptionServiceImplTest.java
git commit -m "feat: send subscription and payment emails from SubscriptionServiceImpl"
```

---

## Task 5: Backend full regression run

**Files:** none (verification only)

- [ ] **Step 1: Run the full backend test suite**

Run: `./gradlew :api-service:test` (from the `server/` directory)
Expected: PASS — every test in the module, including Tasks 1–4's new/modified tests and everything untouched by this plan.

- [ ] **Step 2: If anything fails, stop and diagnose before continuing**

Do not proceed to the frontend tasks with a red backend suite — the frontend tasks assume these emails are actually being sent.

---

## Task 6: Frontend — auth flow toasts (login, password, verification)

**Files:**
- Modify: `tinniestudio-client-web/src/features/auth/components/LoginClient.tsx`
- Modify: `tinniestudio-client-web/src/features/account/components/ProfilePanelSecurity.tsx`
- Modify: `tinniestudio-client-web/src/features/auth/components/ResetPasswordClient.tsx`
- Modify: `tinniestudio-client-web/src/features/auth/components/RegisterClient.tsx`
- Modify: `tinniestudio-client-web/src/features/auth/components/VerifyEmailClient.tsx`
- Modify: `tinniestudio-client-web/src/features/auth/components/ForgotPasswordClient.tsx`

No test framework exists in this repo — verification for every frontend task in this plan is `npm run type-check` + `npm run lint` + manual exercise, per the project's established convention.

- [ ] **Step 1: LoginClient.tsx — remove both `toast.success('Login successful!')` calls**

In `onSubmit`, change:

```tsx
      const resp = await mutation.mutateAsync(data);
      setAuth(resp);
      toast.success('Login successful!');
      const cookieReturnTo = getReturnToFromCookie();
```

to:

```tsx
      const resp = await mutation.mutateAsync(data);
      setAuth(resp);
      const cookieReturnTo = getReturnToFromCookie();
```

In `onResolveDeviceLimit`, change:

```tsx
      setAuth(resp);
      setDeviceLimitPayload(null);
      toast.success('Login successful!');
      const cookieReturnTo = getReturnToFromCookie();
```

to:

```tsx
      setAuth(resp);
      setDeviceLimitPayload(null);
      const cookieReturnTo = getReturnToFromCookie();
```

Leave `import { toast } from 'react-toastify';` — `toast.error(...)` is still used at line 248 (`'Failed to login with Google.'`) and inside the `catch` block.

- [ ] **Step 2: ProfilePanelSecurity.tsx — remove both toast.success calls**

In `handleRevoke`, change:

```tsx
      await revokeSessionMutation.mutateAsync(sessionId);
      setLocalDevices(prev => prev.filter(d => d.sessionId !== sessionId));
      toast.success('Device signed out');
    } catch (err: unknown) {
```

to:

```tsx
      await revokeSessionMutation.mutateAsync(sessionId);
      setLocalDevices(prev => prev.filter(d => d.sessionId !== sessionId));
    } catch (err: unknown) {
```

In `onSubmit`, change:

```tsx
      await changePasswordMutation.mutateAsync({
        currentPassword: data.currentPassword,
        newPassword: data.newPassword,
      });
      toast.success('Password changed successfully');
      form.reset();
```

to:

```tsx
      await changePasswordMutation.mutateAsync({
        currentPassword: data.currentPassword,
        newPassword: data.newPassword,
      });
      form.reset();
```

Leave the `toast` import — `toast.error(...)` is used in both `catch` blocks.

- [ ] **Step 3: ResetPasswordClient.tsx — remove the toast.success call**

Change:

```tsx
      const { resetPassword } = await import('../service/mutations');
      await resetPassword({ token, newPassword: data.newPassword });
      toast.success('Security update complete! You can now sign in with your new password.');
    } catch (err: unknown) {
```

to:

```tsx
      const { resetPassword } = await import('../service/mutations');
      await resetPassword({ token, newPassword: data.newPassword });
    } catch (err: unknown) {
```

Leave the `toast` import — `toast.error(...)` is used in the `catch` block.

- [ ] **Step 4: RegisterClient.tsx — remove the toast.success call**

Change:

```tsx
      setAuth(resp);
      toast.success('Registration successful! Verify your email to start streaming.');
      setEmail(data.email);
```

to:

```tsx
      setAuth(resp);
      setEmail(data.email);
```

Leave the `toast` import — `toast.error(...)` is used in the `catch` block.

- [ ] **Step 5: VerifyEmailClient.tsx — remove the toast.success call**

Change:

```tsx
        } else {
          setSuccess(true);
          toast.success(payload?.message ?? 'Email verified successfully');
        }
```

to:

```tsx
        } else {
          setSuccess(true);
        }
```

Leave the `toast` import — `toast.error(...)` is used twice in this file.

- [ ] **Step 6: ForgotPasswordClient.tsx — remove the toast.success call**

Change:

```tsx
      const { forgotPassword } = await import('@/features/auth/service/mutations');
      await forgotPassword({ email: data.email });
      toast.success('Check your inbox! If an account exists, a link is on the way.');
    } catch (err: unknown) {
```

to:

```tsx
      const { forgotPassword } = await import('@/features/auth/service/mutations');
      await forgotPassword({ email: data.email });
    } catch (err: unknown) {
```

Leave the `toast` import — `toast.error(...)` is used in the `catch` block.

- [ ] **Step 7: Verify**

Run (from `tinniestudio-client-web/`): `npm run type-check && npm run lint`
Expected: no errors introduced by these six files.

- [ ] **Step 8: Commit**

```bash
git add src/features/auth/components/LoginClient.tsx src/features/account/components/ProfilePanelSecurity.tsx src/features/auth/components/ResetPasswordClient.tsx src/features/auth/components/RegisterClient.tsx src/features/auth/components/VerifyEmailClient.tsx src/features/auth/components/ForgotPasswordClient.tsx
git commit -m "feat: remove success toasts from auth flows now that backend sends the equivalent email"
```

---

## Task 7: Frontend — account/billing toasts

**Files:**
- Modify: `tinniestudio-client-web/src/features/account/components/AccountClient.tsx`
- Modify: `tinniestudio-client-web/src/features/account/components/ProfilePanelAvatar.tsx`
- Modify: `tinniestudio-client-web/src/features/account/components/ProfilePanelSubscription.tsx`
- Modify: `tinniestudio-client-web/src/features/account/components/BillingGate.tsx`
- Modify: `tinniestudio-client-web/src/features/account/components/SubscriptionPlansPanel.tsx`

- [ ] **Step 1: AccountClient.tsx — remove all three toast.success calls**

In `handleSaveProfile`, change:

```tsx
      setLocalUser(prev => ({ ...prev, ...updated }));
      toast.success('Profile updated successfully');
    } catch (err: unknown) {
```

to:

```tsx
      setLocalUser(prev => ({ ...prev, ...updated }));
    } catch (err: unknown) {
```

In `handleAvatarSave`, change:

```tsx
  const handleAvatarSave = (updatedUser: Partial<BackendUser>) => {
    setLocalUser(prev => ({ ...prev, ...updatedUser }));
    toast.success('Avatar updated successfully');
  };
```

to:

```tsx
  const handleAvatarSave = (updatedUser: Partial<BackendUser>) => {
    setLocalUser(prev => ({ ...prev, ...updatedUser }));
  };
```

In the `EmailVerificationSection`'s `onResend`, change:

```tsx
                <EmailVerificationSection
                  emailVerified={localUser.emailVerified}
                  onResend={async () => {
                    toast.success('Verification link sent');
                  }}
                />
```

to:

```tsx
                <EmailVerificationSection
                  emailVerified={localUser.emailVerified}
                  onResend={async () => {}}
                />
```

Leave the `toast` import — `toast.error(...)` is used in `handleSaveProfile`'s `catch` block.

- [ ] **Step 2: ProfilePanelAvatar.tsx — remove all three toast.success calls**

In `handleApplyCustomUrl`, change:

```tsx
      setSelectedUrl(newUrl);
      onAvatarUpdated({ avatarUrl: newUrl });
      form.reset({ customUrl: '' });
      toast.success('Avatar updated');
    } catch (err: unknown) {
```

to:

```tsx
      setSelectedUrl(newUrl);
      onAvatarUpdated({ avatarUrl: newUrl });
      form.reset({ customUrl: '' });
    } catch (err: unknown) {
```

In `handleSavePreset`, change:

```tsx
      const newUrl = result.avatarUrl ?? selectedUrl;
      onAvatarUpdated({ avatarUrl: newUrl });
      toast.success('Avatar updated');
    } catch (err: unknown) {
```

to:

```tsx
      const newUrl = result.avatarUrl ?? selectedUrl;
      onAvatarUpdated({ avatarUrl: newUrl });
    } catch (err: unknown) {
```

In `handleFileSelect`, change:

```tsx
      onAvatarUpdated({ avatarUrl: undefined });
      toast.success('Avatar uploaded and confirmed');
    } catch (err: unknown) {
```

to:

```tsx
      onAvatarUpdated({ avatarUrl: undefined });
    } catch (err: unknown) {
```

Leave the `toast` import — `toast.error(...)` is used in all three `catch` blocks.

- [ ] **Step 3: ProfilePanelSubscription.tsx — remove all three toast.success calls**

In `handleDisableCard`, change:

```tsx
      await disableMutation.mutateAsync();
      toast.success(
        `Auto-renewal turned off. Access continues until ${formatDate(subscription.endDate ?? '')}.`
      );
    } catch (err: unknown) {
```

to:

```tsx
      await disableMutation.mutateAsync();
    } catch (err: unknown) {
```

In `handleEnableCard`, change:

```tsx
      await enableMutation.mutateAsync();
      toast.success('Auto-renewal turned back on.');
    } catch (err: unknown) {
```

to:

```tsx
      await enableMutation.mutateAsync();
    } catch (err: unknown) {
```

In `handleAddCardSetupIntentConfirmed`, change:

```tsx
      await confirmSetup.mutateAsync({ setupIntentId });
      toast.success('Card saved!');
      setAddCardClientSecret(null);
      router.refresh();
```

to:

```tsx
      await confirmSetup.mutateAsync({ setupIntentId });
      setAddCardClientSecret(null);
      router.refresh();
```

Leave the `toast` import — `toast.error(...)` is used in every `catch` block in this file.

- [ ] **Step 4: BillingGate.tsx — remove all three toast.success calls**

In `handleSetupIntentConfirmed`, change:

```tsx
      await confirmSetup.mutateAsync({ setupIntentId });
      toast.success('Card saved!');
      router.replace('/account');
```

to:

```tsx
      await confirmSetup.mutateAsync({ setupIntentId });
      router.replace('/account');
```

In `handleRetryExistingCard`, change:

```tsx
      await retryPayment.mutateAsync();
      toast.success('Payment succeeded!');
      router.replace('/account');
```

to:

```tsx
      await retryPayment.mutateAsync();
      router.replace('/account');
```

In `handleReEnableCard`, change:

```tsx
      await enableCard.mutateAsync();
      await refetch();
      toast.success('Card re-enabled!');
      router.replace('/account');
```

to:

```tsx
      await enableCard.mutateAsync();
      await refetch();
      router.replace('/account');
```

Leave the `toast` import — `toast.error(...)` is used in every `catch` block in this file.

- [ ] **Step 5: SubscriptionPlansPanel.tsx — remove both toast.success calls**

In `handleCheckout`'s existing-subscriber branch, change:

```tsx
        await switchPlanMutation.mutateAsync({ planId: plan.planId });
        toast.success(
          `Plan switch scheduled takes effect at your next renewal.`
        );
        onComplete?.();
```

to:

```tsx
        await switchPlanMutation.mutateAsync({ planId: plan.planId });
        onComplete?.();
```

In `handleSetupIntentConfirmed`, change:

```tsx
      toast.success('Card saved — your 30-day trial has started!');
      setSetupClientSecret(null);
      setPendingSetupPlanId(null);
      onComplete?.();
```

to:

```tsx
      setSetupClientSecret(null);
      setPendingSetupPlanId(null);
      onComplete?.();
```

Leave the `toast` import — `toast.error(...)` is used in both `catch` blocks, and the early-return block at the top of `handleCheckout` also uses `toast.error(...)`.

- [ ] **Step 6: Verify**

Run (from `tinniestudio-client-web/`): `npm run type-check && npm run lint`
Expected: no errors introduced by these five files.

- [ ] **Step 7: Commit**

```bash
git add src/features/account/components/AccountClient.tsx src/features/account/components/ProfilePanelAvatar.tsx src/features/account/components/ProfilePanelSubscription.tsx src/features/account/components/BillingGate.tsx src/features/account/components/SubscriptionPlansPanel.tsx
git commit -m "feat: remove success toasts from account and billing flows now that backend sends the equivalent email"
```

---

## Task 8: Frontend — favorites toggle (silent, no email)

**Files:**
- Modify: `tinniestudio-client-web/src/hooks/useToggleFavorite.ts`

This is the one file where the `toast` import itself must be deleted — `toast.success(...)` is the *only* `toast` usage in this file.

- [ ] **Step 1: Remove the import and the call**

Change:

```ts
import { useQueryClient } from '@tanstack/react-query';
import { bffFetch, useApiMutation, useApiQuery } from './api-hooks';
import { useAuth } from '@/providers';
import { toast } from 'react-toastify';
```

to:

```ts
import { useQueryClient } from '@tanstack/react-query';
import { bffFetch, useApiMutation, useApiQuery } from './api-hooks';
import { useAuth } from '@/providers';
```

Change:

```ts
    try {
      await toggleMutation.mutateAsync(next);
      toast.success(next ? 'Added to your list' : 'Removed from your list');
    } catch {
```

to:

```ts
    try {
      await toggleMutation.mutateAsync(next);
    } catch {
```

- [ ] **Step 2: Verify**

Run (from `tinniestudio-client-web/`): `npm run type-check && npm run lint`
Expected: no errors, no unused-import lint warning for `toast` in this file.

- [ ] **Step 3: Commit**

```bash
git add src/hooks/useToggleFavorite.ts
git commit -m "feat: remove favorite-toggle toast with no replacement, per design"
```

---

## Task 9: Frontend — DownloadBanner redirect + RegisterClient email prefill

**Files:**
- Modify: `tinniestudio-client-web/src/features/home/components/DownloadBanner.tsx`
- Modify: `tinniestudio-client-web/src/features/auth/components/RegisterClient.tsx`

`DownloadBanner`'s "Get Started" button never called any API — it only showed a toast. Per the approved follow-up decision, it now redirects to `/register` with the entered email prefilled, instead of becoming a dead no-op button. `RegisterClient` needs to read that `email` query param.

- [ ] **Step 1: DownloadBanner.tsx — redirect instead of toasting**

Change the imports:

```tsx
'use client';

import { motion } from 'framer-motion';
import { ChevronRight, Mail, Sparkles } from 'lucide-react';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import { toast } from 'react-toastify';
import z from 'zod';
```

to:

```tsx
'use client';

import { motion } from 'framer-motion';
import { ChevronRight, Mail, Sparkles } from 'lucide-react';
import { useRouter } from 'next/navigation';
import { useForm } from 'react-hook-form';
import { zodResolver } from '@hookform/resolvers/zod';
import z from 'zod';
```

Change the component body:

```tsx
const DownloadBanner = () => {
  const form = useForm<FormData>({
    resolver: zodResolver(formSchema),
    defaultValues: {
      email: '',
    },
  });

  async function onSubmit(values: FormData) {
    toast.success('Welcome to TinnieStudio! Check your inbox to begin.');
  }
```

to:

```tsx
const DownloadBanner = () => {
  const router = useRouter();
  const form = useForm<FormData>({
    resolver: zodResolver(formSchema),
    defaultValues: {
      email: '',
    },
  });

  async function onSubmit(values: FormData) {
    router.push(`/register?email=${encodeURIComponent(values.email)}`);
  }
```

- [ ] **Step 2: RegisterClient.tsx — read the `email` query param as the default value**

Change the imports:

```tsx
'use client';

import { register as apiRegister, googleSignIn } from '../service';
import { registerFormSchema, RegisterFormValues } from '../schema';
import { zodResolver } from '@hookform/resolvers/zod';
import { Eye, EyeClosed, UserPlus } from 'lucide-react';
import Link from 'next/link';
import { useState } from 'react';
import type { Resolver } from 'react-hook-form';
import { useForm } from 'react-hook-form';
import { RiGoogleFill } from 'react-icons/ri';
import { toast } from 'react-toastify';
import { motion } from 'framer-motion';
```

to:

```tsx
'use client';

import { register as apiRegister, googleSignIn } from '../service';
import { registerFormSchema, RegisterFormValues } from '../schema';
import { zodResolver } from '@hookform/resolvers/zod';
import { Eye, EyeClosed, UserPlus } from 'lucide-react';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useState } from 'react';
import type { Resolver } from 'react-hook-form';
import { useForm } from 'react-hook-form';
import { RiGoogleFill } from 'react-icons/ri';
import { toast } from 'react-toastify';
import { motion } from 'framer-motion';
```

Change the component's top and form defaults:

```tsx
export const RegisterClient = () => {
  const [isLoading, setIsLoading] = useState(false);
  const [showPassword, setShowPassword] = useState(false);
  const [showConfirmPassword, setShowConfirmPassword] = useState(false);
  const [isModalOpen, setIsModalOpen] = useState<boolean>(false);
  const [email, setEmail] = useState<string | null>(null);
  const { setAuth } = useAuth();

  const form = useForm<RegisterFormValues>({
    resolver: zodResolver(registerFormSchema) as Resolver<RegisterFormValues>,
    defaultValues: {
      firstName: '',
      lastName: '',
      email: '',
      password: '',
      confirmPassword: '',
    },
  });
```

to:

```tsx
export const RegisterClient = () => {
  const searchParams = useSearchParams();
  const emailFromQuery = searchParams.get('email') ?? '';
  const [isLoading, setIsLoading] = useState(false);
  const [showPassword, setShowPassword] = useState(false);
  const [showConfirmPassword, setShowConfirmPassword] = useState(false);
  const [isModalOpen, setIsModalOpen] = useState<boolean>(false);
  const [email, setEmail] = useState<string | null>(null);
  const { setAuth } = useAuth();

  const form = useForm<RegisterFormValues>({
    resolver: zodResolver(registerFormSchema) as Resolver<RegisterFormValues>,
    defaultValues: {
      firstName: '',
      lastName: '',
      email: emailFromQuery,
      password: '',
      confirmPassword: '',
    },
  });
```

(Leave the existing `toast.success('Registration successful!...')` removal from Task 6, Step 4 as-is — this task only touches the email-prefill default value, not the submit handler.)

- [ ] **Step 3: Verify**

Run (from `tinniestudio-client-web/`): `npm run type-check && npm run lint`
Expected: no errors; confirm there's no other `useSearchParams()` call already present in `RegisterClient.tsx` that this would duplicate (there isn't, per Task 6's read of this file).

- [ ] **Step 4: Manual check**

Run the dev server (`npm run dev`), visit the homepage, enter an email in the "Get Started" banner, submit, and confirm the browser navigates to `/register?email=<that address>` with the email field pre-filled.

- [ ] **Step 5: Commit**

```bash
git add src/features/home/components/DownloadBanner.tsx src/features/auth/components/RegisterClient.tsx
git commit -m "feat: redirect DownloadBanner's CTA to /register with the entered email prefilled"
```

---

## Task 10: Final full-repo verification

**Files:** none (verification only)

- [ ] **Step 1: Backend full suite**

Run (from `server/`): `./gradlew :api-service:test`
Expected: PASS.

- [ ] **Step 2: Frontend full type-check and lint**

Run (from `tinniestudio-client-web/`): `npm run type-check && npm run lint`
Expected: no errors.

- [ ] **Step 3: Grep for any remaining toast.success in the files this plan touched**

Run (from `tinniestudio-client-web/`):
```bash
grep -n "toast\.success" src/features/auth/components/LoginClient.tsx src/features/account/components/ProfilePanelSecurity.tsx src/features/auth/components/ResetPasswordClient.tsx src/features/auth/components/RegisterClient.tsx src/features/auth/components/VerifyEmailClient.tsx src/features/auth/components/ForgotPasswordClient.tsx src/features/account/components/AccountClient.tsx src/features/account/components/ProfilePanelAvatar.tsx src/features/account/components/ProfilePanelSubscription.tsx src/features/account/components/BillingGate.tsx src/features/account/components/SubscriptionPlansPanel.tsx src/hooks/useToggleFavorite.ts src/features/home/components/DownloadBanner.tsx
```
Expected: no output (zero matches) — every `toast.success` call identified in the spec's disposition table has been removed.

- [ ] **Step 4: Manual browser verification**

Start both the backend (`./gradlew :api-service:bootRun` or your usual dev command) and the frontend (`npm run dev`), then exercise at least: login (check email arrives), change password (check email), add/remove a favorite (confirm no toast and no email), switch subscription plan if a test subscription is available (check the "scheduled" email, not an "activated" one).

- [ ] **Step 5: Report completion**

Summarize what was verified; do not claim the migration is done without having actually run Steps 1–3.
