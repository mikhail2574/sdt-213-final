package dev.coreplatform.testplan;

import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** UC9 Manage Own Profile, UC10 Search User Directory, UC11 Manage Roles and Permissions: TC21-TC24, TC35. */
class ProfileAndRolesTest extends TestPlanBase {

    @Test @DisplayName("TC21 user edits own contact details; official data stays read-only")
    void tc21() throws Exception {
        String student = signIn("student");
        patch(student, "/me", Map.of("preferred_name", "Emma", "phone", "+380 67 000 0000"))
            .andExpect(jsonPath("$.preferred_name").value("Emma"));
        patch(student, "/me", Map.of("name", "Someone Else")).andExpect(status().isUnprocessableEntity());
    }

    @Test @DisplayName("TC22 student directory lists only faculty and staff contact data")
    void tc22() throws Exception {
        String student = signIn("student");
        get(student, "/users?q=Reed")
            .andExpect(jsonPath("$.total").value(1))
            .andExpect(jsonPath("$.items[0].role").value("Faculty"))
            .andExpect(jsonPath("$.items[0].status").doesNotExist());
        get(student, "/users?role=Student").andExpect(jsonPath("$.total").value(0));
    }

    @Test @DisplayName("TC23 changed console access applies at the next sign-in")
    void tc23() throws Exception {
        String noah = "noah.williams@coreplatform.dev";
        addActiveUser("Noah Williams", noah, "Staff", "Operator", "noah12345");
        String oldSession = signIn(noah, "noah12345");
        patch(signIn("admin"), "/users/" + userId(noah), Map.of("console_access", "Viewer")).andExpect(status().isOk());
        assertEquals(1, audits("Updated user", noah));
        get(oldSession, "/me").andExpect(status().isUnauthorized());
        get(signIn(noah, "noah12345"), "/me").andExpect(jsonPath("$.permissions", not(hasItem("users.edit"))));
    }

    @Test @DisplayName("TC24 operator and viewer cannot change a role")
    void tc24() throws Exception {
        String path = "/users/" + userId(email("student"));
        patch(signIn("staff"), path, Map.of("role", "Faculty")).andExpect(status().isForbidden());
        patch(signIn("viewer"), path, Map.of("role", "Faculty")).andExpect(status().isForbidden());
    }

    @Test @DisplayName("TC35 administrator removes a permission from a role")
    void tc35() throws Exception {
        String admin = signIn("admin"), operator = signIn("staff");
        var changed = settings(admin);
        for (var role : changed.withArray("roles"))
            if (role.get("code").asText().equals("Operator")) {
                var permissions = (ArrayNode) role.get("permissions");
                for (int i = permissions.size() - 1; i >= 0; i--)
                    if (permissions.get(i).asText().equals("users.edit")) permissions.remove(i);
            }
        put(admin, "/admin/settings", changed).andExpect(status().isOk());
        assertEquals(1, audits("Updated settings and permissions", "Platform"));
        patch(operator, "/users/" + userId(email("student")), Map.of("department", "X")).andExpect(status().isForbidden());
        put(operator, "/admin/settings", changed).andExpect(status().isForbidden());
    }
}
