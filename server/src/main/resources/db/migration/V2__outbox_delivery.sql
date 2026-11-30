ALTER TABLE outbox ADD COLUMN delivery_token VARCHAR(36);
ALTER TABLE outbox ADD COLUMN delivery_until BIGINT NOT NULL DEFAULT 0;
ALTER TABLE outbox ADD COLUMN attempts INT NOT NULL DEFAULT 0;
ALTER TABLE outbox ADD COLUMN next_attempt BIGINT NOT NULL DEFAULT 0;
ALTER TABLE outbox ADD COLUMN last_error VARCHAR(500);
CREATE INDEX outbox_delivery ON outbox(sent_at, next_attempt, delivery_until);
