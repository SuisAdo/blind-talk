ALTER TABLE training_feedback ADD COLUMN review_revision BIGINT NOT NULL DEFAULT 0;
ALTER TABLE training_feedback ADD COLUMN permission_revision BIGINT NOT NULL DEFAULT 0;
UPDATE training_feedback SET permission_revision=(SELECT COUNT(*) FROM feedback_event e WHERE e.feedback_id=training_feedback.id AND e.event_type='EVALUATION_PERMISSION');
UPDATE training_feedback SET review_revision=COALESCE((SELECT MAX(r.revision) FROM feedback_review r WHERE r.feedback_id=training_feedback.id),0);
ALTER TABLE feedback_review ADD COLUMN request_id VARCHAR(80);
ALTER TABLE feedback_review ADD COLUMN request_hash VARCHAR(64);
CREATE UNIQUE INDEX review_request ON feedback_review(feedback_id,request_id);
CREATE TABLE dataset_release (
 id VARCHAR(36) PRIMARY KEY, owner_id VARCHAR(36) NOT NULL, dataset_key VARCHAR(80) NOT NULL,
 version_name VARCHAR(80) NOT NULL, request_hash VARCHAR(64) NOT NULL,
 manifest_hash VARCHAR(64) NOT NULL, manifest_payload MEDIUMTEXT NOT NULL,
 state VARCHAR(20) NOT NULL, created_at BIGINT NOT NULL, published_at BIGINT,
 UNIQUE(owner_id,dataset_key,version_name), FOREIGN KEY (owner_id) REFERENCES app_user(id),
 CHECK (state IN ('PUBLISHING','PUBLISHED'))
);
CREATE TABLE dataset_item (
 release_id VARCHAR(36) NOT NULL, feedback_id VARCHAR(36) NOT NULL,
 review_revision BIGINT NOT NULL, permission_revision BIGINT NOT NULL,
 source_hash VARCHAR(64) NOT NULL, input_hash VARCHAR(64) NOT NULL,
 group_key VARCHAR(64) NOT NULL, split_name VARCHAR(20) NOT NULL,
 PRIMARY KEY(release_id,feedback_id),
 FOREIGN KEY (release_id) REFERENCES dataset_release(id),
 FOREIGN KEY (feedback_id,review_revision) REFERENCES feedback_review(feedback_id,revision)
);
CREATE INDEX dataset_feedback ON dataset_item(feedback_id);
CREATE TABLE dataset_withdrawal (
 id VARCHAR(36) PRIMARY KEY, release_id VARCHAR(36) NOT NULL, feedback_id VARCHAR(36) NOT NULL,
 permission_revision BIGINT NOT NULL, reason VARCHAR(100) NOT NULL, created_at BIGINT NOT NULL,
 UNIQUE(release_id,feedback_id,permission_revision),
 FOREIGN KEY (release_id,feedback_id) REFERENCES dataset_item(release_id,feedback_id)
);
