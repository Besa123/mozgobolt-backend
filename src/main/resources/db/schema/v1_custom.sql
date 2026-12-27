-- PostgreSQL-native schema customizations kept in sync with V1__init_schema.sql.

CREATE UNIQUE INDEX IF NOT EXISTS users_email_lower_unique
    ON users (lower(email) COLLATE "C");

ALTER TABLE users SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

CREATE INDEX IF NOT EXISTS refresh_tokens_active_user_family_idx
    ON refresh_tokens (user_id, family_id)
    WHERE is_revoked = FALSE;

CREATE INDEX IF NOT EXISTS user_mfa_recovery_codes_unused_user_idx
    ON user_mfa_recovery_codes (user_id)
    WHERE used_at IS NULL;

CREATE INDEX IF NOT EXISTS vehicles_company_id_active_id_idx
    ON vehicles (company_id, id)
    WHERE archived_at IS NULL;

ALTER TABLE company_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE company_memberships FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS company_memberships_tenant_isolation ON company_memberships;
CREATE POLICY company_memberships_tenant_isolation ON company_memberships
    USING (
        current_setting('app.rls_scope', true) = 'system'
        OR CASE
            WHEN current_setting('app.rls_scope', true) = 'company'
                THEN company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT
            ELSE false
        END
    )
    WITH CHECK (
        current_setting('app.rls_scope', true) = 'system'
        OR CASE
            WHEN current_setting('app.rls_scope', true) = 'company'
                THEN company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT
            ELSE false
        END
    );

ALTER TABLE vehicles ENABLE ROW LEVEL SECURITY;
ALTER TABLE vehicles FORCE ROW LEVEL SECURITY;
DROP POLICY IF EXISTS vehicles_tenant_isolation ON vehicles;
CREATE POLICY vehicles_tenant_isolation ON vehicles
    USING (
        current_setting('app.rls_scope', true) = 'system'
        OR CASE
            WHEN current_setting('app.rls_scope', true) = 'company'
                THEN company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT
            ELSE false
        END
    )
    WITH CHECK (
        current_setting('app.rls_scope', true) = 'system'
        OR CASE
            WHEN current_setting('app.rls_scope', true) = 'company'
                THEN company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT
            ELSE false
        END
    );

ALTER TABLE user_email_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
ALTER TABLE user_email_outbox ALTER COLUMN encrypted_token SET STORAGE EXTERNAL;

ALTER TABLE vehicle_assignments SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
CREATE STATISTICS IF NOT EXISTS vehicle_assignments_vehicle_vendor_ended_stats
    ON vehicle_id, vendor_user_id, ended_at FROM vehicle_assignments;

CREATE UNIQUE INDEX IF NOT EXISTS vehicle_locations_assignment_id_location_sequence_unique
    ON vehicle_locations (assignment_id, location_sequence, received_at)
    WHERE (vehicle_locations.assignment_id IS NOT NULL) AND (vehicle_locations.location_sequence > 0);
CREATE INDEX IF NOT EXISTS vehicle_locations_unassigned_recorded_at_idx
    ON vehicle_locations (recorded_at)
    WHERE vehicle_locations.assignment_id IS NULL;
CREATE INDEX IF NOT EXISTS vehicle_locations_received_at_brin_idx
    ON vehicle_locations USING brin (received_at timestamptz_minmax_multi_ops)
    WITH (pages_per_range = 32, autosummarize = on);

ALTER TABLE vehicle_location_history_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

ALTER TABLE device_installations ALTER COLUMN installation_id SET STORAGE EXTERNAL;

ALTER TABLE proximity_notifications SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
CREATE STATISTICS IF NOT EXISTS proximity_notifications_buyer_saved_vehicle_stats
    ON buyer_user_id, saved_location_id, vehicle_id FROM proximity_notifications;

ALTER TABLE sync_hint_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

ALTER TABLE media_deletion_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

CREATE OR REPLACE FUNCTION ensure_vehicle_locations_partition_for(target_ts TIMESTAMPTZ)
RETURNS TEXT
LANGUAGE plpgsql
AS $$
DECLARE
    week_start_utc TIMESTAMP;
    week_end_utc TIMESTAMP;
    partition_name TEXT;
BEGIN
    week_start_utc := date_trunc('week', target_ts AT TIME ZONE 'UTC');
    week_end_utc := week_start_utc + INTERVAL '7 days';
    partition_name := 'vehicle_locations_p_' || to_char(week_start_utc, 'YYYYMMDD');

    PERFORM pg_advisory_xact_lock(hashtext('vehicle_locations_partition'), hashtext(partition_name));

    EXECUTE format(
        'CREATE TABLE IF NOT EXISTS %I PARTITION OF vehicle_locations FOR VALUES FROM (%L) TO (%L)',
        partition_name,
        to_char(week_start_utc, 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
        to_char(week_end_utc, 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
    );

    RETURN partition_name;
END;
$$;

CREATE OR REPLACE FUNCTION ensure_vehicle_locations_partitions(
    anchor_ts TIMESTAMPTZ DEFAULT now(),
    weeks_back INT DEFAULT 10,
    weeks_ahead INT DEFAULT 4
)
RETURNS INT
LANGUAGE plpgsql
AS $$
DECLARE
    anchor_week_utc TIMESTAMP;
    target_week_utc TIMESTAMP;
    target_partition_name TEXT;
    created_count INT := 0;
    week_offset INT;
BEGIN
    IF weeks_back < 0 THEN
        RAISE EXCEPTION 'weeks_back must be non-negative, got %', weeks_back;
    END IF;
    IF weeks_ahead < 0 THEN
        RAISE EXCEPTION 'weeks_ahead must be non-negative, got %', weeks_ahead;
    END IF;

    anchor_week_utc := date_trunc('week', anchor_ts AT TIME ZONE 'UTC');

    FOR week_offset IN -weeks_back..weeks_ahead LOOP
        target_week_utc := anchor_week_utc + make_interval(weeks => week_offset);
        target_partition_name := 'vehicle_locations_p_' || to_char(target_week_utc, 'YYYYMMDD');
        IF to_regclass(format('%I', target_partition_name)) IS NULL THEN
            PERFORM ensure_vehicle_locations_partition_for(target_week_utc AT TIME ZONE 'UTC');
            created_count := created_count + 1;
        END IF;
    END LOOP;

    RETURN created_count;
END;
$$;

CREATE OR REPLACE FUNCTION list_expired_vehicle_locations_partitions(
    cutoff_ts TIMESTAMPTZ DEFAULT (now() - INTERVAL '35 days')
)
RETURNS TABLE (partition_name TEXT, upper_bound TIMESTAMPTZ, detach_pending BOOLEAN)
LANGUAGE sql
STABLE
AS $$
    SELECT
        child.relname::TEXT AS partition_name,
        substring(pg_get_expr(child.relpartbound, child.oid) FROM 'TO \(''([^'']+)''\)')::TIMESTAMPTZ AS upper_bound,
        inh.inhdetachpending AS detach_pending
    FROM pg_inherits AS inh
    INNER JOIN pg_class AS child ON child.oid = inh.inhrelid
    WHERE inh.inhparent = 'vehicle_locations'::regclass
      AND child.relispartition
      AND pg_get_expr(child.relpartbound, child.oid) ~ 'TO \(''[^'']+''\)'
      AND substring(pg_get_expr(child.relpartbound, child.oid) FROM 'TO \(''([^'']+)''\)')::TIMESTAMPTZ <= cutoff_ts
    ORDER BY inh.inhdetachpending DESC, upper_bound ASC, partition_name ASC;
$$;

SELECT ensure_vehicle_locations_partitions(now(), 10, 4);

CREATE OR REPLACE FUNCTION prevent_last_company_admin_user_delete()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF current_setting('app.rls_scope', true) IS DISTINCT FROM 'system' THEN
        RAISE EXCEPTION
            USING ERRCODE = '42501',
                  MESSAGE = 'DELETE FROM users requires app.rls_scope = ''system'' so last-company-admin checks cannot be bypassed by RLS';
    END IF;

    PERFORM company.id
    FROM companies AS company
    INNER JOIN company_memberships AS membership ON membership.company_id = company.id
    WHERE membership.user_id = OLD.id
      AND membership.role = 'ADMIN'
    ORDER BY company.id
    FOR UPDATE OF company;

    IF EXISTS (
        SELECT 1
        FROM company_memberships AS current_admin
        WHERE current_admin.user_id = OLD.id
          AND current_admin.role = 'ADMIN'
          AND NOT EXISTS (
              SELECT 1
              FROM company_memberships AS replacement_admin
              WHERE replacement_admin.company_id = current_admin.company_id
                AND replacement_admin.role = 'ADMIN'
                AND replacement_admin.user_id <> OLD.id
          )
    ) THEN
        RAISE EXCEPTION
            USING ERRCODE = '23514',
                  CONSTRAINT = 'users_last_company_admin_delete',
                  MESSAGE = 'Cannot delete a user who is the last company admin; promote another member first';
    END IF;

    RETURN OLD;
END;
$$;
CREATE TRIGGER users_last_company_admin_delete
BEFORE DELETE ON users
FOR EACH ROW
EXECUTE FUNCTION prevent_last_company_admin_user_delete();

CREATE OR REPLACE FUNCTION cleanup_vehicle_locations_for_user_delete()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    INSERT INTO user_location_erasure_queue (user_id)
    VALUES (OLD.id)
    ON CONFLICT (user_id) DO NOTHING;

    RETURN OLD;
END;
$$;
CREATE TRIGGER users_vehicle_locations_cleanup
AFTER DELETE ON users
FOR EACH ROW
EXECUTE FUNCTION cleanup_vehicle_locations_for_user_delete();

CREATE INDEX IF NOT EXISTS security_audit_log_occurred_at_brin_idx
    ON security_audit_log USING brin (occurred_at timestamptz_minmax_multi_ops)
    WITH (pages_per_range = 32, autosummarize = on);

CREATE OR REPLACE FUNCTION ensure_security_audit_log_partition_for(target_ts TIMESTAMPTZ)
RETURNS TEXT
LANGUAGE plpgsql
AS $$
DECLARE
    month_start_utc TIMESTAMP;
    month_end_utc TIMESTAMP;
    partition_name TEXT;
BEGIN
    month_start_utc := date_trunc('month', target_ts AT TIME ZONE 'UTC');
    month_end_utc := month_start_utc + INTERVAL '1 month';
    partition_name := 'security_audit_log_p_' || to_char(month_start_utc, 'YYYYMM');

    PERFORM pg_advisory_xact_lock(hashtext('security_audit_log_partition'), hashtext(partition_name));

    EXECUTE format(
        'CREATE TABLE IF NOT EXISTS %I PARTITION OF security_audit_log FOR VALUES FROM (%L) TO (%L)',
        partition_name,
        to_char(month_start_utc, 'YYYY-MM-DD"T"HH24:MI:SS"Z"'),
        to_char(month_end_utc, 'YYYY-MM-DD"T"HH24:MI:SS"Z"')
    );

    RETURN partition_name;
END;
$$;

CREATE OR REPLACE FUNCTION ensure_security_audit_log_partitions(
    anchor_ts TIMESTAMPTZ DEFAULT now(),
    months_back INT DEFAULT 1,
    months_ahead INT DEFAULT 3
)
RETURNS INT
LANGUAGE plpgsql
AS $$
DECLARE
    anchor_month_utc TIMESTAMP;
    target_month_utc TIMESTAMP;
    target_partition_name TEXT;
    created_count INT := 0;
    month_offset INT;
BEGIN
    IF months_back < 0 THEN
        RAISE EXCEPTION 'months_back must be non-negative, got %', months_back;
    END IF;
    IF months_ahead < 0 THEN
        RAISE EXCEPTION 'months_ahead must be non-negative, got %', months_ahead;
    END IF;

    anchor_month_utc := date_trunc('month', anchor_ts AT TIME ZONE 'UTC');

    FOR month_offset IN -months_back..months_ahead LOOP
        target_month_utc := anchor_month_utc + make_interval(months => month_offset);
        target_partition_name := 'security_audit_log_p_' || to_char(target_month_utc, 'YYYYMM');
        IF to_regclass(format('%I', target_partition_name)) IS NULL THEN
            PERFORM ensure_security_audit_log_partition_for(target_month_utc AT TIME ZONE 'UTC');
            created_count := created_count + 1;
        END IF;
    END LOOP;

    RETURN created_count;
END;
$$;

CREATE OR REPLACE FUNCTION list_expired_security_audit_log_partitions(
    cutoff_ts TIMESTAMPTZ DEFAULT (now() - INTERVAL '365 days')
)
RETURNS TABLE (partition_name TEXT, upper_bound TIMESTAMPTZ, detach_pending BOOLEAN)
LANGUAGE sql
STABLE
AS $$
    SELECT
        child.relname::TEXT AS partition_name,
        substring(pg_get_expr(child.relpartbound, child.oid) FROM 'TO \(''([^'']+)''\)')::TIMESTAMPTZ AS upper_bound,
        inh.inhdetachpending AS detach_pending
    FROM pg_inherits AS inh
    INNER JOIN pg_class AS child ON child.oid = inh.inhrelid
    WHERE inh.inhparent = 'security_audit_log'::regclass
      AND child.relispartition
      AND pg_get_expr(child.relpartbound, child.oid) ~ 'TO \(''[^'']+''\)'
      AND substring(pg_get_expr(child.relpartbound, child.oid) FROM 'TO \(''([^'']+)''\)')::TIMESTAMPTZ <= cutoff_ts
    ORDER BY inh.inhdetachpending DESC, upper_bound ASC, partition_name ASC;
$$;

SELECT ensure_security_audit_log_partitions(now(), 1, 3);

CREATE OR REPLACE FUNCTION prevent_security_audit_log_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION
        USING ERRCODE = '42501',
              MESSAGE = 'security_audit_log is append-only; UPDATE and DELETE are forbidden';
END;
$$;
CREATE TRIGGER security_audit_log_append_only
BEFORE UPDATE OR DELETE ON security_audit_log
FOR EACH ROW
EXECUTE FUNCTION prevent_security_audit_log_mutation();
