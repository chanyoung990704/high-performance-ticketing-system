package com.ticketing.api.first;

import java.util.UUID;

public record ReservationCommand(UUID requestId, long userId, long eventId, long gradeId) {}
