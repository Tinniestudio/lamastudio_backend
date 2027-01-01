package com.tinniestudio.api.shared.jobs;

import com.tinniestudio.api.modules.notification.service.EmailService;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.user.repository.UserRepository;
import com.tinniestudio.api.shared.cache.CacheService;
import com.tinniestudio.api.shared.entity.DomainEnums.SubscriptionStatus;
import com.tinniestudio.api.shared.entity.UserSubscription;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class SubscriptionExpiryReminderJob {

    private static final String LOCK_KEY = "tinnie:lock:subscription-expiry-reminder";
    private static final Duration LOCK_TTL = Duration.ofHours(2);
    private static final DateTimeFormatter DATE_FMT = DateTimeFormatter.ofPattern("MMM d, yyyy")
            .withZone(ZoneOffset.UTC);

    private final UserSubscriptionRepository subscriptionRepository;
    private final UserRepository userRepository;
    private final EmailService emailService;
    private final CacheService cacheService;

    @Scheduled(cron = "0 0 8 * * *")
    public void sendExpiryReminders() {
        if (!cacheService.setIfAbsent(LOCK_KEY, "locked", LOCK_TTL)) {
            log.debug("SubscriptionExpiryReminderJob: lock held by another instance, skipping");
            return;
        }
        Instant start = Instant.now();
        try {
            Instant now = Instant.now();
            Instant in3Days = now.plus(Duration.ofDays(3));
            Instant endOfToday = now.truncatedTo(java.time.temporal.ChronoUnit.DAYS).plus(Duration.ofDays(1));

            List<UserSubscription> autoRenewing = subscriptionRepository
                    .findByStatusAndAutoRenewTrueAndEndDateBetween(SubscriptionStatus.ACTIVE, endOfToday, in3Days);
            for (UserSubscription sub : autoRenewing) {
                sendUpcomingChargeReminder(sub);
            }

            List<UserSubscription> manual = subscriptionRepository
                    .findByStatusAndAutoRenewFalseAndEndDateBetween(SubscriptionStatus.ACTIVE, endOfToday, in3Days);
            for (UserSubscription sub : manual) {
                sendReminderEmail(sub);
            }

            List<UserSubscription> dueToday = subscriptionRepository
                    .findByStatusAndAutoRenewFalseAndEndDateBetween(SubscriptionStatus.ACTIVE, now, endOfToday);
            for (UserSubscription sub : dueToday) {
                sendPayNowNudge(sub);
            }

            int total = autoRenewing.size() + manual.size() + dueToday.size();
            if (total > 0) {
                log.info("SubscriptionExpiryReminderJob: sent {} reminder emails in {}ms",
                        total, Duration.between(start, Instant.now()).toMillis());
            }
        } finally {
            cacheService.delete(LOCK_KEY);
        }
    }

    private void sendUpcomingChargeReminder(UserSubscription sub) {
        userRepository.findById(sub.getUserId()).ifPresent(user -> {
            try {
                String planName = sub.getPlan() != null ? sub.getPlan().getName() : "your plan";
                String endDate = sub.getEndDate() != null ? DATE_FMT.format(sub.getEndDate()) : "soon";
                String name = user.getFirstName() != null ? user.getFirstName() : user.getEmail();
                emailService.sendUpcomingChargeEmail(user.getEmail(), name, planName, endDate);
            } catch (Exception ex) {
                log.warn("Failed to send upcoming-charge email to user {}: {}", sub.getUserId(), ex.getMessage());
            }
        });
    }

    private void sendPayNowNudge(UserSubscription sub) {
        userRepository.findById(sub.getUserId()).ifPresent(user -> {
            try {
                String planName = sub.getPlan() != null ? sub.getPlan().getName() : "your plan";
                String name = user.getFirstName() != null ? user.getFirstName() : user.getEmail();
                emailService.sendRenewalDueTodayEmail(user.getEmail(), name, planName);
            } catch (Exception ex) {
                log.warn("Failed to send pay-now nudge to user {}: {}", sub.getUserId(), ex.getMessage());
            }
        });
    }

    private void sendReminderEmail(UserSubscription sub) {
        userRepository.findById(sub.getUserId()).ifPresent(user -> {
            try {
                String planName = sub.getPlan() != null ? sub.getPlan().getName() : "your plan";
                String endDate = sub.getEndDate() != null ? DATE_FMT.format(sub.getEndDate()) : "soon";
                String name = user.getFirstName() != null ? user.getFirstName() : user.getEmail();
                emailService.sendSubscriptionExpiringEmail(user.getEmail(), name, endDate, planName);
            } catch (Exception ex) {
                log.warn("Failed to send expiry reminder email to user {}: {}", sub.getUserId(), ex.getMessage());
            }
        });
    }
}
