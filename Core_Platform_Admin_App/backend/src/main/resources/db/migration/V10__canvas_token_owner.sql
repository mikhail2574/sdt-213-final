-- The Core account of the Canvas token's owner, for each course the owner is enrolled in. A personal
-- (for example student) token then shows that person's own Canvas work without a course group.
ALTER TABLE canvas_courses ADD COLUMN token_user_id BIGINT NULL;
ALTER TABLE canvas_courses ADD CONSTRAINT fk_canvas_courses_token_user FOREIGN KEY(token_user_id) REFERENCES users(id) ON DELETE SET NULL;
