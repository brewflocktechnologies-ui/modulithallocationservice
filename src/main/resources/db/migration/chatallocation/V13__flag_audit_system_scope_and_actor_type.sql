-- FLAG-5 / SEC-5: every flag change is audited, including the system-wide flags that are changed by SQL only
-- (kill switch, system mode, tenant allowlist), and every row says what kind of actor made it.

-- API for changes made through API-8 and API-9 (the caller is in actor_id), SQL for changes made directly in the database.
ALTER TABLE allocation_flag_audit
    ADD COLUMN actor_type VARCHAR(10) NOT NULL DEFAULT 'API' CHECK (actor_type IN ('API', 'SQL'));

-- A system-wide flag belongs to no tenant: its audit rows carry scope_type SYSTEM and no tenant. Every read of this table
-- by the module names a tenant, so these rows are never visible to a tenant.
ALTER TABLE allocation_flag_audit ALTER COLUMN tenant_id DROP NOT NULL;
ALTER TABLE allocation_flag_audit
    ADD CONSTRAINT ck_flag_audit_system_scope CHECK ((scope_type = 'SYSTEM') = (tenant_id IS NULL));

-- Written by the database itself, so a change made with psql, a migration or any tool is recorded whatever the application
-- knows about it. The operator is the session user; an operator who wants to be named sets it first:
--   SET allocation.actor = 'alice';
CREATE FUNCTION allocation_audit_system_flag() RETURNS trigger AS $$
DECLARE
    actor TEXT := coalesce(nullif(current_setting('allocation.actor', true), ''), session_user);
BEGIN
    IF TG_OP = 'DELETE' THEN
        INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id, old_value, new_value, actor_id, actor_type)
        VALUES (NULL, OLD.flag_key, 'SYSTEM', 0, OLD.flag_value, NULL, actor, 'SQL');
    ELSIF TG_OP = 'INSERT' THEN
        INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id, old_value, new_value, actor_id, actor_type)
        VALUES (NULL, NEW.flag_key, 'SYSTEM', 0, NULL, NEW.flag_value, actor, 'SQL');
    ELSIF NEW.flag_value IS DISTINCT FROM OLD.flag_value THEN
        INSERT INTO allocation_flag_audit (tenant_id, flag_key, scope_type, scope_id, old_value, new_value, actor_id, actor_type)
        VALUES (NULL, NEW.flag_key, 'SYSTEM', 0, OLD.flag_value, NEW.flag_value, actor, 'SQL');
    END IF;
    RETURN NULL;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER allocation_system_flag_audit
    AFTER INSERT OR UPDATE OR DELETE ON allocation_system_flag
    FOR EACH ROW EXECUTE FUNCTION allocation_audit_system_flag();
