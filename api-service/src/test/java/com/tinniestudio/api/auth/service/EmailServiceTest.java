package com.tinniestudio.api.auth.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import com.tinniestudio.api.modules.auth.service.EmailService;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.email.ResendEmailService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@org.junit.jupiter.api.extension.ExtendWith(MockitoExtension.class)
class EmailServiceTest {

    @org.mockito.Mock
    private ResendEmailService resendEmailService;
    private AppProperties appProperties;
    private EmailService emailService;

    @BeforeEach
    void setUp() {
        appProperties = new AppProperties();
        appProperties.setBaseUrl("http://localhost:8080");
        appProperties.setFrontendUrl("http://localhost:3000");
        emailService = new EmailService(resendEmailService, appProperties);
    }

    @Test
    @DisplayName("sendVerificationEmail builds correct link and sends message")
    void sendVerificationEmail() {
        emailService.sendVerificationEmail("user@example.com", "Jane Doe", "token123");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Verify");
        assertThat(req.html()).contains("token123");
        assertThat(req.html()).contains("http://localhost:3000/verify-email?token=token123");
    }

    @Test
    @DisplayName("sendPasswordResetEmail builds correct link and sends message")
    void sendPasswordResetEmail() {
        emailService.sendPasswordResetEmail("user@example.com", "Jane Doe", "reset-token");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Reset");
        assertThat(req.html()).contains("reset-token");
        assertThat(req.html()).contains("http://localhost:3000/reset-password?token=reset-token");
    }

    @Test
    @DisplayName("sendNewTicketAlert sends to the configured recipient with ticket details")
    void sendNewTicketAlert_sendsToConfiguredRecipient() {
        appProperties.getSupport().setAlertRecipientEmail("support-ops@tinniestudio.com");
        emailService = new EmailService(resendEmailService, appProperties);

        emailService.sendNewTicketAlert("TKT-ABC123", "Can't play episode 3", "jane@example.com");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("support-ops@tinniestudio.com");
        assertThat(req.subject()).contains("TKT-ABC123");
        // The apostrophe is HTML-escaped (&#39;) since subject is interpolated via
        // HtmlUtils.htmlEscape —
        // see the dedicated injection test below for why.
        assertThat(req.html()).contains("Can&#39;t play episode 3");
        assertThat(req.html()).contains("jane@example.com");
    }

    @Test
    @DisplayName("sendNewTicketAlert HTML-escapes a subject containing markup, since it's free-text any user can set")
    void sendNewTicketAlert_escapesHtmlInSubject() {
        appProperties.getSupport().setAlertRecipientEmail("support-ops@tinniestudio.com");
        emailService = new EmailService(resendEmailService, appProperties);

        emailService.sendNewTicketAlert("TKT-ABC123", "<script>alert(1)</script>", "jane@example.com");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.html()).doesNotContain("<script>");
        assertThat(req.html()).contains("&lt;script&gt;");
    }

    @Test
    @DisplayName("sendNewTicketAlert skips sending (no throw) when no recipient is configured")
    void sendNewTicketAlert_noRecipientConfigured_skipsSilently() {
        appProperties.getSupport().setAlertRecipientEmail("");
        emailService = new EmailService(resendEmailService, appProperties);

        emailService.sendNewTicketAlert("TKT-ABC123", "Subject", "jane@example.com");

        verify(resendEmailService, never()).sendEmail(org.mockito.ArgumentMatchers.any());
    }

    @Test
    @DisplayName("sendLoginNotificationEmail sends a new-sign-in notice")
    void sendLoginNotificationEmail() {
        emailService.sendLoginNotificationEmail("user@example.com", "Jane Doe");

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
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

        ArgumentCaptor<com.tinniestudio.api.shared.email.EmailRequest> captor = ArgumentCaptor
                .forClass(com.tinniestudio.api.shared.email.EmailRequest.class);
        verify(resendEmailService).sendEmail(captor.capture());

        com.tinniestudio.api.shared.email.EmailRequest req = captor.getValue();
        assertThat(req.to()).isEqualTo("user@example.com");
        assertThat(req.subject()).contains("Payment");
        assertThat(req.html()).contains("Jane Doe");
    }
}
