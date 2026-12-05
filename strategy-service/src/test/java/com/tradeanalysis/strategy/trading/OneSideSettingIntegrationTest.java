package com.tradeanalysis.strategy.trading;

import com.tradeanalysis.strategy.auth.TokenService;
import com.tradeanalysis.strategy.user.AppUserRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** One side at a time is each user's own setting, off until they turn it on. */
@SpringBootTest(properties = {"auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.datasource.url=jdbc:h2:mem:one-side-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@DirtiesContext
class OneSideSettingIntegrationTest {

    @Autowired MockMvc mvc;
    @Autowired TokenService tokens;
    @Autowired AppUserRepository users;
    @Autowired JdbcTemplate jdbc;

    private String call(MockHttpServletRequestBuilder req, String asUser, int expected) throws Exception {
        if (asUser != null)
            req.header("Authorization", "Bearer " + tokens.issue(users.findByUsernameIgnoreCase(asUser).orElseThrow()).token());
        return mvc.perform(req.contentType(MediaType.APPLICATION_JSON)).andExpect(status().is(expected)).andReturn().getResponse().getContentAsString();
    }

    private boolean stored(String username) {
        return jdbc.queryForObject("SELECT one_side_at_a_time FROM app_user WHERE username = ?", Boolean.class, username);
    }

    @Test
    void offByDefaultAndEachUserSetsTheirOwn() throws Exception {
        call(post("/api/auth/setup").content("{\"username\":\"admin\",\"password\":\"Secret123\"}"), null, 200);
        for (String u : new String[]{"ravi", "sita"})
            call(post("/api/users").content("{\"username\":\"" + u + "\",\"password\":\"Pass1234\"}"), "admin", 201);

        assertThat(call(get("/api/trading/one-side"), "ravi", 200)).contains("\"on\":false");
        assertThat(call(put("/api/trading/one-side").content("{\"on\":true}"), "ravi", 200)).contains("\"on\":true");
        assertThat(stored("ravi")).isTrue();
        assertThat(stored("sita")).isFalse();
        assertThat(call(get("/api/trading/status"), "ravi", 200)).contains("\"oneSideAtATime\":true");
        call(put("/api/trading/one-side").content("{}"), "ravi", 400);
        assertThat(stored("ravi")).isTrue();
        assertThat(call(put("/api/trading/one-side").content("{\"on\":false}"), "ravi", 200)).contains("\"on\":false");
        assertThat(stored("ravi")).isFalse();
    }
}
