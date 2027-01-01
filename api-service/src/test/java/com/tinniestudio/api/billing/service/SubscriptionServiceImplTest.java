package com.tinniestudio.api.modules.billing.service;

import com.tinniestudio.api.modules.notification.service.EmailService;
import com.tinniestudio.api.modules.billing.dto.PaymentSetupConfirmRequest;
import com.tinniestudio.api.modules.billing.repository.PaymentRepository;
import com.tinniestudio.api.modules.billing.repository.SubscriptionPlanRepository;
import com.tinniestudio.api.modules.billing.repository.UserSubscriptionRepository;
import com.tinniestudio.api.modules.billing.service.StripeService;
import com.tinniestudio.api.modules.billing.service.SubscriptionServiceImpl;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class SubscriptionServiceImplTest {

    @Mock
    private SubscriptionPlanRepository planRepository;
    @Mock
    private UserSubscriptionRepository subscriptionRepository;
    @Mock
    private PaymentRepository paymentRepository;
    @Mock
    private UserRepository userRepository;
    @Mock
    private UserProfileRepository userProfileRepository;
    @Mock
    private CouponService couponService;
    @Mock
    private StripeService stripeService;
    @Mock
    private EmailService emailService;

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
                emailService);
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
    @DisplayName("confirmPaymentSetup on a user's auto-created FREE row assigns the chosen plan and starts the trial")
    void confirmPaymentSetup_existingFreeRow_upgradesPlanAndStartsTrial() {
        UUID userId = UUID.randomUUID();
        UUID planId = UUID.randomUUID();

        UserSubscription freeSub = new UserSubscription();
        freeSub.setId(UUID.randomUUID());
        freeSub.setUserId(userId);
        SubscriptionPlan freePlan = new SubscriptionPlan();
        freePlan.setName("FREE");
        freeSub.setPlan(freePlan);
        freeSub.setStatus(SubscriptionStatus.ACTIVE);
        // The bug: every real user has this auto-created row with no Stripe data yet.
        freeSub.setStripeCustomerId(null);
        freeSub.setStripePaymentMethodId(null);

        SubscriptionPlan silverPlan = new SubscriptionPlan();
        silverPlan.setId(planId);
        silverPlan.setName("SILVER");
        silverPlan.setPrice(new java.math.BigDecimal("9.99"));
        silverPlan.setMaxDevices(2);

        PaymentSetupConfirmRequest request = new PaymentSetupConfirmRequest();
        request.setSetupIntentId("seti_123");
        request.setPlanId(planId);

        when(stripeService.retrieveSetupIntent("seti_123"))
                .thenReturn(new StripeService.VerifySetupIntentResult("seti_123", "cus_123", "pm_123", true));
        when(stripeService.resolveCustomerOwnerUserId("cus_123")).thenReturn(Optional.of(userId.toString()));
        when(subscriptionRepository.findTopByUserIdOrderByCreatedAtDesc(userId)).thenReturn(Optional.of(freeSub));
        when(planRepository.findById(planId)).thenReturn(Optional.of(silverPlan));
        when(userRepository.findById(userId)).thenReturn(Optional.empty());
        when(userProfileRepository.findById(userId)).thenReturn(Optional.empty());

        service.confirmPaymentSetup(userId, request);

        assertThat(freeSub.getPlan().getName()).isEqualTo("SILVER");
        assertThat(freeSub.getStripeCustomerId()).isEqualTo("cus_123");
        assertThat(freeSub.getStripePaymentMethodId()).isEqualTo("pm_123");
        assertThat(freeSub.getTrialEndsAt()).isNotNull();
        assertThat(freeSub.getNextRenewalAt()).isEqualTo(freeSub.getTrialEndsAt());
        assertThat(freeSub.getEndDate()).isEqualTo(freeSub.getTrialEndsAt());
        verify(subscriptionRepository).save(freeSub);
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
        // A real existing card-on-file subscriber, not the auto-created FREE row with
        // no Stripe data yet -- stripeCustomerId present is exactly what routes this
        // into confirmPaymentSetup's "retry/replace card" branch instead of
        // "first-ever setup".
        existing.setStripeCustomerId("cus_existing");
        existing.setStripePaymentMethodId("pm_existing");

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

    @Test
    @DisplayName("processRenewal: declined card sets PAST_DUE and sends sendPaymentFailedEmail")
    void processRenewal_declinedCard_sendsPaymentFailedEmail() {
        UUID userId = UUID.randomUUID();
        User user = buildUser(userId);
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setId(UUID.randomUUID());
        plan.setName("GOLD");
        plan.setPrice(java.math.BigDecimal.TEN);
        plan.setCurrency("usd");

        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);
        sub.setStatus(SubscriptionStatus.ACTIVE);
        sub.setAutoRenew(true);
        sub.setPlan(plan);
        sub.setStripeCustomerId("cus_111");
        sub.setStripePaymentMethodId("pm_111");
        sub.setNextRenewalAt(Instant.now().minus(1, java.time.temporal.ChronoUnit.DAYS));

        when(subscriptionRepository.findByIdForUpdate(sub.getId())).thenReturn(Optional.of(sub));
        when(stripeService.chargeOffSession(eq("cus_111"), eq("pm_111"), any(Long.class), eq("usd"), any()))
                .thenReturn(new StripeService.ChargeResult(null, false, "card_declined"));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.processRenewal(sub.getId());

        assertThat(sub.getStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
        verify(emailService).sendPaymentFailedEmail(eq("jane@example.com"), any(), eq("GOLD"), eq("card_declined"));
    }

    @Test
    @DisplayName("processRenewal with no card on file sends the no-card email, not the generic payment-failed email")
    void processRenewal_noCardOnFile_sendsNoCardEmail() {
        UUID subscriptionId = UUID.randomUUID();
        UUID userId = UUID.randomUUID();
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setId(UUID.randomUUID());
        plan.setName("SILVER");
        plan.setPrice(java.math.BigDecimal.TEN);
        plan.setCurrency("usd");

        UserSubscription sub = new UserSubscription();
        sub.setId(subscriptionId);
        sub.setUserId(userId);
        sub.setPlan(plan);
        sub.setAutoRenew(true);
        sub.setStripeCustomerId(null);
        sub.setStripePaymentMethodId(null);
        sub.setStatus(SubscriptionStatus.ACTIVE);

        User user = new User();
        user.setEmail("user@example.com");
        user.setFirstName("Jane");

        when(subscriptionRepository.findByIdForUpdate(subscriptionId)).thenReturn(Optional.of(sub));
        when(stripeService.chargeOffSession(isNull(), isNull(), anyLong(), any(), anyString()))
                .thenReturn(new StripeService.ChargeResult(null, false, "No such customer"));
        when(userRepository.findById(userId)).thenReturn(Optional.of(user));

        service.processRenewal(subscriptionId);

        verify(emailService).sendNoCardOnFileEmail(eq("user@example.com"), eq("Jane"), eq("SILVER"));
        verify(emailService, never()).sendPaymentFailedEmail(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("processRenewal: already PAST_DUE from a prior failed attempt does not re-send sendPaymentFailedEmail")
    void processRenewal_alreadyPastDue_doesNotResendEmail() {
        UUID userId = UUID.randomUUID();
        SubscriptionPlan plan = new SubscriptionPlan();
        plan.setId(UUID.randomUUID());
        plan.setName("GOLD");
        plan.setPrice(java.math.BigDecimal.TEN);
        plan.setCurrency("usd");

        UserSubscription sub = new UserSubscription();
        sub.setId(UUID.randomUUID());
        sub.setUserId(userId);
        sub.setStatus(SubscriptionStatus.PAST_DUE);
        sub.setAutoRenew(true);
        sub.setPlan(plan);
        sub.setStripeCustomerId("cus_222");
        sub.setStripePaymentMethodId("pm_222");
        sub.setNextRenewalAt(Instant.now().minus(1, java.time.temporal.ChronoUnit.DAYS));

        when(subscriptionRepository.findByIdForUpdate(sub.getId())).thenReturn(Optional.of(sub));
        when(stripeService.chargeOffSession(eq("cus_222"), eq("pm_222"), any(Long.class), eq("usd"), any()))
                .thenReturn(new StripeService.ChargeResult(null, false, "card_declined"));

        service.processRenewal(sub.getId());

        assertThat(sub.getStatus()).isEqualTo(SubscriptionStatus.PAST_DUE);
        org.mockito.Mockito.verifyNoInteractions(emailService);
    }
}