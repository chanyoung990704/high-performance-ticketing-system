CREATE TABLE command_receipt (
    request_id VARCHAR(36) PRIMARY KEY,
    user_id BIGINT NOT NULL,
    event_id BIGINT NOT NULL,
    grade_id BIGINT NOT NULL,
    status VARCHAR(16) NOT NULL,
    booking_id BIGINT UNIQUE,
    FOREIGN KEY (booking_id) REFERENCES booking(id)
);
