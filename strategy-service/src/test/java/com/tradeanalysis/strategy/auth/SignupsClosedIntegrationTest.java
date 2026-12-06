package com.tradeanalysis.strategy.auth;

import com.tradeanalysis.strategy.TestPan;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** SIGNUPS_OPEN=false (the old site): no new sign-ups, and the status call says where to sign up instead. */
@SpringBootTest(properties = {"auth.signups-open=false", "auth.auto-register-users=false", "auth.trust-user-header=false",
        "spring.datasource.url=jdbc:h2:mem:signups-closed-it;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1"})
@AutoConfigureMockMvc
@ActiveProfiles("it")
@DirtiesContext
class SignupsClosedIntegrationTest {

    @Autowired MockMvc mvc;

    @Test
    void statusSaysSignupsAreClosedAndWhereToGo() throws Exception {
        mvc.perform(get("/api/auth/status")).andExpect(status().isOk())
                .andExpect(jsonPath("$.signupsOpen").value(false))
                .andExpect(jsonPath("$.signupsClosedMessage").value("New sign-ups have moved to https://staging.sysgrowapp.com: please sign up there."));
    }

    @Test
    void aSignUpIsRefusedWithTheNewAddress() throws Exception {
        String body = "{\"username\":\"newbie\",\"password\":\"Pass1234\",\"email\":\"newbie@example.com\",\"phone\":null,"
                + TestPan.fields("newbie") + "\"acceptTerms\":true,\"plan\":\"FREE\"}";
        var res = mvc.perform(post("/api/auth/signup").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isForbidden()).andReturn().getResponse();
        String text = res.getErrorMessage() != null ? res.getErrorMessage() : res.getContentAsString();
        assertThat(text).contains("New sign-ups have moved to https://staging.sysgrowapp.com");
    }
}
