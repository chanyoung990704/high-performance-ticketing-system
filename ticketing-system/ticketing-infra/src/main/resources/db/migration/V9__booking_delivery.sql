ALTER TABLE booking
    ADD COLUMN request_key VARCHAR(64) CHARACTER SET ascii COLLATE ascii_bin,
    ADD UNIQUE KEY uq_booking_request(user_id, request_key);

ALTER TABLE outbox_event
    ADD COLUMN attempts INT NOT NULL DEFAULT 0,
    ADD COLUMN next_attempt_at DATETIME(6),
    ADD INDEX ix_relay_due(status, next_attempt_at, id);

CREATE TABLE booking_inbox (
    message_id VARCHAR(64) PRIMARY KEY,
    booking_id BIGINT NOT NULL,
    processed_at DATETIME(6) NOT NULL,
    FOREIGN KEY (booking_id) REFERENCES booking(id)
);
