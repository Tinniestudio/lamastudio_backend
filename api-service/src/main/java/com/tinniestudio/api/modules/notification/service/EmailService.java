package com.tinniestudio.api.modules.notification.service;

import com.tinniestudio.api.shared.Template.EmailTemplates;
import com.tinniestudio.api.shared.config.AppProperties;
import com.tinniestudio.api.shared.email.EmailRequest;
import com.tinniestudio.api.shared.email.ResendEmailService;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.util.HtmlUtils;

@Slf4j
@Service
@RequiredArgsConstructor
public class EmailService {

    private final ResendEmailService resendEmailService;
    private final AppProperties appProperties;

    @Async
    public void sendVerificationEmail(String to, String name, String token) {
        String verifyUrl = appProperties.getFrontendUrl() + "/verify-email?token=" + token;
        String logoUrl = appProperties.getFrontendUrl() + "/m_logo_y.png";

        String html = EmailTemplates.verificationTemplate(resolveName(name), verifyUrl, logoUrl);

        resendEmailService.sendEmail(
                new EmailRequest(to, "Verify your LamaStudio email address", html));
    }

    @Async
    public void sendPasswordResetEmail(String to, String name, String token) {
        String resetUrl = appProperties.getFrontendUrl() + "/reset-password?token=" + token;
        String logoUrl = appProperties.getFrontendUrl() + "/m_logo_y.png";

        String html = EmailTemplates.passwordResetTemplate(resolveName(name), resetUrl, logoUrl);

        resendEmailService.sendEmail(
                new EmailRequest(to, "Reset your LamaStudio password", html));
    }

    @Async
    public void sendAdminPasswordResetEmail(String to, String token) {
        String resetUrl = appProperties.getFrontendUrl() + "/admin/reset-password?token=" + token;
        String html = "<p>Admin password reset requested. Use this link (expires in 15 minutes): "
                + "<a href=\"" + resetUrl + "\">" + resetUrl + "</a></p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Admin password reset request", html));
    }

    @Async
    public void sendAdminPasswordResetAlert(String superAdminEmail, String requestingAdminEmail) {
        String html = "<p>A password reset was requested for admin account: <strong>"
                + requestingAdminEmail + "</strong>. If this was not expected, take action immediately.</p>";
        resendEmailService.sendEmail(
                new EmailRequest(superAdminEmail, "Security alert: Admin password reset requested", html));
    }

    @Async
    public void sendPasswordChangedEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your password was successfully changed. If you did not make this change, please contact support immediately.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your password has been changed", html));
    }

    @Async
    public void sendSubscriptionActivatedEmail(String to, String name, String planName) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your <strong>" + planName + "</strong> subscription is now active. Enjoy!</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Subscription activated  " + planName, html));
    }

    @Async
    public void sendPaymentFailedEmail(String to, String name, String planName, String reason) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your payment for the <strong>" + planName + "</strong> plan could not be processed.</p>"
                + (reason != null ? "<p>Reason: " + reason + "</p>" : "")
                + "<p>Please update your payment method and try again.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Payment failed  " + planName, html));
    }

    @Async
    public void sendSubscriptionCancelledEmail(String to, String name, String endDate) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your subscription has been cancelled. You retain full access until <strong>" + endDate
                + "</strong>.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Subscription cancelled", html));
    }

    @Async
    public void sendSubscriptionExpiredEmail(String to, String name) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your subscription has expired. Upgrade to continue enjoying premium content.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your subscription has expired", html));
    }

    @Async
    public void sendSubscriptionExpiringEmail(String to, String name, String endDate, String planName) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your <strong>" + planName + "</strong> subscription expires on <strong>" + endDate
                + "</strong>.</p>"
                + "<p>Renew now to keep uninterrupted access.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your subscription expires soon", html));
    }

    @Async
    public void sendNewTicketAlert(String ticketNumber, String subject, String submitterEmail) {
        String recipient = appProperties.getSupport().getAlertRecipientEmail();
        if (!StringUtils.hasText(recipient)) {
            log.warn("No support alert recipient configured (app.support.alert-recipient-email)  " +
                    "skipping new ticket alert for {}", ticketNumber);
            return;
        }
        // subject is free-text typed by any user, and this email lands in an internal
        // support
        // inbox unlike every other interpolated value in this file (which is either
        // the
        // recipient's own data or server-controlled), this is genuine cross-user input
        // reaching
        // a trusted recipient, so it must be HTML-escaped before interpolation.
        String html = "<p>A new support ticket was submitted.</p>"
                + "<p><strong>Ticket:</strong> " + HtmlUtils.htmlEscape(ticketNumber) + "</p>"
                + "<p><strong>Subject:</strong> " + HtmlUtils.htmlEscape(subject) + "</p>"
                + "<p><strong>From:</strong> " + HtmlUtils.htmlEscape(submitterEmail) + "</p>";
        resendEmailService.sendEmail(new EmailRequest(recipient, "New support ticket: " + ticketNumber, html));
    }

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
                + "<p>Your plan switch to <strong>" + newPlanName
                + "</strong> is scheduled and will take effect at your next renewal.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Plan switch scheduled  " + newPlanName, html));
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
                + "<p>Auto-renewal has been turned off for your TinnieStudio subscription. You'll keep full access until <strong>"
                + endDate + "</strong>.</p>";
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

    @Async
    public void sendNoCardOnFileEmail(String to, String name, String planName) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>We tried to renew your <strong>" + planName
                + "</strong> plan, but you don't have a payment method on file.</p>"
                + "<p>Add a card to keep your access active.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Add a payment method to continue your plan", html));
    }

    @Async
    public void sendUpcomingChargeEmail(String to, String name, String planName, String chargeDate) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your <strong>" + planName + "</strong> plan will renew automatically on <strong>" + chargeDate
                + "</strong> and your saved card will be charged.</p>"
                + "<p>No action needed if that's expected -- just letting you know ahead of time.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your card will be charged soon", html));
    }

    @Async
    public void sendRenewalDueTodayEmail(String to, String name, String planName) {
        String html = "<p>Hi " + resolveName(name) + ",</p>"
                + "<p>Your <strong>" + planName
                + "</strong> plan expires <strong>today</strong>. Make a payment now to keep your access.</p>";
        resendEmailService.sendEmail(new EmailRequest(to, "Your plan expires today -- pay now to keep access", html));
    }

    private String resolveName(String name) {
        return StringUtils.hasText(name) ? name.strip() : "User";
    }

}
