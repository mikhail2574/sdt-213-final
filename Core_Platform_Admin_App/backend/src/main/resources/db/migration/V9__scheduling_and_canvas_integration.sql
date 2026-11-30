-- Academic Scheduling: the permission that makes an Administrator or Staff account a Scheduler there.
INSERT INTO role_permissions VALUES ('Administrator','scheduling.manage'),('Operator','scheduling.manage');

-- Canvas LMS: courses read from Canvas and the Core course group each one feeds.
CREATE TABLE canvas_courses (
 canvas_id BIGINT PRIMARY KEY, course_code VARCHAR(100) NOT NULL, name VARCHAR(255) NOT NULL,
 group_code VARCHAR(64) NULL, teacher_id BIGINT NULL,
 canvas_users INT NOT NULL DEFAULT 0, matched_users INT NOT NULL DEFAULT 0,
 synced_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP,
 FOREIGN KEY(teacher_id) REFERENCES users(id) ON DELETE SET NULL
);
CREATE INDEX idx_canvas_courses_group ON canvas_courses(group_code);

-- Upcoming Canvas assignments, so the portal never waits for Canvas. reminded = deadline notice sent.
CREATE TABLE canvas_assignments (
 canvas_id BIGINT PRIMARY KEY, course_id BIGINT NOT NULL, title VARCHAR(255) NOT NULL,
 due_at TIMESTAMP NULL, html_url VARCHAR(1024) NOT NULL, points DOUBLE NULL,
 reminded BOOLEAN NOT NULL DEFAULT FALSE,
 FOREIGN KEY(course_id) REFERENCES canvas_courses(canvas_id) ON DELETE CASCADE
);
CREATE INDEX idx_canvas_assignments_due ON canvas_assignments(course_id,due_at);

-- Canvas announcements already forwarded to Core notifications.
CREATE TABLE canvas_announcements (
 canvas_id BIGINT PRIMARY KEY, course_id BIGINT NOT NULL, forwarded_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);

-- Academic Scheduling meetings published to Canvas course calendars, for idempotent re-publishing.
CREATE TABLE canvas_calendar_events (
 event_key VARCHAR(200) PRIMARY KEY, term_id VARCHAR(64) NOT NULL, course_id BIGINT NOT NULL,
 canvas_event_id BIGINT NOT NULL, fingerprint VARCHAR(64) NOT NULL,
 synced_at TIMESTAMP NOT NULL DEFAULT CURRENT_TIMESTAMP
);
CREATE INDEX idx_canvas_events_term ON canvas_calendar_events(term_id);

CREATE TABLE canvas_sync_runs (
 id BIGINT AUTO_INCREMENT PRIMARY KEY, kind VARCHAR(20) NOT NULL, actor VARCHAR(255) NOT NULL,
 started_at TIMESTAMP NOT NULL, finished_at TIMESTAMP NOT NULL, success BOOLEAN NOT NULL, summary VARCHAR(2000) NOT NULL
);
CREATE INDEX idx_canvas_runs_kind ON canvas_sync_runs(kind,id);
