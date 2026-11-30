package dev.coreplatform.testplan;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.coreplatform.DemoDataLoader;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/**
 * Shared setup for the Phase II test cases (report Section 8.6, results in Section 10).
 * Every test starts from the six demo accounts and runs against the REST API.
 */
@SpringBootTest(properties = {
    "spring.datasource.url=${TEST_DATABASE_URL:jdbc:h2:mem:testplan;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE}",
    "spring.datasource.username=${TEST_DATABASE_USER:sa}",
    "spring.datasource.password=${TEST_DATABASE_PASSWORD:}",
    "app.seed-demo=1", "app.audit-async=false", "app.monitor-initial-ms=3600000",
    "app.modules.sis.key=test-sis-key", "app.modules.lms.key=test-lms-key",
    "app.modules.lms.web-url=http://127.0.0.1:5174/module"})
@AutoConfigureMockMvc
abstract class TestPlanBase {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired private DemoDataLoader demo;
    @Autowired private BCryptPasswordEncoder passwords;

    /** Role permissions as seeded by the migrations; restored before every test. */
    private static java.util.List<Object[]> seededPermissions;

    @BeforeEach
    void resetDatabase() {
        if (seededPermissions == null)
            seededPermissions = db.query("SELECT role_code, permission FROM role_permissions",
                (row, i) -> new Object[] {row.getString(1), row.getString(2)});
        db.update("DELETE FROM role_permissions");
        db.batchUpdate("INSERT INTO role_permissions(role_code, permission) VALUES(?, ?)", seededPermissions);
        for (String table : new String[] {"group_threads", "contact_groups", "audit_queue", "users", "email_outbox", "announcements", "service_status"})
            db.update("DELETE FROM " + table);
        db.update("TRUNCATE TABLE audit_entries");
        db.update("UPDATE connected_modules SET enabled=TRUE");
        db.update("UPDATE platform_settings SET min_password_length=8, session_timeout=30, lockout_attempts=5");
        demo.run();
    }

    // Requests: paths are relative to /api/v1, token may be null.

    ResultActions get(String token, String path) throws Exception {
        return perform(MockMvcRequestBuilders.get("/api/v1" + path), token, null);
    }
    ResultActions post(String token, String path, Object body) throws Exception {
        return perform(MockMvcRequestBuilders.post("/api/v1" + path), token, body);
    }
    ResultActions patch(String token, String path, Object body) throws Exception {
        return perform(MockMvcRequestBuilders.patch("/api/v1" + path), token, body);
    }
    ResultActions put(String token, String path, Object body) throws Exception {
        return perform(MockMvcRequestBuilders.put("/api/v1" + path), token, body);
    }
    ResultActions moduleCall(String key, String path, Object body) throws Exception {
        return mvc.perform(MockMvcRequestBuilders.post("/api/v1" + path).header("X-Module-Key", key)
            .contentType("application/json").content(json.writeValueAsString(body)));
    }

    private ResultActions perform(MockHttpServletRequestBuilder request, String token, Object body) throws Exception {
        if (token != null) request.header("Authorization", token);
        if (body != null) request.contentType("application/json").content(json.writeValueAsString(body));
        return mvc.perform(request);
    }

    // Accounts

    ResultActions login(String email, String password) throws Exception {
        return post(null, "/auth/login", Map.of("email", email, "password", password));
    }
    /** Signs in a demo account, e.g. "admin" -> admin@coreplatform.dev / admin123. */
    String signIn(String account) throws Exception {
        return signIn(email(account), account + "123");
    }
    String signIn(String email, String password) throws Exception {
        return "Bearer " + read(login(email, password)).get("access_token").asText();
    }
    static String email(String account) { return account + "@coreplatform.dev"; }
    long userId(String email) { return db.queryForObject("SELECT id FROM users WHERE email=?", Long.class, email); }
    void addActiveUser(String name, String email, String role, String consoleAccess, String password) {
        db.update("INSERT INTO users(name,email,role,console_access,department,password_hash,status) VALUES(?,?,?,?,'IT Help Desk',?,'Active')",
            name, email, role, consoleAccess, passwords.encode(password));
    }

    /** Current settings snapshot; it can be edited and sent back with PUT /admin/settings. */
    com.fasterxml.jackson.databind.node.ObjectNode settings(String admin) throws Exception {
        return (com.fasterxml.jackson.databind.node.ObjectNode) read(get(admin, "/admin/settings"));
    }

    // Data checks

    JsonNode read(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString());
    }
    int count(String sql, Object... args) { return db.queryForObject(sql, Integer.class, args); }
    int audits(String action, String target) {
        return count("SELECT COUNT(*) FROM audit_entries WHERE action=? AND target=?", action, target);
    }
    /** Token from the last link emailed to this address (invitation, confirmation or reset). */
    String emailedToken(String email) {
        String body = db.queryForObject("SELECT body FROM email_outbox WHERE recipient=? ORDER BY id DESC LIMIT 1", String.class, email);
        var match = Pattern.compile("[?]token=([A-Za-z0-9_-]+)").matcher(body);
        return match.find() ? match.group(1) : null;
    }
}
