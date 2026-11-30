CREATE TABLE app_user (id VARCHAR(36) PRIMARY KEY, username VARCHAR(60) NOT NULL UNIQUE, password_hash VARCHAR(100) NOT NULL);
CREATE TABLE access_token (token_hash VARCHAR(64) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, expires_at BIGINT NOT NULL);
CREATE TABLE question (id VARCHAR(60) PRIMARY KEY, title VARCHAR(200) NOT NULL, category VARCHAR(40) NOT NULL, payload TEXT NOT NULL);
CREATE TABLE training_session (
 id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, question_id VARCHAR(60) NOT NULL,
 status VARCHAR(30) NOT NULL, current_turn VARCHAR(36) NOT NULL, version BIGINT NOT NULL DEFAULT 0,
 review_id VARCHAR(36), created_at BIGINT NOT NULL
);
CREATE INDEX session_owner ON training_session(user_id, created_at);
CREATE TABLE training_turn (
 id VARCHAR(36) PRIMARY KEY, session_id VARCHAR(36) NOT NULL, turn_number INT NOT NULL,
 kind VARCHAR(20) NOT NULL, prompt_id VARCHAR(60) NOT NULL, prompt_text TEXT NOT NULL,
 reference_text TEXT NOT NULL, answer_text TEXT, audio_id VARCHAR(36), transcript TEXT, diagnosis TEXT,
 created_at BIGINT NOT NULL, UNIQUE(session_id, turn_number)
);
CREATE TABLE audio_file (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, object_key VARCHAR(160) NOT NULL,
 content_type VARCHAR(80) NOT NULL, size_bytes BIGINT NOT NULL, created_at BIGINT NOT NULL);
CREATE TABLE job (
 id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL, session_id VARCHAR(36) NOT NULL, turn_id VARCHAR(36) NOT NULL UNIQUE,
 request_id VARCHAR(80) NOT NULL, request_hash VARCHAR(64) NOT NULL, stage VARCHAR(20) NOT NULL,
 state VARCHAR(20) NOT NULL, attempts INT NOT NULL DEFAULT 0, retry_generation INT NOT NULL DEFAULT 0,
 lease_token VARCHAR(36), lease_until BIGINT NOT NULL DEFAULT 0, next_run BIGINT NOT NULL DEFAULT 0,
 last_error VARCHAR(500), created_at BIGINT NOT NULL, started_at BIGINT, finished_at BIGINT,
 asr_ms BIGINT NOT NULL DEFAULT 0, diagnosis_ms BIGINT NOT NULL DEFAULT 0,
 UNIQUE(user_id, request_id)
);
CREATE INDEX job_ready ON job(state, stage, next_run, lease_until);
CREATE TABLE outbox (id VARCHAR(36) PRIMARY KEY, job_id VARCHAR(36) NOT NULL, stage VARCHAR(20) NOT NULL,
 sent_at BIGINT, created_at BIGINT NOT NULL);
CREATE INDEX outbox_pending ON outbox(sent_at, created_at);
CREATE TABLE review_task (id VARCHAR(36) PRIMARY KEY, user_id VARCHAR(36) NOT NULL,
 source_session VARCHAR(36) NOT NULL UNIQUE, question_id VARCHAR(60) NOT NULL, due_date VARCHAR(10) NOT NULL,
 state VARCHAR(20) NOT NULL, active_session VARCHAR(36), completed_session VARCHAR(36));
CREATE INDEX review_due ON review_task(user_id, state, due_date);
CREATE TABLE daily_usage (user_id VARCHAR(36) NOT NULL, usage_date VARCHAR(10) NOT NULL,
 calls INT NOT NULL DEFAULT 0, PRIMARY KEY(user_id, usage_date));
CREATE TABLE provider_call (id VARCHAR(36) PRIMARY KEY, job_id VARCHAR(36) NOT NULL, provider VARCHAR(20) NOT NULL,
 started_at BIGINT NOT NULL, elapsed_ms BIGINT, result VARCHAR(20));
