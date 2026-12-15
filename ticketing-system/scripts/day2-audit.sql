-- Run on the fresh schema created by scripts/day2.sh load, after the consumers drain.
SELECT status, COUNT(*) AS bookings FROM booking GROUP BY status;
SELECT COUNT(DISTINCT user_id) AS users, COUNT(DISTINCT request_key) AS request_keys FROM booking;
SELECT total_count, remain_count FROM seat_grade;
SELECT status, attempts, COUNT(*) AS events FROM outbox_event GROUP BY status, attempts;
SELECT COUNT(*) AS inbox, COUNT(DISTINCT booking_id) AS distinct_bookings FROM booking_inbox;
SELECT COUNT(*) AS missing_or_unmatched
FROM booking b
LEFT JOIN outbox_event o ON b.id = o.aggregate_id AND o.aggregate_type = 'BOOKING'
LEFT JOIN booking_inbox i ON i.booking_id = b.id
    AND i.message_id = JSON_UNQUOTE(JSON_EXTRACT(o.payload, '$.messageId'))
WHERE i.booking_id IS NULL OR o.status <> 'SENT';
