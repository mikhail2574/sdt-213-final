package dev.coreplatform;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import dev.coreplatform.CanvasClient.CanvasException;
import static org.springframework.http.HttpStatus.*;

/**
 * Canvas LMS integration. Canvas plays the platform's LMS:
 * <ul>
 * <li>courses and rosters become Core course groups (course messaging, COURSE: announcements), matched by email;</li>
 * <li>upcoming assignments are cached for the portal, and a deadline notice goes out 24 hours before each is due;</li>
 * <li>Canvas announcements are forwarded to the Core inbox (and email, by each user's preferences);</li>
 * <li>a published Academic Scheduling term is published to the Canvas course calendars, idempotently.</li>
 * </ul>
 * Network calls never run inside a database transaction; each Core write is its own short statement.
 */
@Service
public class CanvasService {
    static final int MAX_CALENDAR_EVENTS = 2000;
    static final int MAX_WARNINGS = 25;
    private static final DateTimeFormatter CANVAS_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private final CanvasClient canvas;
    private final PlatformRepository db;
    private final GroupService groups;
    private final NotificationService notifications;
    private final AccessService access;
    private final ModuleService modules;
    private final AuditRepository audit;
    private final Clock clock;
    private final ObjectMapper json;
    private final String accountId;
    private final boolean autoSync;
    private final int maxCourses;
    private final ZoneId zone;
    private final AtomicBoolean running = new AtomicBoolean();

    public CanvasService(CanvasClient canvas, PlatformRepository db, GroupService groups, NotificationService notifications, AccessService access,
            ModuleService modules, AuditRepository audit, Clock clock, ObjectMapper json,
            @Value("${app.canvas.account-id:}") String accountId, @Value("${app.canvas.auto-sync:true}") boolean autoSync,
            @Value("${app.canvas.max-courses:100}") int maxCourses, @Value("${app.canvas.time-zone:}") String zone) {
        this.canvas = canvas; this.db = db; this.groups = groups; this.notifications = notifications; this.access = access;
        this.modules = modules; this.audit = audit; this.clock = clock; this.json = json;
        if (!accountId.isBlank() && !accountId.strip().matches("\\d{1,20}|self")) throw new IllegalStateException("CANVAS_ACCOUNT_ID must be a numeric Canvas account ID or 'self'");
        this.accountId = accountId.strip();
        this.autoSync = autoSync;
        this.maxCourses = Math.max(1, Math.min(maxCourses, 500));
        this.zone = zone.isBlank() ? ZoneId.systemDefault() : ZoneId.of(zone.strip());
    }

    // ---------------------------------------------------------------- status and portal

    public Map<String, Object> status(Jwt jwt) {
        access.administrator(jwt);
        var result = new LinkedHashMap<String, Object>();
        result.put("configured", canvas.configured());
        result.put("problem", canvas.problem());
        result.put("base_url", canvas.configured() ? canvas.baseUrl() : null);
        result.put("account_id", accountId.isEmpty() ? null : accountId);
        result.put("auto_sync", autoSync && canvas.configured());
        result.put("time_zone", zone.getId());
        result.put("running", running.get());
        Instant now = clock.instant();
        result.put("counts", Map.of(
            "courses", db.count("SELECT COUNT(*) FROM canvas_courses"),
            "linked_groups", db.count("SELECT COUNT(*) FROM canvas_courses WHERE group_code IS NOT NULL"),
            "matched_users", db.count("SELECT COALESCE(SUM(matched_users),0) FROM canvas_courses"),
            "upcoming_assignments", db.count("SELECT COUNT(*) FROM canvas_assignments WHERE due_at>=?", Timestamp.from(now)),
            "calendar_events", db.count("SELECT COUNT(*) FROM canvas_calendar_events")));
        result.put("last_sync", db.one("SELECT actor,started_at,finished_at,success,summary FROM canvas_sync_runs WHERE kind='sync' ORDER BY id DESC LIMIT 1"));
        result.put("token_owner", lastTokenOwner());
        result.put("last_timetable", db.one("SELECT actor,started_at,finished_at,success,summary FROM canvas_sync_runs WHERE kind='timetable' ORDER BY id DESC LIMIT 1"));
        result.put("courses", db.rows("SELECT c.canvas_id,c.course_code,c.name,c.group_code,u.name AS teacher,c.canvas_users,c.matched_users,c.synced_at,"
            + "(SELECT COUNT(*) FROM canvas_assignments a WHERE a.course_id=c.canvas_id AND a.due_at>=?) AS upcoming_assignments,"
            + "(SELECT COUNT(*) FROM canvas_calendar_events e WHERE e.course_id=c.canvas_id) AS calendar_events "
            + "FROM canvas_courses c LEFT JOIN users u ON u.id=c.teacher_id ORDER BY c.course_code,c.canvas_id LIMIT 200", Timestamp.from(now)));
        return result;
    }

    private Object lastTokenOwner() {
        var run = db.one("SELECT summary FROM canvas_sync_runs WHERE kind='sync' AND success=TRUE ORDER BY id DESC LIMIT 1");
        if (run == null) return null;
        try {
            var owner = json.readTree(run.get("summary").toString()).path("token_owner");
            return owner.isObject() ? json.convertValue(owner, Map.class) : null;
        } catch (java.io.IOException e) { return null; }
    }

    /** The signed-in user's Canvas work due in the next two weeks, from the last synchronization. */
    public Map<String, Object> upcoming(Jwt jwt) {
        long id = PlatformRepository.id(access.actor(jwt));
        Instant now = clock.instant();
        var items = db.rows("SELECT a.canvas_id AS id,a.title,a.due_at,a.html_url,a.points,c.course_code,c.name AS course_name FROM canvas_assignments a "
            + "JOIN canvas_courses c ON c.canvas_id=a.course_id WHERE a.due_at>=? AND a.due_at<? AND (c.token_user_id=? OR (c.group_code IS NOT NULL "
            + "AND (c.teacher_id=? OR EXISTS (SELECT 1 FROM group_members m WHERE m.group_code=c.group_code AND m.user_id=?)))) "
            + "ORDER BY a.due_at,a.canvas_id LIMIT 20", Timestamp.from(now), Timestamp.from(now.plus(Duration.ofDays(14))), id, id, id);
        return Map.of("configured", canvas.configured(), "items", items);
    }

    // ---------------------------------------------------------------- course, roster, assignment and announcement sync

    public Map<String, Object> sync(Jwt jwt) {
        var actor = access.administrator(jwt); access.require(jwt, "settings.manage");
        return run("sync", actor.get("email").toString(), this::synchronize);
    }

    @Scheduled(fixedDelayString = "${app.canvas.sync-ms:900000}", initialDelayString = "${app.canvas.initial-ms:60000}")
    public void scheduledSync() {
        if (!autoSync || !canvas.configured()) return;
        try { run("sync", "Canvas auto-sync", this::synchronize); }
        catch (ResponseStatusException ignored) { /* recorded in canvas_sync_runs */ }
    }

    Map<String, Object> synchronize() {
        Instant now = clock.instant();
        var warnings = new ArrayList<String>();
        String coursesPath = accountId.isEmpty() ? "/api/v1/courses?enrollment_state=active&per_page=100"
            : "/api/v1/accounts/" + accountId + "/courses?state%5B%5D=available&per_page=100";
        var courses = canvas.list(coursesPath);
        if (courses.size() > maxCourses) {
            warn(warnings, "Canvas listed " + courses.size() + " courses; only the first " + maxCourses + " were synchronized (CANVAS_MAX_COURSES).");
            courses = courses.subList(0, maxCourses);
        }
        Map<String, Map<String, Object>> accounts = new HashMap<>();
        for (var u : db.rows("SELECT id,email,role FROM users WHERE status='Active'")) accounts.put(u.get("email").toString().toLowerCase(Locale.ROOT), u);
        var owner = tokenOwner(accounts, warnings);
        // Only the token owner's own course list (no CANVAS_ACCOUNT_ID) says which courses they are enrolled in.
        Long ownerId = accountId.isEmpty() && owner != null ? (Long) owner.get("core_user_id") : null;
        int linked = 0, matchedTotal = 0, unmatchedTotal = 0, assignmentsTotal = 0, forwarded = 0, reminders = 0, rostersSkipped = 0;
        var seen = new ArrayList<Long>();
        for (var course : courses) {
            long courseId = course.path("id").asLong();
            if (courseId <= 0) continue;
            seen.add(courseId);
            String code = cut(shortCode(firstText(course.path("course_code").asText(""), course.path("name").asText(""), "course-" + courseId)), 100);
            String name = cut(firstText(course.path("name").asText(""), code), 255);
            // Roster: teachers, TAs and students; matched to active Core accounts by email (or Canvas login ID).
            List<JsonNode> people;
            if (learnerOnly(course)) { rostersSkipped++; people = List.of(); }
            else try { people = canvas.list("/api/v1/courses/" + courseId + "/users?include%5B%5D=email&include%5B%5D=enrollments"
                + "&enrollment_type%5B%5D=teacher&enrollment_type%5B%5D=ta&enrollment_type%5B%5D=student&per_page=100"); }
            catch (CanvasException e) { warn(warnings, code + ": roster unavailable (" + e.getMessage() + ")"); people = List.of(); }
            Long teacher = null, assistant = null; Set<Long> members = new TreeSet<>(); int matched = 0;
            for (var person : people) {
                String email = firstText(person.path("email").asText(""), person.path("login_id").asText(""), "").toLowerCase(Locale.ROOT);
                var account = accounts.get(email);
                if (account == null) { unmatchedTotal++; continue; }
                matched++;
                long userId = PlatformRepository.id(account);
                members.add(userId);
                boolean staff = Set.of("Faculty", "Staff").contains(account.get("role"));
                for (var enrollment : person.path("enrollments")) {
                    String type = enrollment.path("type").asText("");
                    if (staff && teacher == null && type.equals("TeacherEnrollment")) teacher = userId;
                    if (staff && assistant == null && type.equals("TaEnrollment")) assistant = userId;
                }
            }
            if (teacher == null) teacher = assistant;
            matchedTotal += matched;
            String groupCode = null;
            if (teacher != null) {
                try {
                    groups.sync(null, "lms", "canvas-" + courseId, new GroupService.Group(cut(code.equals(name) ? name : code + " · " + name, 120), "COURSE", teacher, members));
                    groupCode = "canvas-" + courseId; linked++;
                } catch (ResponseStatusException e) { warn(warnings, code + ": course group not updated (" + e.getReason() + ")"); }
            } else if (!learnerOnly(course)) warn(warnings, code + ": no Canvas teacher matches an active Core Faculty or Staff account");
            db.write("INSERT INTO canvas_courses(canvas_id,course_code,name,group_code,teacher_id,token_user_id,canvas_users,matched_users,synced_at) VALUES(?,?,?,?,?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE course_code=VALUES(course_code),name=VALUES(name),group_code=VALUES(group_code),teacher_id=VALUES(teacher_id),"
                + "token_user_id=VALUES(token_user_id),canvas_users=VALUES(canvas_users),matched_users=VALUES(matched_users),synced_at=VALUES(synced_at)",
                courseId, code, name, groupCode, groupCode == null ? null : teacher, ownerId, people.size(), matched, Timestamp.from(now));
            assignmentsTotal += syncAssignments(courseId, code, warnings, now);
            Set<Long> recipients = new HashSet<>();
            if (groupCode != null) recipients.addAll(members);
            if (ownerId != null) recipients.add(ownerId);
            if (groupCode != null) recipients.remove(teacher);
            if (!recipients.isEmpty()) {
                reminders += remind(courseId, code, recipients, now);
                forwarded += forwardAnnouncements(courseId, code, recipients, warnings, now);
            }
        }
        if (seen.isEmpty()) db.write("DELETE FROM canvas_courses");
        else db.write("DELETE FROM canvas_courses WHERE canvas_id NOT IN (" + marks(seen.size()) + ")", seen.toArray());
        var summary = new LinkedHashMap<String, Object>();
        summary.put("courses", seen.size());
        summary.put("linked_groups", linked);
        summary.put("matched_users", matchedTotal);
        summary.put("unmatched_users", unmatchedTotal);
        summary.put("assignments", assignmentsTotal);
        summary.put("announcements_forwarded", forwarded);
        summary.put("deadline_reminders", reminders);
        summary.put("rosters_skipped", rostersSkipped);
        summary.put("token_owner", owner);
        summary.put("warnings", warnings);
        return summary;
    }

    /**
     * Who the Canvas token belongs to and the Core account with the same email, if any. With a personal token
     * (for example a student's), that account sees the work and announcements of every course the token lists.
     */
    private Map<String, Object> tokenOwner(Map<String, Map<String, Object>> accounts, List<String> warnings) {
        JsonNode profile;
        try { profile = canvas.get("/api/v1/users/self/profile"); }
        catch (CanvasException e) { warn(warnings, "Token owner unknown (" + e.getMessage() + ")"); return null; }
        var owner = new LinkedHashMap<String, Object>();
        String email = firstText(profile.path("primary_email").asText(""), profile.path("login_id").asText(""));
        owner.put("name", profile.path("name").asText(""));
        owner.put("email", email);
        Map<String, Object> account = null;
        for (String candidate : List.of(profile.path("primary_email").asText(""), profile.path("login_id").asText("")))
            if (account == null && !candidate.isBlank()) account = accounts.get(candidate.toLowerCase(Locale.ROOT));
        owner.put("core_user_id", account == null ? null : PlatformRepository.id(account));
        if (account == null && accountId.isEmpty()) warn(warnings, "No active Core account has the token owner's email " + email + "; create one to see this person's Canvas work in the portal.");
        return owner;
    }

    /** The token owner only learns in this course (student/observer), so the roster is neither needed nor read. */
    private static boolean learnerOnly(JsonNode course) {
        var enrollments = course.path("enrollments");
        if (!enrollments.isArray() || enrollments.isEmpty()) return false;
        for (var e : enrollments) {
            String type = e.path("type").asText("").toLowerCase(Locale.ROOT);
            if (!type.startsWith("student") && !type.startsWith("observer")) return false;
        }
        return true;
    }

    private int syncAssignments(long courseId, String code, List<String> warnings, Instant now) {
        List<JsonNode> work;
        try { work = canvas.list("/api/v1/courses/" + courseId + "/assignments?order_by=due_at&per_page=100"); }
        catch (CanvasException e) { warn(warnings, code + ": assignments unavailable (" + e.getMessage() + ")"); return 0; }
        var kept = new ArrayList<Long>();
        for (var assignment : work) {
            Instant due = instant(assignment.path("due_at").asText(""));
            long id = assignment.path("id").asLong();
            if (id <= 0 || due == null || due.isBefore(now.minus(Duration.ofDays(1))) || due.isAfter(now.plus(Duration.ofDays(60)))) continue;
            if (assignment.has("published") && !assignment.path("published").asBoolean(true)) continue;
            kept.add(id);
            db.write("INSERT INTO canvas_assignments(canvas_id,course_id,title,due_at,html_url,points) VALUES(?,?,?,?,?,?) "
                + "ON DUPLICATE KEY UPDATE course_id=VALUES(course_id),title=VALUES(title),due_at=VALUES(due_at),html_url=VALUES(html_url),points=VALUES(points)",
                id, courseId, cut(firstText(assignment.path("name").asText(""), "Assignment " + id), 255), Timestamp.from(due),
                cut(safeLink(assignment.path("html_url").asText("")), 1024), assignment.path("points_possible").isNumber() ? assignment.path("points_possible").asDouble() : null);
        }
        if (kept.isEmpty()) db.write("DELETE FROM canvas_assignments WHERE course_id=?", courseId);
        else {
            var args = new ArrayList<Object>(); args.add(courseId); args.addAll(kept);
            db.write("DELETE FROM canvas_assignments WHERE course_id=? AND canvas_id NOT IN (" + marks(kept.size()) + ")", args.toArray());
        }
        return kept.size();
    }

    /** One "deadlines" notice per assignment, sent once it is due within 24 hours. */
    private int remind(long courseId, String code, Set<Long> recipients, Instant now) {
        int sent = 0;
        for (var a : db.rows("SELECT canvas_id,title,due_at,html_url FROM canvas_assignments WHERE course_id=? AND reminded=FALSE AND due_at>=? AND due_at<?",
                courseId, Timestamp.from(now), Timestamp.from(now.plus(Duration.ofHours(24))))) {
            String due = DateTimeFormatter.ofPattern("EEE d MMM, HH:mm", Locale.ENGLISH).format(Instant.parse(a.get("due_at").toString()).atZone(zone));
            notifications.notifyMany(recipients, "lms", "deadlines", cut("Due soon: " + a.get("title"), 200),
                code + ": \"" + a.get("title") + "\" is due " + due + " (" + zone.getId() + ").\n\nOpen in Canvas: " + a.get("html_url"));
            db.write("UPDATE canvas_assignments SET reminded=TRUE WHERE canvas_id=?", a.get("canvas_id"));
            sent++;
        }
        return sent;
    }

    private int forwardAnnouncements(long courseId, String code, Set<Long> recipients, List<String> warnings, Instant now) {
        LocalDate today = now.atZone(zone).toLocalDate();
        List<JsonNode> posts;
        try { posts = canvas.list("/api/v1/announcements?context_codes%5B%5D=course_" + courseId + "&start_date=" + today.minusDays(14) + "&end_date=" + today.plusDays(1) + "&per_page=50"); }
        catch (CanvasException e) { warn(warnings, code + ": announcements unavailable (" + e.getMessage() + ")"); return 0; }
        int sent = 0;
        for (var post : posts) {
            long id = post.path("id").asLong();
            if (id <= 0 || db.count("SELECT COUNT(*) FROM canvas_announcements WHERE canvas_id=?", id) > 0) continue;
            String text = cut(plainText(post.path("message").asText("")), 8000);
            String link = safeLink(post.path("html_url").asText(""));
            notifications.notifyMany(recipients, "lms", "announcements", cut("[" + code + "] " + firstText(post.path("title").asText(""), "Announcement"), 200),
                (text.isEmpty() ? "" : text + "\n\n") + (link.isEmpty() ? "Posted in Canvas." : "Open in Canvas: " + link));
            db.write("INSERT INTO canvas_announcements(canvas_id,course_id) VALUES(?,?)", id, courseId);
            sent++;
        }
        return sent;
    }

    // ---------------------------------------------------------------- Academic Scheduling -> Canvas calendar

    /** Publishes every meeting of a published Scheduling term to the matching Canvas course calendars. */
    public Map<String, Object> publishTimetable(Jwt jwt, String bearer, String term) {
        var actor = access.administrator(jwt); access.require(jwt, "settings.manage");
        if (term == null || term.isBlank() || term.length() > 100) throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "Choose a Scheduling term (max 100 characters)");
        return run("timetable", actor.get("email").toString(), () -> publish(bearer, term.strip()));
    }

    private record Desired(long courseId, Map<String, Object> payload, String fingerprint) {}

    Map<String, Object> publish(String bearer, String requested) {
        var terms = scheduling("/api/terms", null, bearer);
        JsonNode term = null;
        for (var t : terms) if (requested.equalsIgnoreCase(t.path("name").asText()) || requested.equals(t.path("id").asText())) term = t;
        if (term == null) throw new ResponseStatusException(NOT_FOUND, "Academic Scheduling has no term named " + requested);
        String termId = term.path("id").asText(), termName = term.path("name").asText(requested);
        if (!"PUBLISHED".equals(term.path("status").asText())) throw new ResponseStatusException(CONFLICT, "Publish " + termName + " in Academic Scheduling first");
        var calendar = scheduling("/api/calendar", "view=TERM&termId=" + URLEncoder.encode(termId, StandardCharsets.UTF_8), bearer);
        Map<String, Long> courses = new HashMap<>();
        for (var c : db.rows("SELECT canvas_id,course_code FROM canvas_courses ORDER BY canvas_id")) courses.putIfAbsent(normalize(c.get("course_code").toString()), ((Number) c.get("canvas_id")).longValue());
        var desired = new LinkedHashMap<String, Desired>();
        var unmatched = new TreeSet<String>();
        int meetings = 0;
        for (var event : calendar.path("events")) {
            meetings++;
            String courseCode = event.path("courseCode").asText("");
            Long courseId = courses.get(normalize(courseCode));
            if (courseId == null) { unmatched.add(courseCode); continue; }
            LocalDate date = LocalDate.parse(event.path("date").asText());
            String key = cut(termId + "|" + event.path("sectionId").asText() + "|" + date + "|" + event.path("start").asText(), 200);
            var instructors = new ArrayList<String>();
            event.path("instructors").forEach(i -> instructors.add(i.path("name").asText()));
            String section = event.path("sectionNumber").asText("");
            String room = event.path("roomName").asText("");
            String building = event.path("building").asText("");
            var fields = new LinkedHashMap<String, Object>();
            fields.put("context_code", "course_" + courseId);
            fields.put("title", cut(courseCode + (section.isBlank() ? "" : "-" + section) + " · " + event.path("courseTitle").asText(""), 255));
            fields.put("start_at", CANVAS_TIME.format(date.atTime(LocalTime.parse(event.path("start").asText())).atZone(zone)));
            fields.put("end_at", CANVAS_TIME.format(date.atTime(LocalTime.parse(event.path("end").asText())).atZone(zone)));
            fields.put("location_name", room.isBlank() ? "Room to be announced" : room + (building.isBlank() ? "" : ", " + building));
            fields.put("description", "Class meeting from Academic Scheduling (" + termName + ")."
                + (instructors.isEmpty() ? "" : " Instructor: " + String.join(", ", instructors) + "."));
            var payload = Map.<String, Object>of("calendar_event", fields);
            desired.put(key, new Desired(courseId, payload, sha256(payload)));
        }
        if (desired.size() > MAX_CALENDAR_EVENTS) throw new ResponseStatusException(UNPROCESSABLE_ENTITY, "The term has " + desired.size() + " meetings; at most " + MAX_CALENDAR_EVENTS + " can be published to Canvas at once");
        Map<String, Map<String, Object>> existing = new HashMap<>();
        for (var row : db.rows("SELECT event_key,course_id,canvas_event_id,fingerprint FROM canvas_calendar_events WHERE term_id=?", termId)) existing.put(row.get("event_key").toString(), row);
        int created = 0, updated = 0, unchanged = 0, deleted = 0;
        Timestamp now = Timestamp.from(clock.instant());
        for (var entry : desired.entrySet()) {
            var want = entry.getValue();
            var have = existing.remove(entry.getKey());
            if (have != null && want.fingerprint().equals(have.get("fingerprint")) && want.courseId() == ((Number) have.get("course_id")).longValue()) { unchanged++; continue; }
            if (have != null && want.courseId() == ((Number) have.get("course_id")).longValue()) {
                long eventId = ((Number) have.get("canvas_event_id")).longValue();
                try {
                    canvas.send("PUT", "/api/v1/calendar_events/" + eventId, want.payload());
                    db.write("UPDATE canvas_calendar_events SET fingerprint=?,synced_at=? WHERE event_key=?", want.fingerprint(), now, entry.getKey());
                    updated++; continue;
                } catch (CanvasException e) { if (e.status() != 404) throw e; }
            } else if (have != null) removeEvent(((Number) have.get("canvas_event_id")).longValue());
            long eventId = canvas.send("POST", "/api/v1/calendar_events", want.payload()).path("id").asLong();
            if (eventId <= 0) throw new CanvasException(0, "Canvas did not return the new calendar event's ID");
            db.write("DELETE FROM canvas_calendar_events WHERE event_key=?", entry.getKey());
            db.write("INSERT INTO canvas_calendar_events(event_key,term_id,course_id,canvas_event_id,fingerprint,synced_at) VALUES(?,?,?,?,?,?)",
                entry.getKey(), termId, want.courseId(), eventId, want.fingerprint(), now);
            if (have != null) updated++; else created++;
        }
        for (var stale : existing.values()) {
            removeEvent(((Number) stale.get("canvas_event_id")).longValue());
            db.write("DELETE FROM canvas_calendar_events WHERE event_key=?", stale.get("event_key"));
            deleted++;
        }
        var summary = new LinkedHashMap<String, Object>();
        summary.put("term", termName);
        summary.put("term_id", termId);
        summary.put("meetings", meetings);
        summary.put("created", created);
        summary.put("updated", updated);
        summary.put("unchanged", unchanged);
        summary.put("deleted", deleted);
        summary.put("unmatched_courses", List.copyOf(unmatched));
        return summary;
    }

    private void removeEvent(long eventId) {
        try { canvas.send("DELETE", "/api/v1/calendar_events/" + eventId, null); }
        catch (CanvasException e) { if (e.status() != 404) throw e; }
    }

    private JsonNode scheduling(String path, String query, String bearer) {
        var reply = modules.request("scheduling", path, query, "GET", bearer, null, null);
        if (reply.status() == 401 || reply.status() == 403)
            throw new ResponseStatusException(BAD_GATEWAY, "Academic Scheduling refused this account (HTTP " + reply.status() + "). It needs the Scheduler role there: modules.scheduling and scheduling.manage.");
        if (reply.status() != 200) throw new ResponseStatusException(BAD_GATEWAY, "Academic Scheduling answered HTTP " + reply.status());
        try { return json.readTree(reply.body()); }
        catch (java.io.IOException e) { throw new ResponseStatusException(BAD_GATEWAY, "Academic Scheduling returned invalid JSON"); }
    }

    // ---------------------------------------------------------------- shared

    private Map<String, Object> run(String kind, String actor, Supplier<Map<String, Object>> work) {
        if (!canvas.configured()) throw new ResponseStatusException(SERVICE_UNAVAILABLE, canvas.problem());
        if (!running.compareAndSet(false, true)) throw new ResponseStatusException(CONFLICT, "A Canvas synchronization is already running; try again shortly");
        Instant started = clock.instant();
        try {
            var summary = work.get();
            record(kind, actor, started, true, describe(summary));
            audit.append(actor, kind.equals("sync") ? "Synchronized Canvas" : "Published timetable to Canvas", "Canvas", true);
            return summary;
        } catch (CanvasException e) {
            record(kind, actor, started, false, e.getMessage());
            audit.append(actor, kind.equals("sync") ? "Synchronized Canvas" : "Published timetable to Canvas", "Canvas", false);
            throw new ResponseStatusException(BAD_GATEWAY, e.getMessage());
        } catch (ResponseStatusException e) {
            record(kind, actor, started, false, Objects.toString(e.getReason(), e.getStatusCode().toString()));
            throw e;
        } finally { running.set(false); }
    }

    private void record(String kind, String actor, Instant started, boolean success, String summary) {
        db.write("INSERT INTO canvas_sync_runs(kind,actor,started_at,finished_at,success,summary) VALUES(?,?,?,?,?,?)",
            kind, cut(actor, 255), Timestamp.from(started), Timestamp.from(clock.instant()), success, cut(summary, 2000));
    }

    private String describe(Map<String, Object> summary) {
        try { return json.writeValueAsString(summary); } catch (com.fasterxml.jackson.core.JsonProcessingException e) { return summary.toString(); }
    }

    private static final java.util.regex.Pattern COURSE_CODE = java.util.regex.Pattern.compile("^\\s*([A-Za-z]{2,5})[ -]?(\\d{3}[A-Za-z]?)(?![A-Za-z0-9])");

    /** "SDT 213: Introduction to Software Engineering FA26 (KOLESNIKOV)" -> "SDT 213"; anything else unchanged. */
    static String shortCode(String code) {
        var match = COURSE_CODE.matcher(code);
        return match.find() ? match.group(1).toUpperCase(Locale.ROOT) + " " + match.group(2).toUpperCase(Locale.ROOT) : code;
    }

    /** "MATH 210", "math-210" and "MATH210" name the same course in Scheduling and Canvas. */
    static String normalize(String code) { return code.toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", ""); }

    /** Canvas announcement HTML as readable plain text for the inbox and email. */
    static String plainText(String html) {
        String text = html.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</(p|div|li|h[1-6])>", "\n").replaceAll("<[^>]*>", "");
        text = text.replace("&nbsp;", " ").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&amp;", "&");
        return text.replaceAll("[ \\t]+", " ").replaceAll("\\n\\s*\\n\\s*\\n+", "\n\n").strip();
    }

    /** Only http(s) links reach the portal, so a crafted Canvas payload cannot inject javascript: URLs. */
    static String safeLink(String url) { return url.startsWith("https://") || url.startsWith("http://") ? url : ""; }

    private static Instant instant(String value) {
        if (value.isBlank()) return null;
        try { return OffsetDateTime.parse(value).toInstant(); } catch (DateTimeException e) { return null; }
    }
    private static String sha256(Object value) {
        try { return java.util.HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(new ObjectMapper().writeValueAsBytes(value))); }
        catch (Exception e) { throw new IllegalStateException(e); }
    }
    private static String firstText(String... values) { for (String v : values) if (v != null && !v.isBlank()) return v.strip(); return ""; }
    private static String cut(String value, int max) { return value.length() <= max ? value : value.substring(0, max); }
    private static String marks(int n) { return String.join(",", Collections.nCopies(n, "?")); }
    private static void warn(List<String> warnings, String warning) { if (warnings.size() < MAX_WARNINGS) warnings.add(warning); }
}
