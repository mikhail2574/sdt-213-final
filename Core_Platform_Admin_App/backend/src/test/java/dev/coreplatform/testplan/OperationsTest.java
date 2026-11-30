package dev.coreplatform.testplan;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasItem;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.coreplatform.MonitoringService;
import java.sql.Timestamp;
import java.time.Instant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** UC16 Reports, UC17 Settings, UC18 System Status, UC19-UC20 Activity Log, UC21 API Gateway: TC29-TC34. */
class OperationsTest extends TestPlanBase {
    @Autowired MonitoringService monitoring;

    @Test @DisplayName("TC29 reports for administrator and faculty with CSV export")
    void tc29() throws Exception {
        String admin = signIn("admin");
        get(admin, "/reports?period=Fall 2026").andExpect(jsonPath("$.scope").value("platform"));
        get(signIn("faculty"), "/reports?period=Fall 2026").andExpect(jsonPath("$.scope").value("own_courses"));
        get(admin, "/reports?period=Fall 2026&format=csv").andExpect(content().string(containsString("module,metric,value")));
        assertEquals(1, audits("Exported report", "Fall 2026"));
    }

    @Test @DisplayName("TC30 session timeout and module switch are saved and applied")
    void tc30() throws Exception {
        String admin = signIn("admin"), student = signIn("student");
        ObjectNode changed = settings(admin);
        ((ObjectNode) changed.get("settings")).put("session_timeout", 20);
        for (var module : changed.withArray("modules"))
            if (module.get("code").asText().equals("admissions")) ((ObjectNode) module).put("enabled", false);
        put(admin, "/admin/settings", changed).andExpect(status().isOk());
        get(signIn("applicant"), "/me").andExpect(jsonPath("$.modules").isEmpty());
        get(admin, "/modules/admissions/health").andExpect(status().isServiceUnavailable());
        db.update("UPDATE auth_sessions SET last_activity_at=? WHERE user_id=?",
            Timestamp.from(Instant.now().minusSeconds(21 * 60)), userId(email("student")));
        get(student, "/me").andExpect(status().isUnauthorized());
    }

    @Test @DisplayName("TC31 password length below the minimum is rejected")
    void tc31() throws Exception {
        String admin = signIn("admin");
        ObjectNode changed = settings(admin);
        ((ObjectNode) changed.get("settings")).put("min_password_length", 4);
        put(admin, "/admin/settings", changed).andExpect(status().isUnprocessableEntity());
        assertEquals(8, count("SELECT min_password_length FROM platform_settings"));
    }

    @Test @DisplayName("TC32 stopped service is shown as Down and administrators are notified")
    void tc32() throws Exception {
        monitoring.checkAll(); // the module services are not running in the test environment
        get(signIn("admin"), "/admin/dashboard").andExpect(jsonPath("$.services[?(@.code=='lms')].state", hasItem("Down")));
        assertTrue(count("SELECT COUNT(*) FROM notifications WHERE user_id=? AND category='system'", userId(email("admin"))) > 0);
    }

    @Test @DisplayName("TC33 activity log records, filters, exports and cannot be edited")
    void tc33() throws Exception {
        String admin = signIn("admin");
        login(email("student"), "wrong");
        get(admin, "/admin/audit?result=Failed").andExpect(jsonPath("$[*].action", hasItem("Failed sign-in")));
        get(admin, "/admin/audit?q=Signed&format=csv").andExpect(content().string(containsString("Signed in")));
        int records = count("SELECT COUNT(*) FROM audit_entries");
        mvc.perform(MockMvcRequestBuilders.delete("/api/v1/admin/audit").header("Authorization", admin))
            .andExpect(status().is4xxClientError());
        assertEquals(records, count("SELECT COUNT(*) FROM audit_entries"));
    }

    @Test @DisplayName("TC34 gateway checks the token and the permission")
    void tc34() throws Exception {
        get(null, "/admin/users").andExpect(status().isUnauthorized());
        String expired = signIn("admin");
        db.update("UPDATE auth_sessions SET last_activity_at=?", Timestamp.from(Instant.now().minusSeconds(31 * 60)));
        get(expired, "/admin/users").andExpect(status().isUnauthorized());
        get(signIn("student"), "/admin/users").andExpect(status().isForbidden());
        get(signIn("admin"), "/admin/users").andExpect(status().isOk());
    }
}
