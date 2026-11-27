-- SEC-5: who made a change. NULL for the engine's own work (queue dispatcher) and for callers that did not say.
ALTER TABLE allocation_audit ADD COLUMN actor_id VARCHAR(100);

-- FLAG-5, FLAG-6: any change to configuration bumps one version number; every instance polls it every couple of seconds and
-- drops its cached flags when it moved, so a change made on one instance (or by SQL, like the kill switch) reaches the
-- others without waiting for the cache TTL.
CREATE TABLE allocation_config_version (
    id      SMALLINT PRIMARY KEY CHECK (id = 1),
    version BIGINT NOT NULL
);
INSERT INTO allocation_config_version (id, version) VALUES (1, 0);

CREATE FUNCTION allocation_bump_config_version() RETURNS trigger AS $$
BEGIN
    UPDATE allocation_config_version SET version = version + 1 WHERE id = 1;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER allocation_policy_version
    AFTER INSERT OR UPDATE OR DELETE ON allocation_policy
    FOR EACH STATEMENT EXECUTE FUNCTION allocation_bump_config_version();

CREATE TRIGGER allocation_system_flag_version
    AFTER INSERT OR UPDATE OR DELETE ON allocation_system_flag
    FOR EACH STATEMENT EXECUTE FUNCTION allocation_bump_config_version();

CREATE TRIGGER allocation_agent_capacity_version
    AFTER INSERT OR UPDATE OR DELETE ON allocation_agent_capacity
    FOR EACH STATEMENT EXECUTE FUNCTION allocation_bump_config_version();
