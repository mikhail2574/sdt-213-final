package dev.coreplatform.testplan;

import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** UC1 Sign In and Sign Out: TC1-TC6. */
class SignInTest extends TestPlanBase {

    @Test @DisplayName("TC1 administrator signs in to the console")
    void tc01() throws Exception {
        String admin = signIn("admin");
        get(admin, "/me").andExpect(jsonPath("$.permissions", hasItems("dashboard.view", "users.view", "settings.manage", "audit.view")));
        assertEquals(1, audits("Signed in", email("admin")));
    }

    @Test @DisplayName("TC2 student sees portal modules only and opens LMS without signing in again")
    void tc02() throws Exception {
        String student = signIn("student");
        get(student, "/me")
            .andExpect(jsonPath("$.modules[*].code", hasItems("lms", "sis", "scheduling")))
            .andExpect(jsonPath("$.permissions", not(hasItem("dashboard.view"))));
        get(student, "/admin/dashboard").andExpect(status().isForbidden());
        post(student, "/auth/module-ticket", Map.of("code", "lms")).andExpect(status().isOk());
    }

    @Test @DisplayName("TC3 wrong password shows an error and is recorded")
    void tc03() throws Exception {
        login(email("admin"), "wrong")
            .andExpect(status().isUnauthorized())
            .andExpect(jsonPath("$.detail").value("Invalid email or password"));
        assertEquals(1, audits("Failed sign-in", email("admin")));
        // Phase II also expects "attempts left"; the API does not return it (see Testing Report, TC3).
    }

    @Test @DisplayName("TC4 five wrong passwords lock the account for 15 minutes")
    void tc04() throws Exception {
        for (int i = 0; i < 5; i++) login(email("student"), "wrong");
        login(email("student"), "student123")
            .andExpect(status().isLocked())
            .andExpect(jsonPath("$.detail").value("Account is locked for up to 15 minutes"));
    }

    @Test @DisplayName("TC5 deactivated account cannot sign in")
    void tc05() throws Exception {
        db.update("UPDATE users SET status='Inactive' WHERE email=?", email("faculty"));
        login(email("faculty"), "faculty123").andExpect(status().isForbidden());
        assertEquals(0, count("SELECT COUNT(*) FROM auth_sessions"));
    }

    @Test @DisplayName("TC6 sign out ends the session")
    void tc06() throws Exception {
        String student = signIn("student");
        post(student, "/auth/logout", null).andExpect(status().isNoContent());
        get(student, "/me").andExpect(status().isUnauthorized());
    }
}
