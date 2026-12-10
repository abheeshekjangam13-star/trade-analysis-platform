package com.tradeanalysis.strategy.portfolio;

import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A listed report says how many of the trades it counted had the option's real prices (the rest are estimates). */
@SpringBootTest(properties = "spring.datasource.url=jdbc:h2:mem:real-priced-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1")
@ActiveProfiles("it")
@DirtiesContext
class RealPricedCountIntegrationTest {

    @Autowired PortfolioService svc;
    @Autowired JdbcTemplate jdbc;

    private static PortfolioReport report(long id) {
        PortfolioReport r = BeanUtils.instantiateClass(PortfolioReport.class);
        ReflectionTestUtils.setField(r, "id", id);
        return r;
    }

    @Test
    void countsCountedTradesWithRealPrices() {
        jdbc.execute("SET REFERENTIAL_INTEGRITY FALSE");
        try {
            String ins = "INSERT INTO portfolio_trade (portfolio_report_id, trade_log_id, lots, estimated_pnl, skip_reason, entry_premium, exit_premium) VALUES (?,?,?,?,?,?,?)";
            jdbc.update(ins, 901L, 1L, 2, 100.0, null, 120.0, 150.0);   // real prices, counted
            jdbc.update(ins, 901L, 2L, 2, -50.0, null, null, null);      // estimate
            jdbc.update(ins, 901L, 3L, 0, 80.0, "CAPITAL", 90.0, 110.0); // left out: not counted
            jdbc.update(ins, 902L, 4L, 2, 10.0, null, null, null);
            PortfolioReport a = report(901L), b = report(902L), none = report(903L);
            svc.withRealPriced(List.of(a, b, none));
            assertThat(a.getRealPricedTrades()).isEqualTo(1);
            assertThat(b.getRealPricedTrades()).isZero();
            assertThat(none.getRealPricedTrades()).isNull();   // no stored trades
        } finally {
            jdbc.execute("DELETE FROM portfolio_trade WHERE portfolio_report_id IN (901, 902)");
            jdbc.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
    }
}
