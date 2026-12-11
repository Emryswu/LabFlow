-- The compensation scan completes confirmed reservations whose slot is over:
-- status in (APPROVED, PAID) and end_time <= now. Without this index the scan
-- reads every reservation in those statuses, which is the history it is meant to drain.
create index idx_reservation_status_end_time
    on equipment_reservations(status, end_time);
