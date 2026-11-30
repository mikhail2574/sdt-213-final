package dev.coreplatform.testplan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;

/** UC12 Deliver Module Notification, UC13 View Notifications, UC14 Send Announcement, UC15 Send Direct Message: TC25-TC28. */
class CommunicationTest extends TestPlanBase {

    private Map<String, Object> gradeFor(String account) {
        return Map.of("title", "New grade posted", "text", "SDT 213: 92/100", "category", "grades",
            "user_ids", List.of(userId(email(account))), "channel", "both");
    }

    @Test @DisplayName("TC25 module notification with a valid and an invalid module key")
    void tc25() throws Exception {
        moduleCall("test-lms-key", "/notifications", gradeFor("student")).andExpect(status().isCreated());
        get(signIn("student"), "/notifications").andExpect(jsonPath("$.items[0].title").value("New grade posted"));
        moduleCall("invalid-key", "/notifications", gradeFor("student")).andExpect(status().isUnauthorized());
        assertEquals(1, count("SELECT COUNT(*) FROM notifications"));
    }

    @Test @DisplayName("TC26 opening one and marking all as read; email preference is saved")
    void tc26() throws Exception {
        moduleCall("test-lms-key", "/notifications", gradeFor("student"));
        moduleCall("test-lms-key", "/notifications", gradeFor("student"));
        String student = signIn("student");
        long first = read(get(student, "/notifications")).at("/items/0/id").asLong();
        post(student, "/notifications/read", Map.of("ids", List.of(first)));
        get(student, "/notifications").andExpect(jsonPath("$.unread_count").value(1));
        post(student, "/notifications/read", Map.of("ids", List.of()));
        get(student, "/notifications").andExpect(jsonPath("$.unread_count").value(0));
        patch(student, "/me", Map.of("email_preferences", Map.of("messages", false)))
            .andExpect(jsonPath("$.email_preferences[0].email_enabled").value(false));
    }

    @Test @DisplayName("TC27 administrator announcement reaches students only")
    void tc27() throws Exception {
        String admin = signIn("admin");
        post(admin, "/notifications", Map.of("title", "Add-drop deadline", "text", "Ends on Oct 24.",
            "audience", "ROLE:Student", "channel", "both")).andExpect(status().isCreated());
        get(admin, "/announcements").andExpect(jsonPath("$[0].title").value("Add-drop deadline"));
        get(signIn("student"), "/notifications").andExpect(jsonPath("$.items[0].title").value("Add-drop deadline"));
        get(signIn("faculty"), "/notifications").andExpect(jsonPath("$.items").isEmpty());
    }

    @Test @DisplayName("TC28 faculty messages a course group, student replies, students cannot write to students")
    void tc28() throws Exception {
        var course = Map.of("title", "SDT 213", "group_type", "COURSE",
            "owner_id", userId(email("faculty")), "member_ids", List.of(userId(email("student"))));
        mvc.perform(MockMvcRequestBuilders.put("/api/v1/integrations/groups/SDT213").header("X-Module-Key", "test-lms-key")
            .contentType("application/json").content(json.writeValueAsString(course))).andExpect(status().isOk());
        post(signIn("faculty"), "/messages", Map.of("group_code", "SDT213", "text", "Presentation is next Thursday."))
            .andExpect(status().isCreated());
        String student = signIn("student");
        get(student, "/notifications").andExpect(jsonPath("$.items[0].category").value("messages"));
        post(student, "/messages", Map.of("recipient_id", userId(email("faculty")), "text", "Thank you!"))
            .andExpect(status().isCreated());
        addActiveUser("Mia Davis", "mia.davis@coreplatform.dev", "Student", null, "mia12345");
        post(student, "/messages", Map.of("recipient_id", userId("mia.davis@coreplatform.dev"), "text", "Hi"))
            .andExpect(status().isForbidden());
    }
}
