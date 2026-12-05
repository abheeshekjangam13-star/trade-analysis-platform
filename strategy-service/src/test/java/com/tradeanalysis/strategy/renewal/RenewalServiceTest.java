package com.tradeanalysis.strategy.renewal;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

class RenewalServiceTest {

    @Test
    void stepIsTheSmallestReminderAtOrAboveTheDaysLeft() {
        assertThat(RenewalService.step(45, RenewalService.MANUAL_STEPS)).isNull();
        assertThat(RenewalService.step(30, RenewalService.MANUAL_STEPS)).isEqualTo(30);
        assertThat(RenewalService.step(29, RenewalService.MANUAL_STEPS)).isEqualTo(30);   // a missed day still alerts
        assertThat(RenewalService.step(7, RenewalService.MANUAL_STEPS)).isEqualTo(7);
        assertThat(RenewalService.step(2, RenewalService.MANUAL_STEPS)).isEqualTo(7);
        assertThat(RenewalService.step(1, RenewalService.MANUAL_STEPS)).isEqualTo(1);
        assertThat(RenewalService.step(0, RenewalService.MANUAL_STEPS)).isEqualTo(0);
        assertThat(RenewalService.step(-3, RenewalService.MANUAL_STEPS)).isEqualTo(0);
        assertThat(RenewalService.step(20, RenewalService.AUTO_STEPS)).isNull();          // automatic renewals: only from 7 days
    }

    @Test
    void readsTheExpirationEventOfAnRdapRecord() throws Exception {
        var rdap = new ObjectMapper().readTree("{\"events\":[{\"eventAction\":\"registration\",\"eventDate\":\"2024-03-01T10:00:00Z\"},"
                + "{\"eventAction\":\"expiration\",\"eventDate\":\"2027-03-01T20:00:00Z\"}]}");
        assertThat(RenewalLookups.expiration(rdap)).isEqualTo(LocalDate.of(2027, 3, 2));   // 20:00 UTC is the next day in IST
        assertThat(RenewalLookups.expiration(new ObjectMapper().readTree("{\"events\":[]}"))).isNull();
    }
}
