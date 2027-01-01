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
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Slf4j
@Component
@RequiredArgsConstructor
public class SubscriptionExpirationJob {

    private static final String LOCK_KEY = "tinnie:lock:subscription-expiration";
    private static final Duration LOCK_TTL = Duration.ofHours(2);

    private final UserSubscriptionRepository subscriptionRepository;
    private final UserRepository userRepository;
    private final EmailService emailService;
    private final CacheService cacheService;

    @Scheduled(cron = "0 0 1 * * *")
    @Transactional
    public void expireSubscriptions() {
        if (!cacheService.setIfAbsent(LOCK_KEY, "locked", LOCK_TTL)) {
            log.debug("SubscriptionExpirationJob: lock held by another instance, skipping");
            return;
        }
        Instant start = Instant.now();
        try {
            backfillFreeTrialWindows();

            List<UserSubscription> expired = subscriptionRepository
                    .findByStatusAndEndDateBefore(SubscriptionStatus.ACTIVE, Instant.now());

            for (UserSubscription sub : expired) {
                sub.setStatus(SubscriptionStatus.EXPIRED);
                sendExpiryEmail(sub);
            }
            if (!expired.isEmpty()) {
                subscriptionRepository.saveAll(expired);
                log.info("SubscriptionExpirationJob: expired {} subscriptions in {}ms",
                        expired.size(), Duration.between(start, Instant.now()).toMillis());
            }
        } finally {
            cacheService.delete(LOCK_KEY);
        }
    }

    // Every signup auto-creates an ACTIVE FREE UserSubscription with no
    // startDate/endDate/trialEndsAt/nextRenewalAt (see AuthService/OAuth2Service
    // .createFreeSubscription). Without this, such a row never satisfies
    // findByStatusAndEndDateBefore's "endDate < now" predicate -- a null column
    // never
    // compares true against anything -- so it would sit ACTIVE with full access
    // forever. This pass gives every such row a real 30-day window (anchored to its
    // existing startDate if it has one, else "now") so the expire pass right below
    // can
    // act on it once that window lapses, exactly like any paid plan going EXPIRED.
    // Runs on every invocation, not just once, because new FREE rows are created by
    // every signup continuously -- this is the "plan validation" worker, not a
    // one-time migration.
    private void backfillFreeTrialWindows() {
        List<UserSubscription> needsWindow = subscriptionRepository
                .findByStatusAndEndDateIsNullAndPlanNameIgnoreCase(SubscriptionStatus.ACTIVE, "FREE");
        if (needsWindow.isEmpty()) {
            return;
        }
        for (UserSubscription sub : needsWindow) {
            Instant anchor = sub.getStartDate() != null ? sub.getStartDate() : Instant.now();
            if (sub.getStartDate() == null) {
                sub.setStartDate(anchor);
            }
            Instant windowEnd = anchor.plus(30, java.time.temporal.ChronoUnit.DAYS);
            sub.setEndDate(windowEnd);
            sub.setNextRenewalAt(windowEnd);
        }
        subscriptionRepository.saveAll(needsWindow);
        log.info("SubscriptionExpirationJob: assigned 30-day trial windows to {} FREE subscriptions",
                needsWindow.size());
    }

    private void sendExpiryEmail(UserSubscription sub) {
        userRepository.findById(sub.getUserId()).ifPresent(user -> {
            try {
                emailService.sendSubscriptionExpiredEmail(user.getEmail(),
                        user.getFirstName() != null ? user.getFirstName() : user.getEmail());
            } catch (Exception ex) {
                log.warn("Failed to send expiry email to user {}: {}", sub.getUserId(), ex.getMessage());
            }
        });
    }
}
