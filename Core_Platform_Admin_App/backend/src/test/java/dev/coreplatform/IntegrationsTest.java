package dev.coreplatform;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Academic Scheduling and Canvas LMS integration, against local fake Scheduling and Canvas servers that speak the
 * documented contracts (Scheduling: /api/terms, /api/calendar, /reports; Canvas REST API v1 with Link pagination).
 */
@SpringBootTest(properties={"app.audit-async=false","spring.datasource.url=${TEST_DATABASE_URL:jdbc:h2:mem:integrations;MODE=MySQL;DB_CLOSE_DELAY=-1;DATABASE_TO_LOWER=TRUE}",
    "spring.datasource.username=${TEST_DATABASE_USER:sa}","spring.datasource.password=${TEST_DATABASE_PASSWORD:}","app.seed-demo=1",
    "app.modules.scheduling.key=test-scheduling-key","app.modules.lms.key=test-lms-key","app.monitor-initial-ms=3600000","app.mail-initial-ms=3600000",
    "app.canvas.token=test-canvas-token","app.canvas.time-zone=UTC","app.canvas.initial-ms=3600000"})
@AutoConfigureMockMvc
class IntegrationsTest {
    static final HttpServer CANVAS, SCHEDULING;
    static final List<String> CANVAS_WRITES=new CopyOnWriteArrayList<>();
    static final Map<Long,JsonNode> CANVAS_EVENTS=Collections.synchronizedMap(new TreeMap<>());
    static final AtomicLong NEXT_EVENT=new AtomicLong(9000);
    static volatile String schedulingEvents="[]";
    static final String COURSES="[{\"id\":101,\"name\":\"Software Design\",\"course_code\":\"SDT 213\"},{\"id\":102,\"name\":\"Calculus\",\"course_code\":\"MATH 210\"}]";
    static volatile String canvasCourses=COURSES;
    static volatile String profileEmail="integration@example.edu";
    static final ObjectMapper JSON=new ObjectMapper();
    static {
        try {
            CANVAS=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); CANVAS.createContext("/",IntegrationsTest::canvas); CANVAS.start();
            SCHEDULING=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0); SCHEDULING.createContext("/",IntegrationsTest::scheduling); SCHEDULING.start();
        } catch(IOException e) { throw new IllegalStateException(e); }
    }
    @DynamicPropertySource static void urls(DynamicPropertyRegistry registry) {
        registry.add("app.canvas.base-url",()->"http://127.0.0.1:"+CANVAS.getAddress().getPort());
        registry.add("app.modules.scheduling.url",()->"http://127.0.0.1:"+SCHEDULING.getAddress().getPort());
    }
    @AfterAll static void stop() { CANVAS.stop(0); SCHEDULING.stop(0); }

    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate db;
    @Autowired DemoDataLoader demo;
    @org.springframework.test.context.bean.override.mockito.MockitoBean org.springframework.mail.javamail.JavaMailSender mail;

    @BeforeEach void reset() {
        for(String table:List.of("canvas_calendar_events","canvas_announcements","canvas_assignments","canvas_courses","canvas_sync_runs","group_threads","contact_groups","audit_queue","notifications","email_outbox","users"))
            db.update("DELETE FROM "+table);
        db.update("UPDATE connected_modules SET enabled=TRUE");
        demo.run();
        CANVAS_WRITES.clear(); CANVAS_EVENTS.clear(); schedulingEvents="[]"; canvasCourses=COURSES; profileEmail="integration@example.edu";
    }
    String login(String account) throws Exception {
        var result=mvc.perform(post("/api/v1/auth/login").contentType("application/json").content(json.writeValueAsString(Map.of("email",account+"@coreplatform.dev","password",account+"123"))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return "Bearer "+json.readTree(result).get("access_token").asText();
    }
    long id(String account) { return db.queryForObject("SELECT id FROM users WHERE email=?",Long.class,account+"@coreplatform.dev"); }

    // ------------------------------------------------------------ Academic Scheduling contract

    @Test void staffDirectoryUsesSchedulingRolesAndKey() throws Exception {
        mvc.perform(get("/api/v1/integrations/staff")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/integrations/staff").header("X-Module-Key","test-lms-key")).andExpect(status().isForbidden());
        var staff=json.readTree(mvc.perform(get("/api/v1/integrations/staff").header("X-Module-Key","test-scheduling-key")).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString());
        Map<String,JsonNode> byEmail=new HashMap<>(); staff.forEach(s->byEmail.put(s.get("email").asText(),s));
        assertEquals(Set.of("admin@coreplatform.dev","faculty@coreplatform.dev","staff@coreplatform.dev"),byEmail.keySet());
        var faculty=byEmail.get("faculty@coreplatform.dev");
        assertEquals(String.valueOf(id("faculty")),faculty.get("id").asText());
        assertEquals("INSTRUCTOR",faculty.get("role").asText());
        assertEquals("Computer Science",faculty.get("department").asText());
        assertEquals(0,faculty.get("departments").size());
        var operator=byEmail.get("staff@coreplatform.dev");
        assertEquals("SCHEDULER",operator.get("role").asText());
        assertEquals("IT Help Desk",operator.get("departments").get(0).asText());
        assertEquals("Operator",operator.get("core_role").asText());
    }

    @Test void introspectionReportsEffectiveRoleDepartmentAndSchedulerPermission() throws Exception {
        String staff=login("staff");
        mvc.perform(post("/api/v1/auth/introspect").header("X-Module-Key","test-scheduling-key").contentType("application/json")
                .content(json.writeValueAsString(Map.of("token",staff.substring(7)))))
            .andExpect(jsonPath("$.active").value(true)).andExpect(jsonPath("$.module").value("scheduling"))
            .andExpect(jsonPath("$.role").value("Operator")).andExpect(jsonPath("$.department").value("IT Help Desk"))
            .andExpect(jsonPath("$.name").value("Yaroslav Kalinichenko"))
            .andExpect(jsonPath("$.permissions").value(org.hamcrest.Matchers.hasItems("modules.scheduling","scheduling.manage")));
    }

    @Test void settingsKeepSchedulingManagementOffReadOnlyAndStudentRoles() throws Exception {
        String admin=login("admin");
        String original=mvc.perform(get("/api/v1/admin/settings").header("Authorization",admin)).andReturn().getResponse().getContentAsString();
        for(String role:List.of("Viewer","Student")) {
            ObjectNode changed=(ObjectNode)json.readTree(original);
            for(var r:changed.withArray("roles")) if(r.get("code").asText().equals(role)) ((ArrayNode)r.get("permissions")).add("scheduling.manage");
            mvc.perform(put("/api/v1/admin/settings").header("Authorization",admin).contentType("application/json").content(json.writeValueAsString(changed)))
                .andExpect(status().isUnprocessableEntity());
        }
    }

    @Test void reportsResolveTheSchedulingTermByName() throws Exception {
        var report=json.readTree(mvc.perform(get("/api/v1/reports").header("Authorization",login("admin")).param("period","Fall 2026"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        var scheduling=new ArrayList<String>();
        report.get("rows").forEach(r->{ if(r.get("module").asText().equals("scheduling")) scheduling.add(r.get("metric").asText()+"="+r.get("value").asText()); });
        assertEquals(List.of("section_count=3","rooms_used=2"),scheduling);
        var missing=json.readTree(mvc.perform(get("/api/v1/reports").header("Authorization",login("admin")).param("period","Spring 1999"))
            .andReturn().getResponse().getContentAsString()).get("missing_modules");
        boolean explained=false;
        for(var m:missing) explained|=m.get("module").asText().equals("scheduling") && m.get("reason").asText().equals("No Scheduling term named Spring 1999");
        assertTrue(explained,missing.toString());
    }

    // ------------------------------------------------------------ Canvas

    @Test void canvasSyncBuildsCourseGroupsDeadlinesAndAnnouncementsOnce() throws Exception {
        String admin=login("admin");
        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",login("staff"))).andExpect(status().isForbidden());
        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.courses").value(2)).andExpect(jsonPath("$.linked_groups").value(1))
            .andExpect(jsonPath("$.matched_users").value(2)).andExpect(jsonPath("$.unmatched_users").value(1))
            .andExpect(jsonPath("$.deadline_reminders").value(1)).andExpect(jsonPath("$.announcements_forwarded").value(1))
            .andExpect(jsonPath("$.rosters_skipped").value(0)).andExpect(jsonPath("$.token_owner.core_user_id").isEmpty())
            .andExpect(jsonPath("$.warnings").value(org.hamcrest.Matchers.hasItem("MATH 210: no Canvas teacher matches an active Core Faculty or Staff account")));
        assertEquals(id("faculty"),db.queryForObject("SELECT owner_id FROM contact_groups WHERE code='canvas-101'",Long.class));
        assertEquals("lms",db.queryForObject("SELECT source FROM contact_groups WHERE code='canvas-101'",String.class));
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM group_members WHERE group_code='canvas-101' AND user_id=?",Integer.class,id("student")));
        assertEquals(List.of("announcements","deadlines"),db.queryForList("SELECT category FROM notifications WHERE user_id=? ORDER BY category",String.class,id("student")));
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?",Integer.class,id("faculty")));
        String text=db.queryForObject("SELECT text FROM notifications WHERE user_id=? AND category='announcements'",String.class,id("student"));
        assertTrue(text.startsWith("Bring laptops & chargers.\n\nOpen in Canvas: http"),text);

        String student=login("student");
        mvc.perform(get("/api/v1/me/canvas/upcoming").header("Authorization",student)).andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(true)).andExpect(jsonPath("$.items.length()").value(2))
            .andExpect(jsonPath("$.items[0].title").value("Lab 4")).andExpect(jsonPath("$.items[0].course_code").value("SDT 213"));
        mvc.perform(get("/api/v1/me/canvas/upcoming").header("Authorization",login("viewer"))).andExpect(jsonPath("$.items.length()").value(0));

        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.deadline_reminders").value(0)).andExpect(jsonPath("$.announcements_forwarded").value(0));
        assertEquals(2,db.queryForObject("SELECT COUNT(*) FROM notifications WHERE user_id=?",Integer.class,id("student")));
        mvc.perform(get("/api/v1/integrations/canvas").header("Authorization",admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.configured").value(true)).andExpect(jsonPath("$.counts.linked_groups").value(1))
            .andExpect(jsonPath("$.last_sync.success").value(true)).andExpect(jsonPath("$.courses.length()").value(2));
        mvc.perform(get("/api/v1/integrations/canvas").header("Authorization",login("viewer"))).andExpect(status().isForbidden());
    }

    @Test void publishedSchedulingTermBecomesIdempotentCanvasCalendarEvents() throws Exception {
        String admin=login("admin");
        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",admin)).andExpect(status().isOk());
        schedulingEvents="["+event("s1","2026-09-07","09:00","09:50")+","+event("s1","2026-09-14","09:00","09:50")+","+
            "{\"sectionId\":\"s9\",\"courseCode\":\"BIO 101\",\"courseTitle\":\"Biology\",\"sectionNumber\":\"01\",\"date\":\"2026-09-07\",\"start\":\"10:00\",\"end\":\"10:50\",\"instructors\":[]}]";
        mvc.perform(post("/api/v1/integrations/canvas/timetable").header("Authorization",admin).contentType("application/json").content("{\"term\":\"Draft 2027\"}"))
            .andExpect(status().isConflict());
        mvc.perform(post("/api/v1/integrations/canvas/timetable").header("Authorization",admin).contentType("application/json").content("{\"term\":\"fall 2026\"}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.meetings").value(3)).andExpect(jsonPath("$.created").value(2))
            .andExpect(jsonPath("$.unmatched_courses[0]").value("BIO 101"));
        assertEquals(2,CANVAS_EVENTS.size());
        var first=CANVAS_EVENTS.values().iterator().next().get("calendar_event");
        assertEquals("course_101",first.get("context_code").asText());
        assertEquals("SDT 213-01 · Software Design",first.get("title").asText());
        assertEquals("2026-09-07T09:00:00Z",first.get("start_at").asText());
        assertEquals("Lab B, Founders",first.get("location_name").asText());

        CANVAS_WRITES.clear();
        mvc.perform(post("/api/v1/integrations/canvas/timetable").header("Authorization",admin).contentType("application/json").content("{\"term\":\"Fall 2026\"}"))
            .andExpect(jsonPath("$.unchanged").value(2)).andExpect(jsonPath("$.created").value(0));
        assertEquals(List.of(),CANVAS_WRITES);

        schedulingEvents="["+event("s1","2026-09-07","11:00","11:50")+"]";
        mvc.perform(post("/api/v1/integrations/canvas/timetable").header("Authorization",admin).contentType("application/json").content("{\"term\":\"Fall 2026\"}"))
            .andExpect(jsonPath("$.created").value(1)).andExpect(jsonPath("$.deleted").value(2));
        assertEquals(1,CANVAS_EVENTS.size());
        assertEquals(1,db.queryForObject("SELECT COUNT(*) FROM canvas_calendar_events",Integer.class));
        mvc.perform(post("/api/v1/integrations/canvas/timetable").header("Authorization",login("student")).contentType("application/json").content("{\"term\":\"Fall 2026\"}"))
            .andExpect(status().isForbidden());
    }

    @Test void personalStudentTokenShowsTheOwnersWorkWithoutReadingRosters() throws Exception {
        // The token belongs to the Viewer, who is only a student in SDT 213: no roster read, no course group,
        // yet the owner's Core account gets the course's deadlines and announcements.
        profileEmail="Viewer@coreplatform.dev";
        canvasCourses="[{\"id\":101,\"name\":\"Software Design\",\"course_code\":\"SDT 213\",\"enrollments\":[{\"type\":\"student\"}]}]";
        String admin=login("admin");
        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",admin)).andExpect(status().isOk())
            .andExpect(jsonPath("$.courses").value(1)).andExpect(jsonPath("$.linked_groups").value(0)).andExpect(jsonPath("$.rosters_skipped").value(1))
            .andExpect(jsonPath("$.token_owner.core_user_id").value(id("viewer"))).andExpect(jsonPath("$.warnings.length()").value(0))
            .andExpect(jsonPath("$.announcements_forwarded").value(1)).andExpect(jsonPath("$.deadline_reminders").value(1));
        mvc.perform(get("/api/v1/me/canvas/upcoming").header("Authorization",login("viewer"))).andExpect(jsonPath("$.items.length()").value(2));
        mvc.perform(get("/api/v1/me/canvas/upcoming").header("Authorization",login("student"))).andExpect(jsonPath("$.items.length()").value(0));
        assertEquals(List.of("announcements","deadlines"),db.queryForList("SELECT category FROM notifications WHERE user_id=? ORDER BY category",String.class,id("viewer")));
        mvc.perform(get("/api/v1/integrations/canvas").header("Authorization",admin))
            .andExpect(jsonPath("$.token_owner.email").value("Viewer@coreplatform.dev")).andExpect(jsonPath("$.token_owner.name").value("Token Owner"));

        profileEmail="nobody@example.edu";
        mvc.perform(post("/api/v1/integrations/canvas/sync").header("Authorization",admin))
            .andExpect(jsonPath("$.warnings[0]").value(org.hamcrest.Matchers.startsWith("No active Core account has the token owner's email nobody@example.edu")));
        mvc.perform(get("/api/v1/me/canvas/upcoming").header("Authorization",login("viewer"))).andExpect(jsonPath("$.items.length()").value(0));
    }

    @Test void canvasLinksAreRestrictedToHttpAndHtmlIsFlattened() {
        assertEquals("",CanvasService.safeLink("javascript:alert(1)"));
        assertEquals("MATH210",CanvasService.normalize("math-210"));
        assertEquals("SDT 213",CanvasService.shortCode("SDT 213: Introduction to Software Engineering FA26 (KOLESNIKOV)"));
        assertEquals("CS 101A",CanvasService.shortCode("cs-101a Programming"));
        assertEquals("AUK Global Career Center",CanvasService.shortCode("AUK Global Career Center"));
        assertEquals("Hello\nworld & co",CanvasService.plainText("<p>Hello</p><p>world &amp; co</p>"));
    }

    static String event(String section,String date,String start,String end) {
        return "{\"sectionId\":\""+section+"\",\"courseCode\":\"SDT 213\",\"courseTitle\":\"Software Design\",\"sectionNumber\":\"01\",\"date\":\""+date+"\",\"start\":\""+start+"\",\"end\":\""+end
            +"\",\"roomName\":\"Lab B\",\"building\":\"Founders\",\"instructors\":[{\"id\":\"3\",\"name\":\"Dr. Daniel Reed\"}],\"termId\":\"t1\",\"termName\":\"Fall 2026\"}";
    }

    // ------------------------------------------------------------ fake servers

    static void reply(HttpExchange exchange,int status,String body,String... headers) throws IOException {
        byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type","application/json");
        for(int i=0;i<headers.length;i+=2) exchange.getResponseHeaders().add(headers[i],headers[i+1]);
        exchange.sendResponseHeaders(status,bytes.length==0?-1:bytes.length);
        if(bytes.length>0) exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    static void scheduling(HttpExchange exchange) throws IOException {
        String path=exchange.getRequestURI().getPath(),query=Objects.toString(exchange.getRequestURI().getRawQuery(),"");
        if(exchange.getRequestHeaders().getFirst("Authorization")==null) { reply(exchange,401,"{}"); return; }
        switch(path) {
            case "/api/terms" -> reply(exchange,200,"[{\"id\":\"t1\",\"name\":\"Fall 2026\",\"status\":\"PUBLISHED\"},{\"id\":\"t2\",\"name\":\"Draft 2027\",\"status\":\"DRAFT\"}]");
            case "/api/calendar" -> reply(exchange,query.equals("view=TERM&termId=t1")?200:400,"{\"scope\":\"TERM\",\"events\":"+schedulingEvents+"}");
            case "/reports" -> reply(exchange,query.equals("period=t1")?200:404,"{\"rows\":[{\"metric\":\"section_count\",\"value\":3},{\"metric\":\"rooms_used\",\"value\":2}]}");
            default -> reply(exchange,404,"{}");
        }
    }

    static void canvas(HttpExchange exchange) throws IOException {
        if(!"Bearer test-canvas-token".equals(exchange.getRequestHeaders().getFirst("Authorization"))) { reply(exchange,401,"{\"errors\":[{\"message\":\"Invalid access token.\"}]}"); return; }
        String method=exchange.getRequestMethod(),path=exchange.getRequestURI().getPath(),query=Objects.toString(exchange.getRequestURI().getRawQuery(),"");
        String base="http://127.0.0.1:"+CANVAS.getAddress().getPort();
        Instant now=Instant.now();
        if(method.equals("GET")) {
            switch(path) {
                case "/api/v1/courses" -> reply(exchange,200,canvasCourses);
                case "/api/v1/users/self/profile" -> reply(exchange,200,"{\"id\":1,\"name\":\"Token Owner\",\"primary_email\":\""+profileEmail+"\",\"login_id\":\""+profileEmail+"\"}");
                case "/api/v1/courses/101/users" -> {
                    if(!query.contains("page=2")) reply(exchange,200,"[{\"id\":1,\"name\":\"Dr. Daniel Reed\",\"email\":\"Faculty@coreplatform.dev\",\"enrollments\":[{\"type\":\"TeacherEnrollment\"}]}]",
                        "Link","<"+base+"/api/v1/courses/101/users?page=2&per_page=100>; rel=\"next\", <"+base+"/api/v1/courses/101/users?page=1>; rel=\"first\"");
                    else reply(exchange,200,"[{\"id\":2,\"name\":\"Emma Johnson\",\"login_id\":\"student@coreplatform.dev\",\"enrollments\":[{\"type\":\"StudentEnrollment\"}]},"
                        +"{\"id\":3,\"name\":\"Visitor\",\"email\":\"visitor@example.edu\",\"enrollments\":[{\"type\":\"StudentEnrollment\"}]}]");
                }
                case "/api/v1/courses/102/users" -> reply(exchange,200,"[]");
                case "/api/v1/courses/101/assignments" -> reply(exchange,200,"[{\"id\":501,\"name\":\"Lab 4\",\"due_at\":\""+now.plus(Duration.ofHours(12))+"\",\"html_url\":\"https://canvas.example/a/501\",\"points_possible\":10,\"published\":true},"
                    +"{\"id\":502,\"name\":\"Project report\",\"due_at\":\""+now.plus(Duration.ofDays(10))+"\",\"html_url\":\"https://canvas.example/a/502\",\"published\":true},"
                    +"{\"id\":503,\"name\":\"Old quiz\",\"due_at\":\""+now.minus(Duration.ofDays(30))+"\",\"html_url\":\"https://canvas.example/a/503\"},"
                    +"{\"id\":504,\"name\":\"Unscheduled\",\"due_at\":null,\"html_url\":\"https://canvas.example/a/504\"}]");
                case "/api/v1/courses/102/assignments" -> reply(exchange,200,"[]");
                case "/api/v1/announcements" -> reply(exchange,200,query.contains("course_101")
                    ?"[{\"id\":701,\"title\":\"Lab moved\",\"message\":\"<p>Bring laptops &amp; chargers.</p>\",\"html_url\":\"https://canvas.example/d/701\"}]":"[]");
                case "/api/v1/users/self" -> reply(exchange,200,"{\"id\":1}");
                default -> reply(exchange,404,"{}");
            }
            return;
        }
        CANVAS_WRITES.add(method+" "+path);
        byte[] raw=exchange.getRequestBody().readAllBytes();
        JsonNode body=raw.length==0?JSON.createObjectNode():JSON.readTree(raw);
        if(method.equals("POST") && path.equals("/api/v1/calendar_events")) {
            long eventId=NEXT_EVENT.incrementAndGet();
            CANVAS_EVENTS.put(eventId,body);
            reply(exchange,201,"{\"id\":"+eventId+"}");
        } else if(path.startsWith("/api/v1/calendar_events/")) {
            long eventId=Long.parseLong(path.substring(path.lastIndexOf('/')+1));
            if(!CANVAS_EVENTS.containsKey(eventId)) { reply(exchange,404,"{}"); return; }
            if(method.equals("DELETE")) CANVAS_EVENTS.remove(eventId); else CANVAS_EVENTS.put(eventId,body);
            reply(exchange,200,"{\"id\":"+eventId+"}");
        } else reply(exchange,404,"{}");
    }
}
