package com.tinniestudio.api.shared.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;

@Configuration
@ConfigurationProperties(prefix = "app")
@Getter
@Setter
public class AppProperties {

    private String baseUrl;
    private String frontendUrl;

    private Jwt jwt = new Jwt();
    private AdminJwt adminJwt = new AdminJwt();
    private Cookie cookie = new Cookie();
    private EmailVerification emailVerification = new EmailVerification();
    private AdminPasswordReset adminPasswordReset = new AdminPasswordReset();
    private PasswordReset passwordReset = new PasswordReset();
    private Cors cors = new Cors();
    private Resend resend = new Resend();
    private Support support = new Support();
    private String adminBootstrapToken;
    private int freeTierContentLimit = 2;
    private Cdn cdn = new Cdn();
    private Metrics metrics = new Metrics();
    private Subscription subscription = new Subscription();

    /**
     * Static Basic-auth credentials for the Prometheus scraper hitting
     * /actuator/prometheus.
     * Deliberately separate from the Admin/User JWT system a scraper is a
     * long-lived service
     * identity, not a human session, so it can't rely on short-lived JWTs. Left
     * blank by default
     * (no local-dev friction); if either value is blank,
     * ScrapeAuthenticationProvider rejects the
     * request rather than silently accepting an empty credential.
     */
    @Getter
    @Setter
    public static class Metrics {
        private String scrapeUsername;
        private String scrapePassword;
    }

    @Getter
    @Setter
    public static class Cors {
        private List<String> allowedOrigins = new ArrayList<>();
        private List<String> allowedOriginPatterns = new ArrayList<>();
        private List<String> allowedMethods = List.of("GET", "POST", "PUT", "PATCH", "DELETE", "OPTIONS");
        private List<String> allowedHeaders = List.of("*");
        private boolean allowCredentials = true;
        private long maxAge = 3600;
    }

    @Getter
    @Setter
    public static class Jwt {
        private TokenConfig accessToken = new TokenConfig();
        private TokenConfig refreshToken = new TokenConfig();
        private String issuer = "tinniestudio";

        @Getter
        @Setter
        public static class TokenConfig {
            private String secret;
            private long expirationMs;
        }
    }

    @Getter
    @Setter
    public static class AdminJwt {
        private TokenConfig accessToken = new TokenConfig();
        private TokenConfig refreshToken = new TokenConfig();

        @Getter
        @Setter
        public static class TokenConfig {
            private String secret;
            private long expirationMs;
        }
    }

    @Getter
    @Setter
    public static class AdminPasswordReset {
        private int tokenExpiryMinutes = 15;
    }

    @Getter
    @Setter
    public static class Cookie {
        private boolean secure = true;
        private String sameSite = "Lax";
        private String domain;
    }

    @Getter
    @Setter
    public static class EmailVerification {
        private int tokenExpiryHours = 24;
    }

    @Getter
    @Setter
    public static class PasswordReset {
        private int tokenExpiryHours = 1;
    }

    @Getter
    @Setter
    public static class Resend {
        private String apiKey;
        private String baseUrl;
        private String fromEmail;
    }

    @Getter
    @Setter
    public static class Support {
        private String alertRecipientEmail;
    }

    @Getter
    @Setter
    public static class Cdn {
        private String baseUrl = "http://localhost:3000";
        // When false (the default correct for local/dev, which has no real CloudFront
        // to
        // validate a signed cookie against), video manifest/segment URLs are plain CDN
        // links,
        // identical to images. Only ever true in production.
        private boolean signingEnabled = false;
        private String cloudfrontKeyPairId;
        // PEM-encoded PKCS#8 private key, injected via secret/env never committed. See
        // CloudFrontSigningService for the PEM parsing and the one-time AWS setup this
        // depends on.
        private String cloudfrontPrivateKey;
        private long signedCookieTtlSeconds = 21_600L; // 6h
        // Empty means a host-only cookie (fine for same-host local testing). Production
        // sets this
        // to ".tinniestudio.com" so the cookie set by the API's own domain is also sent
        // on requests
        // to cdn.tinniestudio.com.
        private String cookieDomain = "";
    }

    /**
     * Configurable via app.subscription.renewal-period-days (env:
     * SUBSCRIPTION_RENEWAL_PERIOD_DAYS)
     * so the period can be shortened for manual payment-flow testing without
     * editing source
     * a previous manual test hardcoded 3 days directly in SubscriptionServiceImpl
     * and was never
     * reverted, silently shipping a 3-day renewal period to staging for over a
     * month.
     *
     * Restricted to an allow-list ({@link #ALLOWED_RENEWAL_PERIOD_DAYS}) rather
     * than accepting
     * any int: this value controls how long a paid period lasts and when the next
     * charge fires,
     * so an arbitrary env var would let anyone with deploy/env access grant
     * themselves free
     * extended access (e.g. a huge value) or force rapid re-billing (e.g.
     * 0/negative) an
     * unintended payment-manipulation backdoor. Any value outside the allow-list
     * silently falls
     * back to the 30-day default instead of being applied.
     */
    @Getter
    public static class Subscription {
        private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(Subscription.class);
        private static final int DEFAULT_RENEWAL_PERIOD_DAYS = 30;
        private static final java.util.Set<Integer> ALLOWED_RENEWAL_PERIOD_DAYS = java.util.Set.of(3,
                DEFAULT_RENEWAL_PERIOD_DAYS);

        private int renewalPeriodDays = DEFAULT_RENEWAL_PERIOD_DAYS;

        public void setRenewalPeriodDays(int renewalPeriodDays) {
            if (!ALLOWED_RENEWAL_PERIOD_DAYS.contains(renewalPeriodDays)) {
                log.warn("Invalid app.subscription.renewal-period-days={} (allowed: {})  "
                        + "falling back to {}",
                        renewalPeriodDays, ALLOWED_RENEWAL_PERIOD_DAYS, DEFAULT_RENEWAL_PERIOD_DAYS);
                this.renewalPeriodDays = DEFAULT_RENEWAL_PERIOD_DAYS;
                return;
            }
            this.renewalPeriodDays = renewalPeriodDays;
        }
    }
}
