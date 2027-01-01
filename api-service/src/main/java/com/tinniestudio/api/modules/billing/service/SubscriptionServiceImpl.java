package com.tinniestudio.api.modules.billing.service;

import com.tinniestudio.api.modules.notification.service.EmailService;
import com.tinniestudio.api.modules.billing.dto.*;
import com.tinniestudio.api.modules.billing.repository.PaymentRepository;
import com.tinniestudio.api.modules.billing.repository.SubscriptionPlanRepository;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.shared.entity.*;
import com.tinniestudio.api.shared.entity.DomainEnums.*;
import com.tinniestudio.api.shared.exception.BadRequestException;
import com.tinniestudio.api.shared.exception.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class SubscriptionServiceImpl implements SubscriptionService {

    private static final java.time.format.DateTimeFormatter DATE_FMT = java.time.format.DateTimeFormatter
            .ofPattern("MMM d, yyyy").withZone(java.time.ZoneOffset.UTC);
    private final SubscriptionPlanRepository planRepository;
    private final UserSubscriptionRepository subscriptionRepository;
    private final PaymentRepository paymentRepository;
    private final com.tinniestudio.api.modules.user.repository.UserRepository userRepository;
    private final com.tinniestudio.api.modules.user.repository.UserProfileRepository userProfileRepository;
    private final CouponService couponService;
    private final StripeService stripeService;
    private final com.tinniestudio.api.shared.config.AppProperties appProperties;
    private final EmailService emailService;

    @Override
    @Transactional(readOnly = true)
    public List<PlanResponse> listPlans() {
        return planRepository.findByNameInAndIsActiveTrue(List.of("SILVER", "GOLD"))
                .stream()
                .map(PlanResponse::from)
                .collect(Collectors.toList());
    }

    @Override
    @Transactional(readOnly = true)
    public CouponValidationResponse validateCoupon(String code, UUID userId, UUID planId) {
        SubscriptionPlan plan = planRepository.findById(planId)
                .orElseThrow(() -> new ResourceNotFoundException("Plan not found"));

        CouponValidationResult result = couponService.validateCoupon(code, userId);
        if (!result.isValid()) {
            throw new BadRequestException(reasonMessage(result.getReason()));
        }

        BigDecimal originalPrice = plan.getPrice();
        BigDecimal finalPrice = applyDiscount(originalPrice, result);

        return CouponValidationResponse.builder()
                .valid(true)
                .couponId(result.getCouponId())
                .discountType(result.getDiscountType())
                .discountValue(result.getDiscountValue())
                .originalPrice(originalPrice)
                .finalPrice(finalPrice)
                .currency(plan.getCurrency())
                .build();
    }

    @Override
    @Transactional
    public PaymentSetupIntentResponse startPaymentSetup(UUID userId) {
        String customerId = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .map(UserSubscription::getStripeCustomerId)
                .filter(id -> id != null && !id.isBlank())
                .orElseGet(() -> {
                    String email = userRepository.findById(userId)
                            .map(u -> u.getEmail())
                            .orElseThrow(() -> new ResourceNotFoundException("User not found"));
                    return stripeService.createCustomer(email, Map.of("userId", userId.toString()));
                });

        StripeService.CreateSetupIntentResult result = stripeService.createSetupIntent(customerId);
        return PaymentSetupIntentResponse.builder()
                .setupIntentId(result.setupIntentId())
                .clientSecret(result.clientSecret())
                .build();
    }

    @Override
    @Transactional
    public void confirmPaymentSetup(UUID userId, PaymentSetupConfirmRequest request) {
        StripeService.VerifySetupIntentResult verified = stripeService.retrieveSetupIntent(request.getSetupIntentId());
        if (!verified.succeeded()) {
            throw new BadRequestException("Card setup was not completed successfully");
        }

        // Cross-user replay guard: a client-supplied setupIntentId must resolve to a
        // Stripe Customer
        // that was actually created for THIS user. Checked unconditionally against
        // Stripe Customer
        // metadata (set at creation time in startPaymentSetup) not merely against
        // whatever happens
        // to already be stored on an existing row, which fails open whenever that
        // column is null
        // (e.g. a legacy pre-card-on-file subscription, or simply no row yet for a
        // first-time user),
        // letting a leaked/stolen setupIntentId belonging to a different user's
        // customer be attached
        // to this user's subscription.
        Optional<String> ownerUserId = stripeService.resolveCustomerOwnerUserId(verified.customerId());
        if (ownerUserId.isEmpty() || !ownerUserId.get().equals(userId.toString())) {
            throw new BadRequestException("Setup intent does not belong to this user");
        }

        Optional<UserSubscription> existing = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId);

        // The real signal for "has this user ever completed paid card setup" is
        // whether a Stripe customer/payment method is already on file -- NOT whether a
        // UserSubscription row exists. Every signup auto-creates an ACTIVE FREE row
        // (see AuthService/OAuth2Service.createFreeSubscription), so `existing` is
        // populated for essentially every real user. Branching on row-existence here
        // used to mean first-time card setup silently fell into the "retry with
        // existing subscriber" branch below, which saves the card but never assigns
        // the chosen plan or schedules a trial -- the subscription stayed on FREE
        // forever with the card sitting unused. See
        // docs/superpowers/plans/2027-01-01-subscription-lifecycle-hole-fix.md.
        boolean isFirstRealSetup = existing.isEmpty() || existing.get().getStripeCustomerId() == null;

        if (isFirstRealSetup) {
            if (request.getPlanId() == null) {
                throw new BadRequestException("planId is required for initial card setup");
            }
            SubscriptionPlan plan = planRepository.findById(request.getPlanId())
                    .orElseThrow(() -> new ResourceNotFoundException("Plan not found"));
            assertPlanPurchasable(plan);

            UUID couponId = null;
            BigDecimal discountAmount = null;
            if (request.getCouponCode() != null && !request.getCouponCode().isBlank()) {
                CouponValidationResult coupon = couponService.validateCoupon(request.getCouponCode(), userId);
                if (!coupon.isValid()) {
                    throw new BadRequestException(reasonMessage(coupon.getReason()));
                }
                discountAmount = plan.getPrice().subtract(applyDiscount(plan.getPrice(), coupon));
                couponId = coupon.getCouponId();
            }

            Instant now = Instant.now();
            Instant trialEndsAt = now.plus(30, ChronoUnit.DAYS);

            // Reuse the existing row (the auto-created FREE one) instead of inserting a
            // second UserSubscription for the same user -- there is normally exactly
            // one row per user, and creating a duplicate here would leave the old FREE
            // row behind as an orphan that getSubscriptionStatus's
            // findByUserIdAndStatus(ACTIVE) could ambiguously match against.
            UserSubscription sub = existing.orElseGet(() -> {
                UserSubscription fresh = new UserSubscription();
                fresh.setUserId(userId);
                return fresh;
            });
            sub.setPlan(plan);
            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setAutoRenew(true);
            sub.setStartDate(now);
            sub.setEndDate(trialEndsAt);
            sub.setMaxDevices(plan.getMaxDevices() != null ? plan.getMaxDevices() : 1);
            sub.setStripeCustomerId(verified.customerId());
            sub.setStripePaymentMethodId(verified.paymentMethodId());
            sub.setTrialEndsAt(trialEndsAt);
            sub.setNextRenewalAt(trialEndsAt);
            sub.setPendingCouponId(couponId);
            sub.setPendingDiscountAmount(discountAmount);
            subscriptionRepository.save(sub);

            userProfileRepository.findById(userId).ifPresent(profile -> {
                profile.setPaymentSetup(true);
                userProfileRepository.save(profile);
            });
            userRepository.findById(userId)
                    .ifPresent(user -> emailService.sendSubscriptionActivatedEmail(user.getEmail(),
                            user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                            plan.getName()));

            log.info("Payment setup completed, trial started: userId={}, trialEndsAt={}", userId, trialEndsAt);
            return;
        }

        // Retry-with-new-card: the user already has a real Stripe customer/payment
        // method on file (a previous real setup succeeded); this call is either
        // replacing the card or retrying after a failure. Update the saved method and,
        // if the paid-through period has already elapsed or the last renewal failed,
        // attempt a fresh charge before access is restored -- otherwise paymentSetup
        // flipping to true would grant access without ever actually billing the new
        // card (mirrors enableCard's periodExpired check).
        UserSubscription sub = existing.get();
        sub.setStripeCustomerId(verified.customerId());
        userRepository.findById(userId).ifPresent(user -> emailService.sendPaymentMethodSavedEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));
        applyPaymentMethod(sub, verified.paymentMethodId());
    }

    @Override
    @Transactional
    public void disableCard(UUID userId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        sub.setAutoRenew(false);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(false);
            userProfileRepository.save(profile);
        });
        String endDate = sub.getEndDate() != null
                ? DATE_FMT.format(sub.getEndDate())
                : "the end of your current period";
        userRepository.findById(userId).ifPresent(user -> emailService.sendAutoRenewDisabledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                endDate));
        log.info("Card disabled: userId={}, endDate={}", userId, sub.getEndDate());
    }

    @Override
    @Transactional
    public void enableCard(UUID userId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));

        // An account that never completed card setup (no Stripe customer/payment method
        // at all
        // e.g. a grandfathered legacy subscriber, see
        // docs/superpowers/specs/2026-10-26-legacy-
        // card-setup-grandfathering-design.md) has nothing to "re-enable." Without this
        // check,
        // chargeOffSession(null, null, ...) fails inside Stripe, gets swallowed into a
        // normal
        // PAST_DUE status update by processRenewal, and this method would return
        // successfully
        // anyway the client then shows "Card re-enabled!" for a card that was never
        // added.
        if (sub.getStripeCustomerId() == null || sub.getStripePaymentMethodId() == null) {
            throw new BadRequestException("No card on file to re-enable add a new card instead");
        }

        boolean expired = sub.getEndDate() != null && sub.getEndDate().isBefore(Instant.now());
        sub.setAutoRenew(true);
        subscriptionRepository.save(sub);
        userProfileRepository.findById(userId).ifPresent(profile -> {
            profile.setPaymentSetup(true);
            userProfileRepository.save(profile);
        });

        userRepository.findById(userId).ifPresent(user -> emailService.sendAutoRenewEnabledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));

        if (expired) {
            // Auto-renew is already turned back on and saved above a renewal-charge
            // failure here
            // (Stripe outage, declined card, etc.) shouldn't turn "re-enable my card" into
            // a 500 for
            // the caller. processRenewal runs in its own REQUIRES_NEW transaction, so a
            // failure only
            // rolls back its own charge/status update; getSubscriptionStatus will correctly
            // report
            // PAST_DUE/EXPIRED afterwards and the existing /account/billing-gate flow lets
            // the user retry.
            try {
                processRenewal(sub.getId());
            } catch (Exception ex) {
                log.error("Renewal attempt failed while re-enabling card for subscription {}: {}",
                        sub.getId(), ex.getMessage(), ex);
            }
        }
    }

    @Override
    @Transactional
    public void retryPayment(UUID userId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        if (sub.getStatus() != SubscriptionStatus.PAST_DUE) {
            throw new BadRequestException("Subscription is not past due");
        }
        processRenewal(sub.getId());
        // processRenewal() doesn't throw or otherwise signal failure if the retried
        // charge is
        // declined again it swallows that into a PAST_DUE status + log.warn. This
        // email fires
        // unconditionally after processRenewal() returns, mirroring the frontend's
        // pre-existing
        // "Payment succeeded!" toast, which has the exact same
        // always-fires-if-no-exception
        // behavior. Not fixed here a pre-existing quirk, out of scope for this
        // migration.
        userRepository.findById(userId).ifPresent(user -> emailService.sendPaymentSucceededEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail()));
    }

    @Override
    @Transactional
    public void switchPlan(UUID userId, UUID newPlanId) {
        UserSubscription sub = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        SubscriptionPlan newPlan = planRepository.findById(newPlanId)
                .orElseThrow(() -> new ResourceNotFoundException("Plan not found"));
        assertPlanPurchasable(newPlan);
        sub.setPendingPlanId(newPlanId);
        subscriptionRepository.save(sub);
        userRepository.findById(userId).ifPresent(user -> emailService.sendPlanSwitchScheduledEmail(user.getEmail(),
                user.getFirstName() != null ? user.getFirstName() : user.getEmail(),
                newPlan.getName()));
    }

    @Override
    @Transactional(readOnly = true)
    public SubscriptionStatusResponse getSubscriptionStatus(UUID userId) {
        UserSubscription sub = subscriptionRepository.findByUserIdAndStatus(userId, SubscriptionStatus.ACTIVE)
                .or(() -> subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId))
                .orElse(null);

        List<SubscriptionStatusResponse.PaymentSummary> paymentHistory = paymentRepository
                .findByUserIdOrderByCreatedAtDesc(userId).stream()
                .map(p -> SubscriptionStatusResponse.PaymentSummary.builder()
                        .paymentId(p.getId())
                        .paymentReference(p.getProviderReference())
                        .amount(p.getAmount())
                        .currency(p.getCurrency())
                        .status(p.getStatus().name())
                        .paidAt(p.getPaidAt())
                        .build())
                .collect(Collectors.toList());

        if (sub == null) {
            return SubscriptionStatusResponse.builder()
                    .plan("FREE").status("ACTIVE").autoRenew(false)
                    .maxDevices(1)
                    .payments(paymentHistory)
                    .paymentSetup(false).hasAccess(false).blockReason("NEEDS_SETUP")
                    .build();
        }

        Instant now = Instant.now();
        boolean periodExpired = sub.getEndDate() != null && sub.getEndDate().isBefore(now);
        String effectiveStatus = periodExpired ? SubscriptionStatus.EXPIRED.name() : sub.getStatus().name();

        Optional<UserProfile> profile = userProfileRepository.findById(userId);
        boolean paymentSetup = profile.map(UserProfile::isPaymentSetup).orElse(false);
        StripeService.CardDetails cardDetails = stripeService.getCardDetails(sub.getStripePaymentMethodId());

        // The legacy "grandfathered accounts are permanently exempt from needing a
        // card" carve-out (V60, 2026-10-26) is retired: every FREE-plan subscription,
        // old or new, now gets a 30-day trial window (backfilled by V64 and assigned
        // going forward by SubscriptionExpirationJob) and is blocked exactly like an
        // EXPIRED paid plan once that window lapses with no card on file. See
        // docs/superpowers/plans/2027-01-01-subscription-lifecycle-hole-fix.md.
        String blockReason;
        boolean hasAccess;
        if (!paymentSetup && sub.getStripeCustomerId() == null && !periodExpired) {
            blockReason = "NEEDS_SETUP";
            hasAccess = false;
        } else if (sub.getStatus() == SubscriptionStatus.PAST_DUE) {
            blockReason = "PAST_DUE";
            hasAccess = false;
        } else if (periodExpired) {
            // Elapsed paid-through period blocks access regardless of paymentSetup
            // otherwise
            // adding a new card (which flips paymentSetup to true) would grant access even
            // if the
            // renewal charge triggered alongside it hasn't actually succeeded yet.
            blockReason = "EXPIRED";
            hasAccess = false;
        } else {
            blockReason = null;
            hasAccess = true;
        }

        SubscriptionPlan subPlan = sub.getPlan();
        String planName = (subPlan != null && !periodExpired) ? subPlan.getName() : "FREE";
        int maxDevices = periodExpired ? 1 : (sub.getMaxDevices() != null ? sub.getMaxDevices() : 1);

        return SubscriptionStatusResponse.builder()
                .subscriptionId(sub.getId())
                .plan(planName)
                .status(effectiveStatus)
                .startDate(sub.getStartDate())
                .endDate(sub.getEndDate())
                .autoRenew(Boolean.TRUE.equals(sub.getAutoRenew()))
                .cancelledAt(sub.getCancelledAt())
                .maxDevices(maxDevices)
                .payments(paymentHistory)
                .paymentSetup(paymentSetup)
                .cardBrand(cardDetails.brand())
                .cardLast4(cardDetails.last4())
                .hasAccess(hasAccess)
                .blockReason(blockReason)
                .trialEndsAt(sub.getTrialEndsAt())
                .nextRenewalAt(sub.getNextRenewalAt())
                .pendingPlanId(sub.getPendingPlanId())
                .build();
    }

    @Override
    // REQUIRES_NEW so a failed charge/renewal attempt only rolls back its own work,
    // never the
    // caller's already-succeeded changes (e.g. confirmPaymentSetup's card save, or
    // enableCard's
    // auto-renew flip) see applyPaymentMethod/enableCard's try/catch around the
    // call to this.
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void processRenewal(UUID subscriptionId) {
        UserSubscription sub = subscriptionRepository.findByIdForUpdate(subscriptionId)
                .orElseThrow(() -> new ResourceNotFoundException("Subscription not found"));

        if (!Boolean.TRUE.equals(sub.getAutoRenew())) {
            log.info("Subscription {} no longer set to auto-renew, skipping", subscriptionId);
            return;
        }

        // A concurrent call (e.g. the renewal job overlapping a manual retry, or two
        // overlapping
        // job runs if one exceeds its lock duration) may have already advanced
        // nextRenewalAt into
        // the future by the time this call acquires the row lock above. Re-checking
        // here rather
        // than trusting the batch SELECT that happened before the lock prevents a
        // stale duplicate
        // call from charging the card a second time for the same period: the
        // idempotency key is
        // derived from nextRenewalAt, so once it's advanced, a second call would
        // compute a
        // different key and genuinely double-charge instead of being deduplicated by
        // Stripe.
        if (sub.getNextRenewalAt() != null && sub.getNextRenewalAt().isAfter(Instant.now())) {
            log.info("Subscription {} already renewed (nextRenewalAt is in the future)  "
                    + "skipping duplicate processRenewal call", subscriptionId);
            return;
        }

        chargeSubscription(sub, subscriptionId);
    }

    /**
     * The actual charge/Payment/status-transition logic, shared by processRenewal
     * (auto-renew path, guarded by the autoRenew/nextRenewalAt checks above) and
     * payNow (manual path for a subscription that has auto-renew deliberately turned
     * off -- it must NOT be blocked by processRenewal's "only charge if
     * autoRenew=true" guard, since that guard is exactly what payNow exists to bypass
     * on the user's explicit request).
     */
    private void chargeSubscription(UserSubscription sub, UUID subscriptionId) {
        if (sub.getPendingPlanId() != null) {
            SubscriptionPlan newPlan = planRepository.findById(sub.getPendingPlanId()).orElse(null);
            if (newPlan != null) {
                sub.setPlan(newPlan);
            } else {
                log.warn("Subscription {} had pendingPlanId {} that no longer resolves to a plan  "
                        + "switch dropped, staying on the current plan", subscriptionId, sub.getPendingPlanId());
            }
            sub.setPendingPlanId(null);
        }

        SubscriptionPlan plan = sub.getPlan();
        BigDecimal amount = plan.getPrice();
        if (sub.getPendingDiscountAmount() != null) {
            amount = amount.subtract(sub.getPendingDiscountAmount()).max(BigDecimal.ZERO);
        }
        long amountCents = amount.multiply(BigDecimal.valueOf(100)).longValue();
        // nextRenewalAt is null for any row created before
        // V59__add_recurring_billing_fields.sql
        // added the column (no backfill ran) the dedup guard above already treats
        // null as "not
        // in the future" (i.e. proceed), so mirror that here instead of dereferencing
        // it directly.
        // "initial" is stable across retries of this same never-yet-renewed row and
        // gets replaced
        // by a real timestamp the moment this method succeeds once (see
        // setNextRenewalAt below).
        String idempotencyKey = "renewal-" + subscriptionId + "-"
                + (sub.getNextRenewalAt() != null ? String.valueOf(sub.getNextRenewalAt().getEpochSecond())
                        : "initial");

        StripeService.ChargeResult result = stripeService.chargeOffSession(
                sub.getStripeCustomerId(), sub.getStripePaymentMethodId(),
                amountCents, plan.getCurrency(), idempotencyKey);

        if (result.succeeded()) {
            // Anchor the new 30-day period to the moment the charge actually succeeded, not
            // to the
            // (possibly long-stale) scheduled nextRenewalAt. This method is only ever
            // reached once
            // nextRenewalAt <= now (see the dedup guard above), so "on time" and "lapsed"
            // renewals
            // both land here with nextRenewalAt in the past for an on-time renewal that's
            // just the
            // cron's processing lag (minutes/hours), but for a subscription that lapsed
            // (declined
            // card retried days later, or a user recharging after letting it expire)
            // nextRenewalAt
            // can be weeks stale. Anchoring to nextRenewalAt in that case would grant only
            // a few days
            // of access for a full period's payment and could even schedule the next charge
            // almost
            // immediately. There is no legitimate path where a renewal is processed BEFORE
            // its
            // scheduled date, so using "now" here never costs an on-time renewer any days.
            Instant renewedAt = Instant.now();

            Payment payment = new Payment();
            payment.setUserId(sub.getUserId());
            payment.setSubscriptionId(sub.getId());
            payment.setPlanId(plan.getId());
            payment.setType(PaymentType.RENEWAL);
            payment.setProviderReference(result.paymentIntentId());
            payment.setAmount(amount);
            payment.setCurrency(plan.getCurrency());
            payment.setStatus(PaymentStatus.SUCCESSFUL);
            payment.setPaidAt(renewedAt);
            payment.setCouponId(sub.getPendingCouponId());
            payment.setDiscountAmount(sub.getPendingDiscountAmount());
            paymentRepository.save(payment);

            if (sub.getPendingCouponId() != null) {
                try {
                    couponService.redeemCoupon(sub.getPendingCouponId(), sub.getUserId(), sub.getId());
                } catch (Exception ex) {
                    log.warn("Coupon redemption failed for couponId={}: {}", sub.getPendingCouponId(), ex.getMessage());
                }
            }

            sub.setStatus(SubscriptionStatus.ACTIVE);
            sub.setTrialEndsAt(null);
            sub.setPendingCouponId(null);
            sub.setPendingDiscountAmount(null);
            // The new paid-through period is always N days from the moment the charge
            // actually
            // succeeded, not from the (possibly long-stale) nextRenewalAt see the comment
            // above
            // for why this is important. N is configurable
            // (app.subscription.renewal-period-days,
            // default 30) so it can be shortened for manual payment-flow testing without
            // editing
            // source, instead of hardcoding a test value directly here as a prior change
            // did.
            int renewalPeriodDays = appProperties.getSubscription().getRenewalPeriodDays();
            sub.setEndDate(renewedAt.plus(renewalPeriodDays, ChronoUnit.DAYS));
            sub.setNextRenewalAt(renewedAt.plus(renewalPeriodDays, ChronoUnit.DAYS));
            subscriptionRepository.save(sub);
            log.info("Renewal succeeded: subscriptionId={}, nextRenewalAt={}", subscriptionId, sub.getNextRenewalAt());
        } else {
            // Only notify on the transition into PAST_DUE, not on every subsequent daily
            // retry attempt while the card is still bad the retry query
            // (findByAutoRenewTrueAndNextRenewalAtLessThanEqual) doesn't filter by status
            // and nextRenewalAt isn't advanced on failure, so this branch runs again every
            // day until the user fixes their card; without this guard they'd get a fresh
            // "payment failed" email every single day.
            boolean alreadyPastDue = sub.getStatus() == SubscriptionStatus.PAST_DUE;
            sub.setStatus(SubscriptionStatus.PAST_DUE);
            subscriptionRepository.save(sub);
            log.warn("Renewal failed: subscriptionId={}, reason={}", subscriptionId, result.failureReason());
            boolean noCardOnFile = sub.getStripeCustomerId() == null || sub.getStripePaymentMethodId() == null;
            if (!alreadyPastDue) {
                userRepository.findById(sub.getUserId()).ifPresent(user -> {
                    String email = user.getEmail();
                    String name = user.getFirstName() != null ? user.getFirstName() : user.getEmail();
                    if (noCardOnFile) {
                        emailService.sendNoCardOnFileEmail(email, name, plan.getName());
                    } else {
                        emailService.sendPaymentFailedEmail(email, name, plan.getName(), result.failureReason());
                    }
                });
            }
        }
    }

    @Override
    @Transactional
    public void payNow(UUID userId) {
        UserSubscription existing = subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        if (Boolean.TRUE.equals(existing.getAutoRenew())) {
            throw new BadRequestException("Auto-renew is already on; payment happens automatically");
        }
        if (existing.getStripeCustomerId() == null || existing.getStripePaymentMethodId() == null) {
            throw new BadRequestException("No card on file -- add a card first");
        }
        // Re-fetch under the row lock (same pattern as processRenewal) rather than
        // charging the instance loaded above -- guards against a concurrent disable
        // flipping autoRenew/the card mid-request. Calls chargeSubscription directly,
        // not processRenewal: that method's very first guard skips any subscription
        // where autoRenew isn't true, which is exactly the state payNow is meant to
        // operate on.
        UserSubscription sub = subscriptionRepository.findByIdForUpdate(existing.getId())
                .orElseThrow(() -> new ResourceNotFoundException("No subscription found"));
        if (Boolean.TRUE.equals(sub.getAutoRenew()) || sub.getStripeCustomerId() == null
                || sub.getStripePaymentMethodId() == null) {
            throw new BadRequestException("Subscription state changed -- please retry");
        }
        chargeSubscription(sub, sub.getId());
    }

    @Override
    @Transactional
    public void completeSetupFromWebhook(String stripeCustomerId, String paymentMethodId) {
        subscriptionRepository.findByStripeCustomerId(stripeCustomerId).ifPresentOrElse(sub -> {
            if (java.util.Objects.equals(paymentMethodId, sub.getStripePaymentMethodId())) {
                log.info("setup_intent.succeeded webhook: already applied for customer {}, skipping", stripeCustomerId);
                return;
            }
            applyPaymentMethod(sub, paymentMethodId);
        }, () -> log.warn("setup_intent.succeeded webhook: no subscription found for customer {}", stripeCustomerId));
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    /**
     * Shared by confirmPaymentSetup's existing-subscription branch and the
     * setup_intent.succeeded
     * webhook safety net. Re-triggers a real renewal attempt not just a flag flip
     * whenever the
     * paid period already expired or the last renewal failed, so access is never
     * restored without
     * an actual successful charge (see the security-review fix in Tasks 4-5).
     */
    private void applyPaymentMethod(UserSubscription sub, String paymentMethodId) {
        boolean periodExpired = sub.getEndDate() != null && sub.getEndDate().isBefore(Instant.now());
        sub.setStripePaymentMethodId(paymentMethodId);
        if (periodExpired || sub.getStatus() == SubscriptionStatus.PAST_DUE) {
            sub.setAutoRenew(true);
        }
        subscriptionRepository.save(sub);
        userProfileRepository.findById(sub.getUserId()).ifPresent(profile -> {
            profile.setPaymentSetup(true);
            userProfileRepository.save(profile);
        });
        if (periodExpired || sub.getStatus() == SubscriptionStatus.PAST_DUE) {
            // The card itself is already saved above (stripePaymentMethodId +
            // paymentSetup=true)
            // don't let a renewal-charge failure here undo that and turn "I added my card"
            // into a
            // generic 500. processRenewal runs in its own REQUIRES_NEW transaction, so a
            // failure
            // only rolls back its own charge/status update, never the card save that
            // already
            // committed; getSubscriptionStatus will correctly report PAST_DUE/EXPIRED
            // afterwards,
            // and the existing /account/billing-gate flow lets the user retry.
            try {
                processRenewal(sub.getId());
            } catch (Exception ex) {
                log.error("Renewal attempt failed while applying new payment method for subscription {}: {}",
                        sub.getId(), ex.getMessage(), ex);
            }
        }
    }

    /**
     * Only SILVER/GOLD are user-selectable FREE is system-assigned, and any other
     * plan isn't
     * meant to be chosen directly. Enforced wherever a user supplies a planId
     * (initial card setup,
     * plan switch).
     */
    private void assertPlanPurchasable(SubscriptionPlan plan) {
        if (!"SILVER".equalsIgnoreCase(plan.getName()) && !"GOLD".equalsIgnoreCase(plan.getName())) {
            throw new BadRequestException("Plan is not available for purchase");
        }
    }

    private BigDecimal applyDiscount(BigDecimal price, CouponValidationResult coupon) {
        if (coupon.getDiscountType() == DiscountType.PERCENTAGE) {
            BigDecimal factor = BigDecimal.ONE.subtract(
                    coupon.getDiscountValue().divide(BigDecimal.valueOf(100), 4, RoundingMode.HALF_UP));
            return price.multiply(factor).setScale(2, RoundingMode.HALF_UP);
        } else {
            return price.subtract(coupon.getDiscountValue()).max(BigDecimal.ZERO).setScale(2, RoundingMode.HALF_UP);
        }
    }

    private String reasonMessage(String reason) {
        return switch (reason != null ? reason : "") {
            case "expired" -> "Coupon has expired";
            case "already_used" -> "You have already used this coupon";
            case "limit_reached" -> "Coupon usage limit has been reached";
            case "not_found" -> "Coupon not found";
            default -> "Invalid coupon";
        };
    }
}
