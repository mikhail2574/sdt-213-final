package dev.coreplatform.testplan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** UC5 View Dashboard, UC6 Manage Users, UC7 Send Password Reset, UC8 Synchronize with SIS: TC13-TC20. */
class UserManagementTest extends TestPlanBase {
    private static final String MIA = "mia.davis@coreplatform.dev";

    @Test @DisplayName("TC13 dashboard shows counters, recent activity and service health")
    void tc13() throws Exception {
        get(signIn("admin"), "/admin/dashboard")
            .andExpect(jsonPath("$.total_users").value(6))
            .andExpect(jsonPath("$.active_accounts").isNumber())
            .andExpect(jsonPath("$.administrators").value(1))
            .andExpect(jsonPath("$.pending_reviews").isNumber())
            .andExpect(jsonPath("$.recent_activity").isNotEmpty())
            .andExpect(jsonPath("$.services").isNotEmpty());
    }

    @Test @DisplayName("TC14 search and filters return only matching users")
    void tc14() throws Exception {
        get(signIn("admin"), "/users?q=Emma&role=Student&status=Active&department=Software Engineering")
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].name").value("Emma Johnson"));
    }

    @Test @DisplayName("TC15 new user gets an invitation email and an audit record")
    void tc15() throws Exception {
        post(signIn("admin"), "/users", Map.of("name", "Taylor Morgan", "email", "taylor@coreplatform.dev", "role", "Faculty"))
            .andExpect(status().isCreated());
        assertNotNull(emailedToken("taylor@coreplatform.dev"));
        assertEquals(1, audits("Created pending user", "taylor@coreplatform.dev"));
    }

    @Test @DisplayName("TC16 user with an existing email is not created")
    void tc16() throws Exception {
        post(signIn("admin"), "/users", Map.of("name", "Copy", "email", email("admin"), "role", "Faculty"))
            .andExpect(status().isConflict());
    }

    @Test @DisplayName("TC17 edited user details are saved and recorded")
    void tc17() throws Exception {
        patch(signIn("admin"), "/users/" + userId(email("faculty")), Map.of("department", "IT Services"))
            .andExpect(jsonPath("$.department").value("IT Services"));
        assertEquals(1, audits("Updated user", email("faculty")));
    }

    @Test @DisplayName("TC18 deactivated user cannot sign in until activated again")
    void tc18() throws Exception {
        addActiveUser("Mia Davis", MIA, "Student", null, "mia12345");
        String admin = signIn("admin"), path = "/users/" + userId(MIA);
        patch(admin, path, Map.of("status", "Inactive"));
        login(MIA, "mia12345").andExpect(status().isForbidden());
        patch(admin, path, Map.of("status", "Active"));
        login(MIA, "mia12345").andExpect(status().isOk());
        assertEquals(2, audits("Updated user", MIA));
    }

    @Test @DisplayName("TC19 operator sends a password reset but cannot change the role")
    void tc19() throws Exception {
        addActiveUser("Mia Davis", MIA, "Student", null, "mia12345");
        String operator = signIn("staff");
        post(operator, "/auth/forgot-password", Map.of("email", MIA)).andExpect(status().isOk());
        assertNotNull(emailedToken(MIA));
        patch(operator, "/users/" + userId(MIA), Map.of("role", "Faculty")).andExpect(status().isForbidden());
    }

    @Test @DisplayName("TC20 SIS creates a student and turns an enrolled applicant into a student")
    void tc20() throws Exception {
        moduleCall("test-sis-key", "/users", Map.of("name", "New Student", "email", "new@example.edu", "role", "Student"))
            .andExpect(jsonPath("$.role").value("Student"));
        assertNotNull(emailedToken("new@example.edu"));
        moduleCall("test-sis-key", "/users", Map.of("name", "Alex Morgan", "email", email("applicant"), "role", "Student"))
            .andExpect(jsonPath("$.role").value("Student"));
        login(email("applicant"), "applicant123").andExpect(status().isOk());
    }
}
