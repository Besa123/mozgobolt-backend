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

CREATE INDEX IF NOT EXISTS vehicles_company_id_active_id_idx
    ON vehicles (company_id, id)
    WHERE archived_at IS NULL;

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
    DELETE FROM vehicle_locations
    WHERE vendor_user_id = OLD.id
      AND assignment_id IS NOT NULL;

    UPDATE vehicle_locations
    SET vendor_user_id = NULL
    WHERE vendor_user_id = OLD.id
      AND assignment_id IS NULL;

    RETURN OLD;
END;
$$;
CREATE TRIGGER users_vehicle_locations_cleanup
BEFORE DELETE ON users
FOR EACH ROW
EXECUTE FUNCTION cleanup_vehicle_locations_for_user_delete();
