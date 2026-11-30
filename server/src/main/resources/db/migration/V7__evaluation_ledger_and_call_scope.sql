CREATE TABLE eval_run (
 id VARCHAR(36) PRIMARY KEY, owner_user_id VARCHAR(36) NOT NULL, request_id VARCHAR(80) NOT NULL,
 request_hash VARCHAR(64) NOT NULL, release_id VARCHAR(36) NOT NULL,
 manifest_hash VARCHAR(64) NOT NULL, plan_hash VARCHAR(64) NOT NULL, plan_payload MEDIUMTEXT NOT NULL,
 state VARCHAR(30) NOT NULL, execution_token VARCHAR(36), lease_until BIGINT NOT NULL DEFAULT 0,
 llm_limit INT NOT NULL, asr_limit INT NOT NULL, llm_calls INT NOT NULL DEFAULT 0, asr_calls INT NOT NULL DEFAULT 0,
 created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
 UNIQUE(owner_user_id,request_id), UNIQUE(id,release_id), UNIQUE(id,owner_user_id),
 FOREIGN KEY (owner_user_id) REFERENCES app_user(id), FOREIGN KEY (release_id) REFERENCES dataset_release(id),
 CHECK (state IN ('CREATED','RUNNING','WAITING','COMPLETED','INCOMPLETE','CANCELLED')),
 CHECK (llm_limit BETWEEN 1 AND 48 AND asr_limit BETWEEN 0 AND 10),
 CHECK (llm_calls BETWEEN 0 AND llm_limit AND asr_calls BETWEEN 0 AND asr_limit)
);
CREATE TABLE eval_unit (
 id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36) NOT NULL, release_id VARCHAR(36) NOT NULL,
 feedback_id VARCHAR(36) NOT NULL, case_id VARCHAR(100) NOT NULL,
 candidate_id VARCHAR(60) NOT NULL, repetition INT NOT NULL, stage VARCHAR(20) NOT NULL,
 input_hash VARCHAR(64) NOT NULL, case_payload MEDIUMTEXT NOT NULL,
 state VARCHAR(30) NOT NULL, current_attempt_id VARCHAR(36),
 result_payload MEDIUMTEXT, error_code VARCHAR(60), created_at BIGINT NOT NULL, updated_at BIGINT NOT NULL,
 UNIQUE(run_id,case_id,candidate_id,repetition,stage), UNIQUE(id,run_id),
 FOREIGN KEY (run_id,release_id) REFERENCES eval_run(id,release_id),
 FOREIGN KEY (release_id,feedback_id) REFERENCES dataset_item(release_id,feedback_id),
 CHECK (repetition BETWEEN 1 AND 2), CHECK (stage IN ('ASR','DIAGNOSE')),
 CHECK (state IN ('PENDING','RUNNING','WAITING','SUCCEEDED','FAILED','UNKNOWN','BLOCKED_BUDGET','SKIPPED'))
);
CREATE TABLE eval_attempt (
 id VARCHAR(36) PRIMARY KEY, unit_id VARCHAR(36) NOT NULL, run_id VARCHAR(36) NOT NULL,
 attempt_number INT NOT NULL, execution_token VARCHAR(36) NOT NULL, state VARCHAR(30) NOT NULL,
 started_at BIGINT NOT NULL, finished_at BIGINT, error_code VARCHAR(60),
 UNIQUE(unit_id,attempt_number), UNIQUE(id,unit_id,run_id),
 FOREIGN KEY (unit_id,run_id) REFERENCES eval_unit(id,run_id),
 CHECK (attempt_number>0),
 CHECK (state IN ('RUNNING','SUCCEEDED','FAILED','UNKNOWN','WAITING','BLOCKED_BUDGET','SKIPPED'))
);
ALTER TABLE eval_unit ADD CONSTRAINT eval_current_attempt FOREIGN KEY(current_attempt_id,id,run_id) REFERENCES eval_attempt(id,unit_id,run_id);

ALTER TABLE provider_call MODIFY COLUMN job_id VARCHAR(36) NULL;
ALTER TABLE provider_call ADD COLUMN scope VARCHAR(30);
ALTER TABLE provider_call ADD COLUMN budget_user_id VARCHAR(36);
ALTER TABLE provider_call ADD COLUMN eval_run_id VARCHAR(36);
ALTER TABLE provider_call ADD COLUMN eval_unit_id VARCHAR(36);
ALTER TABLE provider_call ADD COLUMN eval_attempt_id VARCHAR(36);
ALTER TABLE provider_call ADD COLUMN request_seq INT;
ALTER TABLE provider_call ADD COLUMN request_hash VARCHAR(64);
ALTER TABLE provider_call ADD COLUMN legacy_origin VARCHAR(200);
ALTER TABLE provider_call ADD COLUMN migration_source VARCHAR(40);

UPDATE provider_call SET scope='TRAINING',budget_user_id=(SELECT j.user_id FROM job j WHERE j.id=provider_call.job_id)
 WHERE EXISTS (SELECT 1 FROM job j JOIN app_user u ON u.id=j.user_id
 JOIN training_session s ON s.id=j.session_id AND s.user_id=j.user_id
 JOIN training_turn t ON t.id=j.turn_id AND t.session_id=s.id WHERE j.id=provider_call.job_id);
UPDATE provider_call SET legacy_origin=job_id,migration_source='V7_UNPROVEN_JOB',job_id=NULL,scope='LEGACY_UNKNOWN' WHERE scope IS NULL;
ALTER TABLE provider_call MODIFY COLUMN scope VARCHAR(30) NOT NULL;
CREATE UNIQUE INDEX job_owner_reference ON job(id,user_id);
ALTER TABLE provider_call ADD CONSTRAINT call_training_owner FOREIGN KEY(job_id,budget_user_id) REFERENCES job(id,user_id);
ALTER TABLE provider_call ADD CONSTRAINT call_budget_owner FOREIGN KEY(budget_user_id) REFERENCES app_user(id);
ALTER TABLE provider_call ADD CONSTRAINT call_eval_lineage FOREIGN KEY(eval_attempt_id,eval_unit_id,eval_run_id) REFERENCES eval_attempt(id,unit_id,run_id);
ALTER TABLE provider_call ADD CONSTRAINT call_eval_owner FOREIGN KEY(eval_run_id,budget_user_id) REFERENCES eval_run(id,owner_user_id);
CREATE UNIQUE INDEX call_attempt_sequence ON provider_call(eval_attempt_id,request_seq);
CREATE INDEX call_eval_run ON provider_call(eval_run_id,started_at);
ALTER TABLE provider_call ADD CONSTRAINT call_source_shape CHECK (
 (scope='TRAINING' AND job_id IS NOT NULL AND budget_user_id IS NOT NULL
   AND eval_run_id IS NULL AND eval_unit_id IS NULL AND eval_attempt_id IS NULL AND legacy_origin IS NULL)
 OR (scope='EVALUATION' AND job_id IS NULL AND budget_user_id IS NOT NULL
   AND eval_run_id IS NOT NULL AND eval_unit_id IS NOT NULL AND eval_attempt_id IS NOT NULL
   AND request_seq IS NOT NULL AND request_seq BETWEEN 1 AND 2 AND request_hash IS NOT NULL AND legacy_origin IS NULL)
 OR (scope='LEGACY_UNKNOWN' AND job_id IS NULL AND budget_user_id IS NULL
   AND eval_run_id IS NULL AND eval_unit_id IS NULL AND eval_attempt_id IS NULL
   AND legacy_origin IS NOT NULL AND migration_source IS NOT NULL AND migration_source='V7_UNPROVEN_JOB')
);
