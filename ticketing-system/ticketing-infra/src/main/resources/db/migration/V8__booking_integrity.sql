ALTER TABLE booking
    MODIFY status ENUM('PENDING','CONFIRMED','CANCELLED','FAILED') NOT NULL DEFAULT 'PENDING',
    ADD COLUMN event_id BIGINT NULL;

UPDATE booking b JOIN seat_grade g ON g.id=b.seat_grade_id
SET b.event_id=g.event_id;

-- One live booking per user and event, including different grades.
ALTER TABLE seat_grade ADD UNIQUE KEY uq_grade_event (id,event_id);
ALTER TABLE booking
    MODIFY event_id BIGINT NOT NULL,
    ADD CONSTRAINT fk_booking_grade_event FOREIGN KEY (seat_grade_id,event_id) REFERENCES seat_grade(id,event_id),
    ADD COLUMN active_event_id BIGINT GENERATED ALWAYS AS
        (IF(status IN ('PENDING','CONFIRMED'),event_id,NULL)) STORED,
    ADD UNIQUE KEY uq_live_booking (user_id,active_event_id);
