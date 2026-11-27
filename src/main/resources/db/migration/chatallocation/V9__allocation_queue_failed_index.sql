-- Found by the query-plan test (INV-11): the admin retry of dead-lettered rows (API-7) read the whole queue table because
-- nothing indexed FAILED rows. There are normally very few of them, so the partial index is tiny.
CREATE INDEX idx_queue_failed ON allocation_queue (tenant_id, inbox_id)
    WHERE status = 'FAILED';
