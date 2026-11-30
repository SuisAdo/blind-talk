ALTER TABLE eval_run ADD COLUMN revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE eval_run ADD COLUMN report_generation BIGINT NOT NULL DEFAULT 0;
ALTER TABLE eval_unit ADD COLUMN next_run BIGINT NOT NULL DEFAULT 0;
ALTER TABLE eval_unit ADD COLUMN auto_retries INT NOT NULL DEFAULT 0;
ALTER TABLE eval_unit ADD COLUMN pending_reason VARCHAR(60) NOT NULL DEFAULT 'FIRST';
ALTER TABLE eval_unit ADD CONSTRAINT eval_auto_retries CHECK(auto_retries BETWEEN 0 AND 1);
ALTER TABLE eval_attempt ADD COLUMN reason VARCHAR(60) NOT NULL DEFAULT 'FIRST';
CREATE TABLE call_observation (
 id VARCHAR(36) PRIMARY KEY, call_id VARCHAR(36) NOT NULL, observation_hash VARCHAR(64) NOT NULL,
 result VARCHAR(20) NOT NULL, http_status INT, response_hash VARCHAR(64), elapsed_ms BIGINT NOT NULL,
 late BOOLEAN NOT NULL, conflicting BOOLEAN NOT NULL, observed_at BIGINT NOT NULL,
 UNIQUE(call_id,observation_hash), FOREIGN KEY(call_id) REFERENCES provider_call(id),
 CHECK(result IN ('SUCCESS','FAILED','UNKNOWN')), CHECK(elapsed_ms>=0)
);
CREATE TABLE eval_retry_request (
 id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36) NOT NULL, unit_id VARCHAR(36) NOT NULL,
 owner_user_id VARCHAR(36) NOT NULL, request_id VARCHAR(80) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 expected_attempt_id VARCHAR(36) NOT NULL, from_state VARCHAR(30) NOT NULL, reason VARCHAR(500) NOT NULL, created_at BIGINT NOT NULL,
 UNIQUE(run_id,request_id), FOREIGN KEY(run_id,owner_user_id) REFERENCES eval_run(id,owner_user_id),
 FOREIGN KEY(expected_attempt_id,unit_id,run_id) REFERENCES eval_attempt(id,unit_id,run_id),
 CHECK(from_state IN ('UNKNOWN','FAILED'))
);
CREATE TABLE eval_report (
 id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36) NOT NULL, owner_user_id VARCHAR(36) NOT NULL,
 request_id VARCHAR(80) NOT NULL, generation BIGINT NOT NULL, cutoff_revision BIGINT NOT NULL,
 report_hash VARCHAR(64) NOT NULL, payload MEDIUMTEXT NOT NULL, created_at BIGINT NOT NULL,
 export_state VARCHAR(20) NOT NULL DEFAULT 'PENDING', exported_at BIGINT, export_error VARCHAR(100),
 UNIQUE(run_id,request_id), UNIQUE(run_id,generation),
 FOREIGN KEY(run_id,owner_user_id) REFERENCES eval_run(id,owner_user_id),
 CHECK(export_state IN ('PENDING','EXPORTED','FAILED'))
);
