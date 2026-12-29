package com.tinniestudio.api.shared.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AppPropertiesTest {

    @Test
    void renewalPeriodDays_defaultsTo30() {
        AppProperties.Subscription sub = new AppProperties.Subscription();
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);
    }

    @Test
    void renewalPeriodDays_accepts3() {
        AppProperties.Subscription sub = new AppProperties.Subscription();
        sub.setRenewalPeriodDays(3);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(3);
    }

    @Test
    void renewalPeriodDays_accepts30() {
        AppProperties.Subscription sub = new AppProperties.Subscription();
        sub.setRenewalPeriodDays(30);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);
    }

    @Test
    void renewalPeriodDays_fallsBackTo30ForAnyOtherValue() {
        AppProperties.Subscription sub = new AppProperties.Subscription();

        sub.setRenewalPeriodDays(3);
        sub.setRenewalPeriodDays(365);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);

        sub.setRenewalPeriodDays(3);
        sub.setRenewalPeriodDays(0);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);

        sub.setRenewalPeriodDays(3);
        sub.setRenewalPeriodDays(-1);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);

        sub.setRenewalPeriodDays(3);
        sub.setRenewalPeriodDays(7);
        assertThat(sub.getRenewalPeriodDays()).isEqualTo(30);
    }
}
