package com.tinniestudio.api.billing.jobs;

import com.tinniestudio.api.modules.notification.service.EmailService;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.cache.CacheService;
import com.tinniestudio.api.shared.entity.DomainEnums.SubscriptionStatus;
import com.tinniestudio.api.shared.entity.SubscriptionPlan;
import com.tinniestudio.api.shared.entity.UserSubscription;
import com.tinniestudio.api.shared.jobs.SubscriptionExpiryReminderJob;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
@DisplayName("SubscriptionExpiryReminderJob")
class SubscriptionExpiryReminderJobTest {

    @Mock
    private UserSubscriptionRepository subscriptionRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private EmailService emailService;
    @Mock
    private CacheService cacheService;

    @InjectMocks
    private SubscriptionExpiryReminderJob job;

    @Test
    @DisplayName("non-auto-renew subscription expiring within 3 days triggers reminder email")
    void expiringManualSubscription_sendsReminder() {
        UUID userId = UUID.randomUUID();
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setName("SILVER");

        UserSubscription sub = new UserSubscription();
        sub.setUserId(userId);
        sub.setAutoRenew(false);
        sub.setPlan(plan);
        sub.setStatus(SubscriptionStatus.ACTIVE);
        sub.setEndDate(Instant.now().plus(Duration.ofDays(2)));

        com.tinniestudio.api.shared.entity.User user = new com.tinniestudio.api.shared.entity.User();
        user.setEmail("user@example.com");
        user.setFirstName("Jane");

        when(cacheService.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(subscriptionRepository.findByStatusAndAutoRenewFalseAndEndDateBetween(
                eq(SubscriptionStatus.ACTIVE), any(), any())).thenReturn(List.of(sub));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        job.sendExpiryReminders();

        verify(emailService).sendSubscriptionExpiringEmail(
                eq("user@example.com"), eq("Jane"), anyString(), eq("SILVER"));
    }

    @Test
    @DisplayName("when lock is already held, job skips entirely")
    void lockHeld_skips() {
        when(cacheService.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(false);

        job.sendExpiryReminders();

        verifyNoInteractions(subscriptionRepository);
    }

    @Test
    @DisplayName("auto-renew subscription expiring within 3 days gets an upcoming-charge reminder")
    void expiringAutoRenewSubscription_sendsUpcomingChargeReminder() {
        UUID userId = UUID.randomUUID();
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setName("GOLD");

        UserSubscription sub = new UserSubscription();
        sub.setUserId(userId);
        sub.setAutoRenew(true);
        sub.setPlan(plan);
        sub.setStatus(SubscriptionStatus.ACTIVE);
        sub.setEndDate(Instant.now().plus(Duration.ofDays(2)));

        com.tinniestudio.api.shared.entity.User user = new com.tinniestudio.api.shared.entity.User();
        user.setEmail("auto@example.com");
        user.setFirstName("Alex");

        when(cacheService.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(subscriptionRepository.findByStatusAndAutoRenewTrueAndEndDateBetween(
                eq(SubscriptionStatus.ACTIVE), any(), any())).thenReturn(List.of(sub));
        when(subscriptionRepository.findByStatusAndAutoRenewFalseAndEndDateBetween(
                eq(SubscriptionStatus.ACTIVE), any(), any())).thenReturn(List.of());
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        job.sendExpiryReminders();

        verify(emailService).sendUpcomingChargeEmail(eq("auto@example.com"), eq("Alex"), eq("GOLD"), anyString());
    }

    @Test
    @DisplayName("non-auto-renew subscription expiring today gets the pay-now nudge, not the 3-day reminder")
    void subscriptionExpiringToday_sendsPayNowNudge() {
        UUID userId = UUID.randomUUID();
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setName("SILVER");

        UserSubscription sub = new UserSubscription();
        sub.setUserId(userId);
        sub.setAutoRenew(false);
        sub.setPlan(plan);
        sub.setStatus(SubscriptionStatus.ACTIVE);
        sub.setEndDate(Instant.now().plus(Duration.ofHours(3)));

        com.tinniestudio.api.shared.entity.User user = new com.tinniestudio.api.shared.entity.User();
        user.setEmail("manual@example.com");
        user.setFirstName("Sam");

        when(cacheService.setIfAbsent(anyString(), anyString(), any(Duration.class))).thenReturn(true);
        when(subscriptionRepository.findByStatusAndAutoRenewTrueAndEndDateBetween(
                eq(SubscriptionStatus.ACTIVE), any(), any())).thenReturn(List.of());
        // First call (the 3-day window, excluding today) returns nothing; second call
        // (today's window) returns the due-today subscription -- see Step 4's two
        // separate findByStatusAndAutoRenewFalseAndEndDateBetween invocations.
        when(subscriptionRepository.findByStatusAndAutoRenewFalseAndEndDateBetween(
                eq(SubscriptionStatus.ACTIVE), any(), any()))
                .thenReturn(List.of())
                .thenReturn(List.of(sub));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        job.sendExpiryReminders();

        verify(emailService).sendRenewalDueTodayEmail(eq("manual@example.com"), eq("Sam"), eq("SILVER"));
        verify(emailService, never()).sendSubscriptionExpiringEmail(anyString(), anyString(), anyString(), anyString());
    }
}
