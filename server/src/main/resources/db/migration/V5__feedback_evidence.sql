CREATE TABLE training_feedback (
 id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL,
 session_id VARCHAR(36) NOT NULL, turn_id VARCHAR(36) NOT NULL,
 request_id VARCHAR(80) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 type VARCHAR(40) NOT NULL, target_hash VARCHAR(64) NOT NULL,
 span_start INT, span_end INT, quote_text TEXT, checkpoint VARCHAR(200),
 suggestion VARCHAR(1000), comment_text VARCHAR(1000),
 evaluation_permission BOOLEAN NOT NULL DEFAULT FALSE,
 version BIGINT NOT NULL DEFAULT 0, review_state VARCHAR(30) NOT NULL DEFAULT 'PENDING',
 created_at BIGINT NOT NULL,
 UNIQUE(user_id,request_id),
 FOREIGN KEY (user_id) REFERENCES app_user(id),
 FOREIGN KEY (session_id) REFERENCES training_session(id),
 FOREIGN KEY (turn_id) REFERENCES training_turn(id),
 CHECK (type IN ('TRANSCRIPT_ERROR','DIAGNOSIS_DISPUTE','REPEATED_FOLLOWUP'))
);
CREATE INDEX feedback_owner_page ON training_feedback(user_id,created_at,id);
CREATE INDEX feedback_session ON training_feedback(session_id,turn_id,created_at,id);
CREATE TABLE feedback_snapshot (
 feedback_id VARCHAR(36) PRIMARY KEY, schema_version VARCHAR(40) NOT NULL,
 source_hash VARCHAR(64) NOT NULL, payload MEDIUMTEXT NOT NULL,
 FOREIGN KEY (feedback_id) REFERENCES training_feedback(id)
);
CREATE TABLE feedback_event (
 id VARCHAR(36) PRIMARY KEY, feedback_id VARCHAR(36) NOT NULL, actor_id VARCHAR(36) NOT NULL,
 event_type VARCHAR(40) NOT NULL, from_version BIGINT, to_version BIGINT NOT NULL,
 payload TEXT NOT NULL, created_at BIGINT NOT NULL,
 UNIQUE(feedback_id,to_version),
 FOREIGN KEY (feedback_id) REFERENCES training_feedback(id)
);
CREATE TABLE feedback_review (
 id VARCHAR(36) PRIMARY KEY, feedback_id VARCHAR(36) NOT NULL, revision BIGINT NOT NULL,
 reviewer_alias VARCHAR(100) NOT NULL, conclusion VARCHAR(30) NOT NULL,
 label_status VARCHAR(30) NOT NULL, payload MEDIUMTEXT NOT NULL, created_at BIGINT NOT NULL,
 UNIQUE(feedback_id,revision), FOREIGN KEY (feedback_id) REFERENCES training_feedback(id)
);
