package dev.coreplatform.testplan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** UC2 Reset Forgotten Password, UC3 Change Password, UC4 Register Applicant Account: TC7-TC12. */
class PasswordAndRegistrationTest extends TestPlanBase {
    private static final Map<String, Object> LIAM = Map.of("name", "Liam Brown", "email", "liam.brown@example.com",
        "password", "secret123", "confirm_password", "secret123", "privacy_accepted", true);

    @Test @DisplayName("TC7 forgot password sends a reset link with a neutral message")
    void tc07() throws Exception {
        String known = read(post(null, "/auth/forgot-password", Map.of("email", email("student")))).toString();
        String unknown = read(post(null, "/auth/forgot-password", Map.of("email", "nobody@coreplatform.dev"))).toString();
        assertEquals(known, unknown);
        assertNotNull(emailedToken(email("student")));
    }

    @Test @DisplayName("TC8 expired reset link is refused")
    void tc08() throws Exception {
        post(null, "/auth/forgot-password", Map.of("email", email("student")));
        db.update("UPDATE email_tokens SET expires_at=?", Timestamp.from(Instant.now().minusSeconds(1)));
        post(null, "/auth/email-link", Map.of("token", emailedToken(email("student")), "password", "changed123"))
            .andExpect(status().isBadRequest());
    }

    @Test @DisplayName("TC9 password change with matching passwords")
    void tc09() throws Exception {
        post(signIn("student"), "/auth/change-password",
            Map.of("current_password", "student123", "new_password", "newpass123", "confirm_password", "newpass123"))
            .andExpect(status().isNoContent());
        assertEquals(1, audits("Changed password", email("student")));
        login(email("student"), "newpass123").andExpect(status().isOk());
    }

    @Test @DisplayName("TC10 password change with different new passwords")
    void tc10() throws Exception {
        post(signIn("student"), "/auth/change-password",
            Map.of("current_password", "student123", "new_password", "newpass123", "confirm_password", "newpass124"))
            .andExpect(status().isUnprocessableEntity())
            .andExpect(jsonPath("$.detail").value("The new passwords do not match"));
    }

    @Test @DisplayName("TC11 applicant registers and confirms the email")
    void tc11() throws Exception {
        post(null, "/auth/register", LIAM)
            .andExpect(status().isCreated())
            .andExpect(jsonPath("$.role").value("Applicant"))
            .andExpect(jsonPath("$.status").value("Pending"));
        post(null, "/auth/email-link", Map.of("token", emailedToken("liam.brown@example.com")))
            .andExpect(jsonPath("$.user.status").value("Active"))
            .andExpect(jsonPath("$.access_token").isString());
    }

    @Test @DisplayName("TC12 registration with an existing email is rejected")
    void tc12() throws Exception {
        var duplicate = new java.util.HashMap<>(LIAM);
        duplicate.put("email", email("student"));
        post(null, "/auth/register", duplicate).andExpect(status().isConflict());
        assertEquals(1, count("SELECT COUNT(*) FROM users WHERE email=?", email("student")));
    }
}
