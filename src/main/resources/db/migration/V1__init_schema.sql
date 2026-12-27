-- Clean-slate PostgreSQL 18 schema (greenfield reset phase).

CREATE TABLE IF NOT EXISTS users (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    locked_until TIMESTAMPTZ NULL,
    failed_login_attempts INT DEFAULT 0 NOT NULL,
    phone_number_visible BOOLEAN DEFAULT FALSE NOT NULL,
    whatsapp_visible BOOLEAN DEFAULT FALSE NOT NULL,
    viber_visible BOOLEAN DEFAULT FALSE NOT NULL,
    messenger_visible BOOLEAN DEFAULT FALSE NOT NULL,
    is_email_verified BOOLEAN DEFAULT FALSE NOT NULL,
    version BIGINT DEFAULT 1 NOT NULL,
    email TEXT COLLATE "C" NOT NULL,
    "name" TEXT COLLATE "pg_c_utf8" NOT NULL,
    password_hash TEXT COLLATE "C" NOT NULL,
    "role" TEXT COLLATE "C" NOT NULL,
    phone_number TEXT COLLATE "C" NULL,
    whatsapp_number TEXT COLLATE "C" NULL,
    viber_number TEXT COLLATE "C" NULL,
    messenger_username TEXT COLLATE "C" NULL,
    processing_restriction_state TEXT COLLATE "C" DEFAULT 'NONE' NOT NULL,
    restricted_at TIMESTAMPTZ NULL,
    restriction_reason TEXT COLLATE "pg_c_utf8" NULL,
    totp_secret_encrypted TEXT COLLATE "C" NULL,
    totp_pending_secret_encrypted TEXT COLLATE "C" NULL,
    totp_enabled_at TIMESTAMPTZ NULL,
    last_used_totp_step BIGINT NULL,
    CONSTRAINT users_role_check CHECK ("role" IN ('BUYER', 'VENDOR')),
    CONSTRAINT users_processing_restriction_state_check CHECK (
        processing_restriction_state IN (
            'NONE',
            'RESTRICTED_ACCURACY',
            'RESTRICTED_UNLAWFUL_ALT',
            'RESTRICTED_LEGAL_CLAIM',
            'RESTRICTED_OBJECTION_PENDING'
        )
    ),
    CONSTRAINT users_failed_login_attempts_nonnegative_check CHECK (failed_login_attempts >= 0),
    CONSTRAINT users_version_positive_check CHECK (version >= 1),
    CONSTRAINT users_email_unique UNIQUE (email),
    CONSTRAINT users_email_length_check CHECK (char_length(email) <= 255),
    CONSTRAINT users_name_length_check CHECK (char_length("name") <= 100),
    CONSTRAINT users_password_hash_length_check CHECK (char_length(password_hash) <= 255),
    CONSTRAINT users_role_length_check CHECK (char_length("role") <= 20),
    CONSTRAINT users_phone_number_length_check CHECK (char_length(phone_number) <= 20),
    CONSTRAINT users_whatsapp_number_length_check CHECK (char_length(whatsapp_number) <= 20),
    CONSTRAINT users_viber_number_length_check CHECK (char_length(viber_number) <= 20),
    CONSTRAINT users_messenger_username_length_check CHECK (char_length(messenger_username) <= 50),
    CONSTRAINT users_processing_restriction_state_length_check
        CHECK (char_length(processing_restriction_state) <= 40),
    CONSTRAINT users_restriction_reason_length_check CHECK (char_length(restriction_reason) <= 500),
    CONSTRAINT users_totp_secret_encrypted_length_check CHECK (char_length(totp_secret_encrypted) <= 512),
    CONSTRAINT users_totp_pending_secret_encrypted_length_check
        CHECK (char_length(totp_pending_secret_encrypted) <= 512),
    CONSTRAINT users_totp_enabled_secret_check
        CHECK (totp_enabled_at IS NULL OR totp_secret_encrypted IS NOT NULL),
    CONSTRAINT users_last_used_totp_step_nonnegative_check
        CHECK (last_used_totp_step IS NULL OR last_used_totp_step >= 0)
);
CREATE UNIQUE INDEX users_email_lower_unique ON users (lower(email) COLLATE "C");
ALTER TABLE users SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

CREATE TABLE IF NOT EXISTS refresh_tokens (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    family_expires_at TIMESTAMPTZ NOT NULL,
    is_revoked BOOLEAN DEFAULT FALSE NOT NULL,
    rotated_at TIMESTAMPTZ NULL,
    rotated_to_token_id BIGINT NULL,
    token TEXT COLLATE "C" NOT NULL,
    family_id TEXT COLLATE "C" NOT NULL,
    dpop_jkt TEXT COLLATE "C" NULL,
    user_agent_summary TEXT COLLATE "C" NULL,
    last_used_at TIMESTAMPTZ DEFAULT now() NOT NULL,
    CONSTRAINT fk_refresh_tokens_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_refresh_tokens_rotated_to_token_id__id FOREIGN KEY (rotated_to_token_id)
        REFERENCES refresh_tokens(id) ON DELETE SET NULL ON UPDATE RESTRICT,
    CONSTRAINT refresh_tokens_family_expires_at_check CHECK (family_expires_at >= expires_at),
    CONSTRAINT refresh_tokens_rotated_to_check CHECK (rotated_to_token_id IS NULL OR rotated_at IS NOT NULL),
    CONSTRAINT refresh_tokens_token_unique UNIQUE (token),
    CONSTRAINT refresh_tokens_token_length_check CHECK (char_length(token) <= 64),
    CONSTRAINT refresh_tokens_family_id_length_check CHECK (char_length(family_id) <= 36),
    CONSTRAINT refresh_tokens_dpop_jkt_check
        CHECK (dpop_jkt IS NULL OR (char_length(dpop_jkt) <= 64 AND dpop_jkt ~ '^[A-Za-z0-9_-]{43}$')),
    CONSTRAINT refresh_tokens_user_agent_summary_check
        CHECK (
            user_agent_summary IS NULL OR (
                char_length(user_agent_summary) <= 120
                AND user_agent_summary !~ '[[:cntrl:]]'
            )
        )
);
CREATE INDEX refresh_tokens_user_id ON refresh_tokens (user_id);
CREATE INDEX refresh_tokens_family_id ON refresh_tokens (family_id);
CREATE INDEX refresh_tokens_family_expires_at ON refresh_tokens (family_expires_at);
CREATE INDEX IF NOT EXISTS refresh_tokens_active_user_family_idx
    ON refresh_tokens (user_id, family_id)
    WHERE is_revoked = FALSE;
CREATE INDEX IF NOT EXISTS refresh_tokens_rotated_to_token_id_idx
    ON refresh_tokens (rotated_to_token_id)
    WHERE rotated_to_token_id IS NOT NULL;

CREATE TABLE IF NOT EXISTS user_mfa_recovery_codes (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    code_hash TEXT COLLATE "C" NOT NULL,
    used_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_user_mfa_recovery_codes_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT user_mfa_recovery_codes_user_id_code_hash_unique UNIQUE (user_id, code_hash),
    CONSTRAINT user_mfa_recovery_codes_code_hash_length_check CHECK (char_length(code_hash) <= 64)
);
CREATE INDEX IF NOT EXISTS user_mfa_recovery_codes_unused_user_idx
    ON user_mfa_recovery_codes (user_id)
    WHERE used_at IS NULL;

CREATE TABLE IF NOT EXISTS email_verification_tokens (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    used BOOLEAN DEFAULT FALSE NOT NULL,
    token TEXT COLLATE "C" NOT NULL,
    CONSTRAINT fk_email_verification_tokens_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT email_verification_tokens_token_unique UNIQUE (token),
    CONSTRAINT email_verification_tokens_token_length_check CHECK (char_length(token) <= 64)
);
CREATE INDEX email_verification_tokens_user_id ON email_verification_tokens (user_id);
CREATE INDEX email_verification_tokens_expires_at ON email_verification_tokens (expires_at);

CREATE TABLE IF NOT EXISTS password_reset_tokens (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    used_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL,
    used BOOLEAN DEFAULT FALSE NOT NULL,
    token TEXT COLLATE "C" NOT NULL,
    CONSTRAINT fk_password_reset_tokens_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT password_reset_tokens_used_at_check CHECK (used OR (used_at IS NULL)),
    CONSTRAINT password_reset_tokens_token_unique UNIQUE (token),
    CONSTRAINT password_reset_tokens_token_length_check CHECK (char_length(token) <= 64)
);
CREATE INDEX password_reset_tokens_user_id ON password_reset_tokens (user_id);
CREATE INDEX password_reset_tokens_expires_at ON password_reset_tokens (expires_at);

CREATE TABLE IF NOT EXISTS user_email_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    correlation_id TEXT COLLATE "C" NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    lease_until TIMESTAMPTZ NULL,
    failed_at TIMESTAMPTZ NULL,
    attempt_count INT DEFAULT 0 NOT NULL,
    email_type TEXT COLLATE "C" NOT NULL,
    token_hash TEXT COLLATE "C" NOT NULL,
    encrypted_token TEXT COLLATE "C" NOT NULL,
    lease_token TEXT COLLATE "C" NULL,
    last_failure_type TEXT COLLATE "C" NULL,
    CONSTRAINT fk_user_email_outbox_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT user_email_outbox_email_type_token_hash_unique UNIQUE (email_type, token_hash),
    CONSTRAINT user_email_outbox_email_type_check CHECK (email_type IN ('VERIFICATION', 'PASSWORD_RESET')),
    CONSTRAINT user_email_outbox_attempt_count_nonnegative_check CHECK (attempt_count >= 0),
    CONSTRAINT user_email_outbox_email_type_length_check CHECK (char_length(email_type) <= 20),
    CONSTRAINT user_email_outbox_token_hash_length_check CHECK (char_length(token_hash) <= 64),
    CONSTRAINT user_email_outbox_correlation_id_length_check
        CHECK (
            correlation_id IS NULL OR (
                char_length(correlation_id) <= 36
                AND btrim(correlation_id) <> ''
                AND correlation_id !~ '[[:cntrl:]]'
            )
        ),
    CONSTRAINT user_email_outbox_lease_token_length_check CHECK (char_length(lease_token) <= 36),
    CONSTRAINT user_email_outbox_last_failure_type_length_check CHECK (char_length(last_failure_type) <= 100)
);
CREATE INDEX user_email_outbox_user_id ON user_email_outbox (user_id);
CREATE INDEX user_email_outbox_failed_at_next_attempt_at_lease_until
    ON user_email_outbox (failed_at, next_attempt_at, lease_until);
CREATE INDEX user_email_outbox_expires_at ON user_email_outbox (expires_at);
ALTER TABLE user_email_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
ALTER TABLE user_email_outbox ALTER COLUMN encrypted_token SET STORAGE EXTERNAL;

CREATE TABLE IF NOT EXISTS idempotency_keys (
    principal_scope TEXT COLLATE "C" NOT NULL,
    http_method TEXT COLLATE "C" NOT NULL,
    route_template TEXT COLLATE "C" NOT NULL,
    idempotency_key TEXT COLLATE "C" NOT NULL,
    request_hash TEXT COLLATE "C" NOT NULL,
    status TEXT COLLATE "C" DEFAULT 'COMPLETED' NOT NULL,
    status_code INT NOT NULL,
    response_body TEXT NOT NULL,
    response_headers TEXT DEFAULT '{}' NOT NULL,
    created_at TIMESTAMPTZ DEFAULT CURRENT_TIMESTAMP NOT NULL,
    expires_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_idempotency_keys PRIMARY KEY (principal_scope, http_method, route_template, idempotency_key),
    CONSTRAINT idempotency_keys_status_check CHECK (status IN ('PENDING', 'COMPLETED')),
    CONSTRAINT idempotency_keys_principal_scope_length_check CHECK (char_length(principal_scope) <= 128),
    CONSTRAINT idempotency_keys_http_method_length_check CHECK (char_length(http_method) <= 16),
    CONSTRAINT idempotency_keys_route_template_length_check CHECK (char_length(route_template) <= 255),
    CONSTRAINT idempotency_keys_idempotency_key_length_check CHECK (char_length(idempotency_key) <= 64),
    CONSTRAINT idempotency_keys_request_hash_length_check CHECK (char_length(request_hash) <= 64)
);
CREATE INDEX idx_idempotency_keys_expires_at ON idempotency_keys (expires_at);

CREATE TABLE IF NOT EXISTS companies (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    created_at TIMESTAMPTZ NOT NULL,
    version BIGINT DEFAULT 1 NOT NULL,
    "name" TEXT COLLATE "pg_c_utf8" NOT NULL,
    invite_code TEXT COLLATE "C" NOT NULL,
    legal_name TEXT COLLATE "pg_c_utf8" NULL,
    registered_seat TEXT COLLATE "pg_c_utf8" NULL,
    tax_number TEXT COLLATE "C" NULL,
    registration_number TEXT COLLATE "C" NULL,
    commercial_register_number TEXT COLLATE "C" NULL,
    mozgobolt_notice_attested_at TIMESTAMPTZ NULL,
    CONSTRAINT companies_invite_code_unique UNIQUE (invite_code),
    CONSTRAINT companies_version_positive_check CHECK (version >= 1),
    CONSTRAINT companies_name_length_check CHECK (char_length("name") <= 100),
    CONSTRAINT companies_invite_code_length_check CHECK (char_length(invite_code) <= 8),
    CONSTRAINT companies_legal_name_length_check CHECK (char_length(legal_name) <= 200),
    CONSTRAINT companies_registered_seat_length_check CHECK (char_length(registered_seat) <= 300),
    CONSTRAINT companies_tax_number_length_check CHECK (char_length(tax_number) <= 32),
    CONSTRAINT companies_registration_number_length_check CHECK (char_length(registration_number) <= 64),
    CONSTRAINT companies_commercial_register_number_length_check
        CHECK (char_length(commercial_register_number) <= 64)
);

CREATE TABLE IF NOT EXISTS company_memberships (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    company_id BIGINT NOT NULL,
    user_id BIGINT NOT NULL,
    joined_at TIMESTAMPTZ NOT NULL,
    "role" TEXT COLLATE "C" NOT NULL,
    CONSTRAINT fk_company_memberships_company_id__id FOREIGN KEY (company_id)
        REFERENCES companies(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_company_memberships_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT company_memberships_company_id_user_id_unique UNIQUE (company_id, user_id),
    CONSTRAINT company_memberships_role_check CHECK ("role" IN ('ADMIN', 'MEMBER')),
    CONSTRAINT company_memberships_role_length_check CHECK (char_length("role") <= 10)
);
CREATE INDEX company_memberships_company_id_joined_at_id ON company_memberships (company_id, joined_at, id);
CREATE INDEX company_memberships_user_id_joined_at_id ON company_memberships (user_id, joined_at, id);
ALTER TABLE company_memberships ENABLE ROW LEVEL SECURITY;
ALTER TABLE company_memberships FORCE ROW LEVEL SECURITY;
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

CREATE TABLE IF NOT EXISTS vehicles (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    company_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    archived_at TIMESTAMPTZ NULL,
    version BIGINT DEFAULT 1 NOT NULL,
    "label" TEXT COLLATE "pg_c_utf8" NOT NULL,
    license_plate TEXT COLLATE "C" NOT NULL,
    picture_url TEXT COLLATE "C" NULL,
    picture_storage_key TEXT COLLATE "C" NULL,
    quarantined_at TIMESTAMPTZ NULL,
    quarantine_reason_code TEXT COLLATE "C" NULL,
    quarantine_authority_ref TEXT COLLATE "C" NULL,
    photo_consent_attested_at TIMESTAMPTZ NULL,
    photo_consent_attested_by_user_id BIGINT NULL,
    CONSTRAINT fk_vehicles_company_id__id FOREIGN KEY (company_id)
        REFERENCES companies(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT vehicles_company_id_license_plate_unique UNIQUE (company_id, license_plate),
    CONSTRAINT vehicles_version_positive_check CHECK (version >= 1),
    CONSTRAINT vehicles_quarantine_pair_check CHECK ((quarantined_at IS NULL) = (quarantine_reason_code IS NULL)),
    CONSTRAINT vehicles_label_length_check CHECK (char_length("label") <= 100),
    CONSTRAINT vehicles_license_plate_length_check CHECK (char_length(license_plate) <= 20),
    CONSTRAINT vehicles_picture_storage_key_length_check CHECK (char_length(picture_storage_key) <= 128),
    CONSTRAINT vehicles_quarantine_reason_code_length_check CHECK (char_length(quarantine_reason_code) <= 64),
    CONSTRAINT vehicles_quarantine_authority_ref_length_check CHECK (char_length(quarantine_authority_ref) <= 200)
);
CREATE INDEX IF NOT EXISTS vehicles_company_id_active_id_idx
    ON vehicles (company_id, id)
    WHERE archived_at IS NULL;
CREATE INDEX vehicles_photo_consent_attested_by_user_idx
    ON vehicles (photo_consent_attested_by_user_id)
    WHERE photo_consent_attested_by_user_id IS NOT NULL;
ALTER TABLE vehicles ENABLE ROW LEVEL SECURITY;
ALTER TABLE vehicles FORCE ROW LEVEL SECURITY;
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

CREATE TABLE IF NOT EXISTS vehicle_assignments (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    vehicle_id BIGINT NOT NULL,
    vendor_user_id BIGINT NOT NULL,
    started_at TIMESTAMPTZ NOT NULL,
    ended_at TIMESTAMPTZ NULL,
    location_sharing_consented_at TIMESTAMPTZ NULL,
    last_telemetry_at TIMESTAMPTZ NULL,
    last_location_sequence BIGINT DEFAULT 0 NOT NULL,
    last_proximity_sequence BIGINT DEFAULT 0 NOT NULL,
    session_family_id TEXT COLLATE "C" NULL,
    tracking_paused BOOLEAN DEFAULT FALSE NOT NULL,
    tracking_paused_at TIMESTAMPTZ NULL,
    actor_capacity TEXT COLLATE "C" DEFAULT 'EMPLOYEE' NOT NULL,
    driver_contact_sharing_enabled BOOLEAN DEFAULT FALSE NOT NULL,
    shift_duration_seconds BIGINT NULL,
    shift_distance_meters DOUBLE PRECISION NULL,
    CONSTRAINT fk_vehicle_assignments_vehicle_id__id FOREIGN KEY (vehicle_id)
        REFERENCES vehicles(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_assignments_vendor_user_id__id FOREIGN KEY (vendor_user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT vehicle_assignments_id_vehicle_id_unique UNIQUE (id, vehicle_id),
    CONSTRAINT vehicle_assignments_id_vendor_user_id_unique UNIQUE (id, vendor_user_id),
    CONSTRAINT vehicle_assignments_last_location_sequence_nonnegative_check CHECK (last_location_sequence >= 0),
    CONSTRAINT vehicle_assignments_proximity_sequence_range_check
        CHECK ((last_proximity_sequence >= 0) AND (last_location_sequence >= last_proximity_sequence)),
    CONSTRAINT vehicle_assignments_actor_capacity_check
        CHECK (actor_capacity IN ('EMPLOYEE', 'CONTRACTOR_SOLE_PROPRIETOR')),
    CONSTRAINT vehicle_assignments_session_family_id_length_check CHECK (char_length(session_family_id) <= 36),
    CONSTRAINT vehicle_assignments_actor_capacity_length_check CHECK (char_length(actor_capacity) <= 32)
);
CREATE INDEX vehicle_assignments_vehicle_id ON vehicle_assignments (vehicle_id);
CREATE INDEX vehicle_assignments_vendor_user_id ON vehicle_assignments (vendor_user_id);
CREATE UNIQUE INDEX vehicle_assignments_vendor_user_id_unique ON vehicle_assignments (vendor_user_id)
    WHERE vehicle_assignments.ended_at IS NULL;
CREATE UNIQUE INDEX vehicle_assignments_vehicle_id_unique ON vehicle_assignments (vehicle_id)
    WHERE vehicle_assignments.ended_at IS NULL;
CREATE INDEX vehicle_assignments_ended_at ON vehicle_assignments (ended_at)
    WHERE vehicle_assignments.ended_at IS NOT NULL;
ALTER TABLE vehicle_assignments SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
CREATE STATISTICS IF NOT EXISTS vehicle_assignments_vehicle_vendor_ended_stats
    ON vehicle_id, vendor_user_id, ended_at FROM vehicle_assignments;

CREATE TABLE IF NOT EXISTS vehicle_locations (
    id BIGINT GENERATED ALWAYS AS IDENTITY NOT NULL,
    vehicle_id BIGINT NOT NULL,
    vendor_user_id BIGINT NULL,
    assignment_id BIGINT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    location_sequence BIGINT DEFAULT 0 NOT NULL,
    latitude NUMERIC(9, 6) NOT NULL,
    longitude NUMERIC(9, 6) NOT NULL,
    cell_id TEXT COLLATE "C" NOT NULL,
    idempotency_key TEXT COLLATE "C" NOT NULL,
    CONSTRAINT pk_vehicle_locations PRIMARY KEY (id, received_at),
    CONSTRAINT fk_vehicle_locations_vehicle_id__id FOREIGN KEY (vehicle_id)
        REFERENCES vehicles(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT vehicle_locations_idempotency_key_unique UNIQUE (idempotency_key, received_at),
    CONSTRAINT vehicle_locations_latitude_range_check CHECK ((latitude >= -90.0) AND (latitude <= 90.0)),
    CONSTRAINT vehicle_locations_longitude_range_check CHECK ((longitude >= -180.0) AND (longitude <= 180.0)),
    CONSTRAINT vehicle_locations_assignment_vendor_required_check
        CHECK ((assignment_id IS NULL) OR (vendor_user_id IS NOT NULL)),
    CONSTRAINT vehicle_locations_sequence_nonnegative_check CHECK (location_sequence >= 0),
    CONSTRAINT vehicle_locations_cell_id_length_check CHECK (char_length(cell_id) <= 16),
    CONSTRAINT vehicle_locations_idempotency_key_length_check CHECK (char_length(idempotency_key) <= 36)
) PARTITION BY RANGE (received_at);
CREATE INDEX vehicle_locations_vehicle_id_idx ON vehicle_locations (vehicle_id);
CREATE INDEX vehicle_locations_vendor_user_id_idx ON vehicle_locations (vendor_user_id);
CREATE INDEX vehicle_locations_assignment_recorded_at_idx ON vehicle_locations (assignment_id, recorded_at)
    WHERE vehicle_locations.assignment_id IS NOT NULL;
CREATE INDEX vehicle_locations_assignment_received_sequence_idx
    ON vehicle_locations (assignment_id, received_at, location_sequence)
    WHERE vehicle_locations.assignment_id IS NOT NULL;
CREATE INDEX IF NOT EXISTS vehicle_locations_unassigned_recorded_at_idx
    ON vehicle_locations (recorded_at)
    WHERE vehicle_locations.assignment_id IS NULL;
CREATE UNIQUE INDEX vehicle_locations_assignment_id_location_sequence_unique
    ON vehicle_locations (assignment_id, location_sequence, received_at)
    WHERE (vehicle_locations.assignment_id IS NOT NULL) AND (vehicle_locations.location_sequence > 0);
CREATE INDEX IF NOT EXISTS vehicle_locations_received_at_brin_idx
    ON vehicle_locations USING brin (received_at timestamptz_minmax_multi_ops)
    WITH (pages_per_range = 32, autosummarize = on);

CREATE TABLE IF NOT EXISTS vehicle_location_history_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    vehicle_id BIGINT NOT NULL,
    vendor_user_id BIGINT NOT NULL,
    assignment_id BIGINT NOT NULL,
    recorded_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    location_sequence BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    correlation_id TEXT COLLATE "C" NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    failed_at TIMESTAMPTZ NULL,
    attempt_count INT DEFAULT 0 NOT NULL,
    latitude NUMERIC(9, 6) NOT NULL,
    longitude NUMERIC(9, 6) NOT NULL,
    cell_id TEXT COLLATE "C" NOT NULL,
    idempotency_key TEXT COLLATE "C" NOT NULL,
    last_failure_type TEXT COLLATE "C" NULL,
    CONSTRAINT fk_vehicle_location_history_outbox_vehicle_id__id FOREIGN KEY (vehicle_id)
        REFERENCES vehicles(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_location_history_outbox_vendor_user_id__id FOREIGN KEY (vendor_user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_location_history_outbox_assignment_id_vehicle_id__id
        FOREIGN KEY (assignment_id, vehicle_id)
        REFERENCES vehicle_assignments(id, vehicle_id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_location_history_outbox_assignment_id_vendor_user_id
        FOREIGN KEY (assignment_id, vendor_user_id)
        REFERENCES vehicle_assignments(id, vendor_user_id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT vehicle_location_history_outbox_idempotency_key_unique UNIQUE (idempotency_key),
    CONSTRAINT vehicle_location_history_outbox_assignment_id_location_sequence UNIQUE (assignment_id, location_sequence),
    CONSTRAINT vehicle_location_history_outbox_latitude_range_check CHECK ((latitude >= -90.0) AND (latitude <= 90.0)),
    CONSTRAINT vehicle_location_history_outbox_longitude_range_check
        CHECK ((longitude >= -180.0) AND (longitude <= 180.0)),
    CONSTRAINT vehicle_location_history_outbox_sequence_positive_check CHECK (location_sequence > 0),
    CONSTRAINT vehicle_location_history_outbox_attempt_count_nonnegative_check CHECK (attempt_count >= 0),
    CONSTRAINT vehicle_location_history_outbox_cell_id_length_check CHECK (char_length(cell_id) <= 16),
    CONSTRAINT vehicle_location_history_outbox_idempotency_key_length_check CHECK (char_length(idempotency_key) <= 36),
    CONSTRAINT vehicle_location_history_outbox_correlation_id_length_check
        CHECK (
            correlation_id IS NULL OR (
                char_length(correlation_id) <= 36
                AND btrim(correlation_id) <> ''
                AND correlation_id !~ '[[:cntrl:]]'
            )
        ),
    CONSTRAINT vehicle_location_history_outbox_last_failure_type_length_check
        CHECK (char_length(last_failure_type) <= 100)
);
CREATE INDEX vehicle_location_history_outbox_vehicle_id_idx ON vehicle_location_history_outbox (vehicle_id);
CREATE INDEX vehicle_location_history_outbox_vendor_user_id_idx ON vehicle_location_history_outbox (vendor_user_id);
CREATE INDEX vehicle_location_history_outbox_due_id_idx
    ON vehicle_location_history_outbox (next_attempt_at, id)
    WHERE vehicle_location_history_outbox.failed_at IS NULL;
CREATE INDEX vehicle_location_history_outbox_assignment_recorded_seq_idx
    ON vehicle_location_history_outbox (assignment_id, recorded_at DESC, location_sequence DESC, id DESC);
ALTER TABLE vehicle_location_history_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

CREATE TABLE IF NOT EXISTS company_favorites (
    user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_company_favorites PRIMARY KEY (user_id, company_id),
    CONSTRAINT fk_company_favorites_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_company_favorites_company_id__id FOREIGN KEY (company_id)
        REFERENCES companies(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE INDEX company_favorites_company_id ON company_favorites (company_id, user_id);

CREATE TABLE IF NOT EXISTS user_saved_locations (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    latitude NUMERIC(9, 6) NOT NULL,
    longitude NUMERIC(9, 6) NOT NULL,
    radius_km NUMERIC(5, 2) NOT NULL,
    "label" TEXT COLLATE "pg_c_utf8" NOT NULL,
    CONSTRAINT fk_user_saved_locations_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT user_saved_locations_id_user_id_unique UNIQUE (id, user_id),
    CONSTRAINT user_saved_locations_latitude_range_check CHECK ((latitude >= -90.0) AND (latitude <= 90.0)),
    CONSTRAINT user_saved_locations_longitude_range_check CHECK ((longitude >= -180.0) AND (longitude <= 180.0)),
    CONSTRAINT user_saved_locations_radius_range_check CHECK ((radius_km >= 0.1) AND (radius_km <= 50.0)),
    CONSTRAINT user_saved_locations_label_length_check CHECK (char_length("label") <= 100)
);
CREATE INDEX user_saved_locations_user_id_id ON user_saved_locations (user_id, id);

CREATE TABLE IF NOT EXISTS vehicle_pings (
    vehicle_id BIGINT NOT NULL,
    buyer_user_id BIGINT NOT NULL,
    sent_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_vehicle_pings PRIMARY KEY (vehicle_id, buyer_user_id),
    CONSTRAINT fk_vehicle_pings_vehicle_id__id FOREIGN KEY (vehicle_id)
        REFERENCES vehicles(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_pings_buyer_user_id__id FOREIGN KEY (buyer_user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT
);
CREATE INDEX vehicle_pings_buyer_user_id ON vehicle_pings (buyer_user_id);
CREATE INDEX vehicle_pings_sent_at ON vehicle_pings (sent_at);
CREATE INDEX vehicle_pings_vehicle_id_sent_at ON vehicle_pings (vehicle_id, sent_at);

CREATE TABLE IF NOT EXISTS device_installations (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    updated_at TIMESTAMPTZ NOT NULL,
    registration_version BIGINT DEFAULT 1 NOT NULL,
    installation_id TEXT COLLATE "C" NOT NULL,
    installation_id_hash TEXT COLLATE "C" NOT NULL,
    platform TEXT COLLATE "C" NOT NULL,
    CONSTRAINT fk_device_installations_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT device_installations_installation_id_hash_unique UNIQUE (installation_id_hash),
    CONSTRAINT device_installations_platform_check CHECK (platform IN ('ANDROID', 'IOS')),
    CONSTRAINT device_installations_registration_version_positive_check CHECK (registration_version >= 1),
    CONSTRAINT device_installations_installation_id_length_check CHECK (char_length(installation_id) <= 4096),
    CONSTRAINT device_installations_installation_id_hash_length_check CHECK (char_length(installation_id_hash) <= 64),
    CONSTRAINT device_installations_platform_length_check CHECK (char_length(platform) <= 10)
);
CREATE INDEX device_installations_user_id ON device_installations (user_id);
ALTER TABLE device_installations ALTER COLUMN installation_id SET STORAGE EXTERNAL;

CREATE TABLE IF NOT EXISTS proximity_notifications (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    buyer_user_id BIGINT NOT NULL,
    saved_location_id BIGINT NOT NULL,
    vehicle_id BIGINT NOT NULL,
    last_attempted_at TIMESTAMPTZ NOT NULL,
    currently_inside BOOLEAN NOT NULL,
    CONSTRAINT fk_proximity_notifications_buyer_user_id__id FOREIGN KEY (buyer_user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_proximity_notifications_vehicle_id__id FOREIGN KEY (vehicle_id)
        REFERENCES vehicles(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_proximity_notifications_saved_location_id_buyer_user_id__id_
        FOREIGN KEY (saved_location_id, buyer_user_id)
        REFERENCES user_saved_locations(id, user_id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT proximity_notifications_buyer_user_id_saved_location_id_vehicle
        UNIQUE (buyer_user_id, saved_location_id, vehicle_id)
);
CREATE INDEX proximity_notifications_saved_location_id ON proximity_notifications (saved_location_id);
CREATE INDEX proximity_notifications_vehicle_id ON proximity_notifications (vehicle_id);
CREATE INDEX proximity_notifications_last_attempted_at_idx ON proximity_notifications (last_attempted_at);
CREATE INDEX proximity_notifications_buyer_vehicle_attempted_idx
    ON proximity_notifications (buyer_user_id, vehicle_id, last_attempted_at);
ALTER TABLE proximity_notifications SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);
CREATE STATISTICS IF NOT EXISTS proximity_notifications_buyer_saved_vehicle_stats
    ON buyer_user_id, saved_location_id, vehicle_id FROM proximity_notifications;

CREATE TABLE IF NOT EXISTS sync_events (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    entity_id BIGINT NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    entity_type TEXT COLLATE "C" NOT NULL,
    operation TEXT COLLATE "C" NOT NULL,
    CONSTRAINT fk_sync_events_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT sync_events_entity_type_check CHECK (
        entity_type IN (
            'COMPANY',
            'COMPANY_MEMBERSHIP',
            'VEHICLE',
            'VEHICLE_ASSIGNMENT',
            'COMPANY_FAVORITE',
            'USER_SAVED_LOCATION',
            'USER_PROFILE'
        )
    ),
    CONSTRAINT sync_events_operation_check CHECK (operation IN ('UPSERT', 'DELETE')),
    CONSTRAINT sync_events_entity_type_length_check CHECK (char_length(entity_type) <= 30),
    CONSTRAINT sync_events_operation_length_check CHECK (char_length(operation) <= 10)
);
CREATE INDEX sync_events_user_id_id ON sync_events (user_id, id);
CREATE INDEX sync_events_occurred_at_idx ON sync_events (occurred_at);

CREATE TABLE IF NOT EXISTS sync_hint_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    event_id BIGINT NOT NULL,
    created_at TIMESTAMPTZ NOT NULL,
    correlation_id TEXT COLLATE "C" NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL,
    lease_until TIMESTAMPTZ NULL,
    failed_at TIMESTAMPTZ NULL,
    attempt_count INT DEFAULT 0 NOT NULL,
    "target" TEXT COLLATE "C" NOT NULL,
    lease_token TEXT COLLATE "C" NULL,
    last_failure_type TEXT COLLATE "C" NULL,
    CONSTRAINT fk_sync_hint_outbox_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_sync_hint_outbox_event_id__id FOREIGN KEY (event_id)
        REFERENCES sync_events(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT sync_hint_outbox_event_id_target_unique UNIQUE (event_id, "target"),
    CONSTRAINT sync_hint_outbox_target_check CHECK ("target" IN ('FCM', 'PUBNUB')),
    CONSTRAINT sync_hint_outbox_attempt_count_nonnegative_check CHECK (attempt_count >= 0),
    CONSTRAINT sync_hint_outbox_target_length_check CHECK (char_length("target") <= 10),
    CONSTRAINT sync_hint_outbox_correlation_id_length_check
        CHECK (
            correlation_id IS NULL OR (
                char_length(correlation_id) <= 36
                AND btrim(correlation_id) <> ''
                AND correlation_id !~ '[[:cntrl:]]'
            )
        ),
    CONSTRAINT sync_hint_outbox_lease_token_length_check CHECK (char_length(lease_token) <= 36),
    CONSTRAINT sync_hint_outbox_last_failure_type_length_check CHECK (char_length(last_failure_type) <= 100)
);
CREATE INDEX sync_hint_outbox_user_id_idx ON sync_hint_outbox (user_id);
CREATE INDEX sync_hint_outbox_next_attempt_at_id ON sync_hint_outbox (next_attempt_at, id)
    WHERE sync_hint_outbox.failed_at IS NULL;
ALTER TABLE sync_hint_outbox SET (
    fillfactor = 80,
    autovacuum_vacuum_scale_factor = 0.05,
    autovacuum_analyze_scale_factor = 0.02,
    vacuum_truncate = off
);

CREATE TABLE IF NOT EXISTS media_deletion_outbox (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    storage_key TEXT COLLATE "C" NOT NULL,
    attempt_count INT DEFAULT 0 NOT NULL,
    next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    lease_until TIMESTAMPTZ NULL,
    lease_token TEXT COLLATE "C" NULL,
    failed_at TIMESTAMPTZ NULL,
    last_failure_type TEXT COLLATE "C" NULL,
    created_at TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT media_deletion_outbox_attempt_count_nonnegative_check CHECK (attempt_count >= 0),
    CONSTRAINT media_deletion_outbox_storage_key_nonblank_check CHECK (btrim(storage_key) <> ''),
    CONSTRAINT media_deletion_outbox_storage_key_length_check CHECK (char_length(storage_key) <= 128),
    CONSTRAINT media_deletion_outbox_lease_token_length_check CHECK (char_length(lease_token) <= 36),
    CONSTRAINT media_deletion_outbox_last_failure_type_length_check CHECK (char_length(last_failure_type) <= 100)
);
CREATE INDEX media_deletion_outbox_due_id_idx
    ON media_deletion_outbox (next_attempt_at, id)
    WHERE media_deletion_outbox.failed_at IS NULL;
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

-- Intentionally carries no FK to users so user deletion enqueues erasure in O(1).
CREATE TABLE IF NOT EXISTS user_location_erasure_queue (
    user_id BIGINT PRIMARY KEY,
    requested_at TIMESTAMPTZ DEFAULT now() NOT NULL
);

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

-- Append-only security audit trail (P0-5): intentionally ZERO foreign keys so account/company
-- deletion never cascades away or is blocked by historical audit evidence.
CREATE TABLE IF NOT EXISTS security_audit_log (
    id BIGINT GENERATED ALWAYS AS IDENTITY NOT NULL,
    actor_user_id BIGINT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    event_type TEXT COLLATE "C" NOT NULL,
    outcome TEXT COLLATE "C" NOT NULL,
    actor_role TEXT COLLATE "C" NULL,
    session_id TEXT COLLATE "C" NULL,
    request_id TEXT COLLATE "C" NULL,
    target_type TEXT COLLATE "C" NULL,
    target_id TEXT COLLATE "C" NULL,
    changed_fields TEXT NULL,
    reason_code TEXT COLLATE "C" NULL,
    source_ip_hash TEXT COLLATE "C" NULL,
    CONSTRAINT pk_security_audit_log PRIMARY KEY (id, occurred_at),
    CONSTRAINT security_audit_log_event_type_check CHECK (
        event_type IN (
            'LOGIN_SUCCEEDED',
            'LOGIN_FAILED',
            'TOKEN_REFRESHED',
            'TOKEN_REFRESH_REUSE_DETECTED',
            'LOGOUT',
            'SESSION_REVOKED',
            'MFA_SETUP_STARTED',
            'MFA_ENABLED',
            'MFA_DISABLED',
            'MFA_VERIFICATION_FAILED',
            'MFA_RECOVERY_CODE_USED',
            'PASSWORD_RESET_REQUESTED',
            'PASSWORD_RESET_COMPLETED',
            'EMAIL_VERIFICATION_COMPLETED',
            'ACCOUNT_DELETED',
            'ROLE_CHANGED',
            'PERMISSION_CHANGED',
            'ADMIN_ACTION',
            'CONFIG_CHANGED'
        )
    ),
    CONSTRAINT security_audit_log_outcome_check CHECK (outcome IN ('SUCCEEDED', 'DENIED', 'FAILED')),
    CONSTRAINT security_audit_log_event_type_length_check CHECK (char_length(event_type) <= 64),
    CONSTRAINT security_audit_log_outcome_length_check CHECK (char_length(outcome) <= 16),
    CONSTRAINT security_audit_log_actor_role_length_check CHECK (char_length(actor_role) <= 32),
    CONSTRAINT security_audit_log_session_id_length_check CHECK (char_length(session_id) <= 128),
    CONSTRAINT security_audit_log_request_id_check CHECK (
        request_id IS NULL OR (
            char_length(request_id) <= 128
            AND btrim(request_id) <> ''
            AND request_id !~ '[[:cntrl:]]'
        )
    ),
    CONSTRAINT security_audit_log_target_type_length_check CHECK (char_length(target_type) <= 64),
    CONSTRAINT security_audit_log_target_id_length_check CHECK (char_length(target_id) <= 128),
    CONSTRAINT security_audit_log_reason_code_length_check CHECK (char_length(reason_code) <= 64),
    CONSTRAINT security_audit_log_source_ip_hash_length_check CHECK (char_length(source_ip_hash) <= 64)
) PARTITION BY RANGE (occurred_at);
CREATE INDEX security_audit_log_occurred_at_id_idx ON security_audit_log (occurred_at, id);
CREATE INDEX security_audit_log_actor_user_id_occurred_at_idx ON security_audit_log (actor_user_id, occurred_at);
CREATE INDEX security_audit_log_event_type_occurred_at_idx ON security_audit_log (event_type, occurred_at);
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

-- EU & Hungary Legal Document Versions (GDPR Art. 7, EDPB 5/2020, DSA Art. 14, Ekertv. § 5(1)).
CREATE TABLE IF NOT EXISTS legal_document_versions (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    doc_type TEXT COLLATE "C" NOT NULL,
    "language" TEXT COLLATE "C" NOT NULL,
    "version" TEXT COLLATE "C" NOT NULL,
    content_sha256 TEXT COLLATE "C" NOT NULL,
    content_text TEXT NOT NULL,
    effective_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT legal_document_versions_doc_type_check
        CHECK (doc_type IN ('PRIVACY_NOTICE', 'TERMS_AND_CONDITIONS', 'WORKPLACE_TRACKING_NOTICE')),
    CONSTRAINT legal_document_versions_doc_type_length_check CHECK (char_length(doc_type) <= 40),
    CONSTRAINT legal_document_versions_language_length_check CHECK (char_length("language") <= 16),
    CONSTRAINT legal_document_versions_version_length_check CHECK (char_length("version") <= 32),
    CONSTRAINT legal_document_versions_content_sha256_length_check CHECK (char_length(content_sha256) <= 64)
);
CREATE UNIQUE INDEX legal_document_versions_type_lang_version_uq
    ON legal_document_versions (doc_type, "language", "version");
CREATE INDEX legal_document_versions_type_lang_effective_idx
    ON legal_document_versions (doc_type, "language", effective_at);

CREATE OR REPLACE FUNCTION prevent_legal_document_versions_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION
        USING ERRCODE = '42501',
              MESSAGE = 'legal_document_versions is append-only; UPDATE and DELETE are forbidden';
END;
$$;
CREATE TRIGGER legal_document_versions_append_only
BEFORE UPDATE OR DELETE ON legal_document_versions
FOR EACH ROW
EXECUTE FUNCTION prevent_legal_document_versions_mutation();

-- Append-only GDPR consent ledger (GDPR Art. 7, EDPB 5/2020).
CREATE TABLE IF NOT EXISTS consent_records (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    purpose TEXT COLLATE "C" NOT NULL,
    "action" TEXT COLLATE "C" NOT NULL,
    legal_document_version_id BIGINT NOT NULL,
    ui_surface TEXT COLLATE "C" NOT NULL,
    "method" TEXT COLLATE "C" NOT NULL,
    occurred_at TIMESTAMPTZ NOT NULL,
    expires_at TIMESTAMPTZ NULL,
    CONSTRAINT fk_consent_records_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_consent_records_legal_document_version_id__id FOREIGN KEY (legal_document_version_id)
        REFERENCES legal_document_versions(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT consent_records_purpose_check
        CHECK (purpose IN ('PROXIMITY_ALERTS', 'OPTIONAL_ANALYTICS', 'DRIVER_PUBLIC_CONTACT', 'LIVE_MAP_SHARING')),
    CONSTRAINT consent_records_action_check CHECK ("action" IN ('GRANTED', 'WITHDRAWN', 'EXPIRED')),
    CONSTRAINT consent_records_purpose_length_check CHECK (char_length(purpose) <= 40),
    CONSTRAINT consent_records_action_length_check CHECK (char_length("action") <= 16),
    CONSTRAINT consent_records_ui_surface_length_check CHECK (char_length(ui_surface) <= 100),
    CONSTRAINT consent_records_method_length_check CHECK (char_length("method") <= 50)
);
CREATE INDEX consent_records_legal_document_version_id
    ON consent_records (legal_document_version_id);
CREATE INDEX consent_records_user_purpose_occurred_idx
    ON consent_records (user_id, purpose, occurred_at);

CREATE OR REPLACE FUNCTION prevent_consent_records_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    -- Allow FK cascade deletion ONLY during GDPR Art. 17 hard account deletion
    -- (when the parent users row has already been removed by DELETE FROM users).
    IF TG_OP = 'DELETE' AND NOT EXISTS (SELECT 1 FROM users WHERE id = OLD.user_id) THEN
        RETURN OLD;
    END IF;

    RAISE EXCEPTION
        USING ERRCODE = '42501',
              MESSAGE = 'consent_records is append-only; UPDATE and direct DELETE are forbidden';
END;
$$;
CREATE TRIGGER consent_records_append_only
BEFORE UPDATE OR DELETE ON consent_records
FOR EACH ROW
EXECUTE FUNCTION prevent_consent_records_mutation();

-- Workplace tracking notice acknowledgements (Mt. §§ 9(2), 11/A(1), 22(2)a), 24(4)).
CREATE TABLE IF NOT EXISTS user_policy_acknowledgements (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    user_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    actor_capacity TEXT COLLATE "C" NOT NULL,
    legal_document_version_id BIGINT NOT NULL,
    notice_sha256 TEXT COLLATE "C" NOT NULL,
    acknowledged_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_user_policy_acknowledgements_user_id__id FOREIGN KEY (user_id)
        REFERENCES users(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_user_policy_acknowledgements_company_id__id FOREIGN KEY (company_id)
        REFERENCES companies(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_user_policy_acknowledgements_legal_document_version_id__id FOREIGN KEY (legal_document_version_id)
        REFERENCES legal_document_versions(id) ON DELETE RESTRICT ON UPDATE RESTRICT,
    CONSTRAINT user_policy_acknowledgements_actor_capacity_check
        CHECK (actor_capacity IN ('EMPLOYEE', 'CONTRACTOR_SOLE_PROPRIETOR')),
    CONSTRAINT user_policy_acknowledgements_actor_capacity_length_check CHECK (char_length(actor_capacity) <= 32),
    CONSTRAINT user_policy_acknowledgements_notice_sha256_length_check CHECK (char_length(notice_sha256) <= 64)
);
CREATE UNIQUE INDEX user_policy_ack_user_company_doc_uq
    ON user_policy_acknowledgements (user_id, company_id, legal_document_version_id);
CREATE INDEX user_policy_acknowledgements_company_id
    ON user_policy_acknowledgements (company_id);
CREATE INDEX user_policy_acknowledgements_legal_document_version_id
    ON user_policy_acknowledgements (legal_document_version_id);

CREATE OR REPLACE FUNCTION prevent_user_policy_acknowledgements_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    IF TG_OP = 'DELETE' AND (
        NOT EXISTS (SELECT 1 FROM users WHERE id = OLD.user_id) OR
        NOT EXISTS (SELECT 1 FROM companies WHERE id = OLD.company_id)
    ) THEN
        RETURN OLD;
    END IF;

    RAISE EXCEPTION
        USING ERRCODE = '42501',
              MESSAGE = 'user_policy_acknowledgements is append-only; UPDATE and direct DELETE are forbidden';
END;
$$;
CREATE TRIGGER user_policy_acknowledgements_append_only
BEFORE UPDATE OR DELETE ON user_policy_acknowledgements
FOR EACH ROW
EXECUTE FUNCTION prevent_user_policy_acknowledgements_mutation();

-- Workplace tracking pause intervals (Mt. §§ 86(3), 11/A, NAIH II.5).
CREATE TABLE IF NOT EXISTS vehicle_assignment_pause_intervals (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    assignment_id BIGINT NOT NULL,
    company_id BIGINT NOT NULL,
    paused_at TIMESTAMPTZ NOT NULL,
    resumed_at TIMESTAMPTZ NULL,
    CONSTRAINT fk_vehicle_assignment_pause_intervals_assignment_id__id FOREIGN KEY (assignment_id)
        REFERENCES vehicle_assignments(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT fk_vehicle_assignment_pause_intervals_company_id__id FOREIGN KEY (company_id)
        REFERENCES companies(id) ON DELETE CASCADE ON UPDATE RESTRICT,
    CONSTRAINT vehicle_assignment_pause_intervals_resumed_after_paused_check
        CHECK (resumed_at IS NULL OR resumed_at >= paused_at)
);
CREATE INDEX vehicle_assignment_pause_intervals_assignment_paused_idx
    ON vehicle_assignment_pause_intervals (assignment_id, paused_at);
CREATE INDEX vehicle_assignment_pause_intervals_company_id
    ON vehicle_assignment_pause_intervals (company_id);
CREATE UNIQUE INDEX vehicle_assignment_pause_intervals_one_open_uq
    ON vehicle_assignment_pause_intervals (assignment_id)
    WHERE resumed_at IS NULL;

-- Statutory legal holds (Infotv. § 61(6)-(7), GDPR Art. 17(3)(e), EDPB 1/2022).
CREATE TABLE IF NOT EXISTS legal_hold_records (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    hold_type TEXT COLLATE "C" NOT NULL,
    subject_user_id BIGINT NULL,
    company_id BIGINT NULL,
    vehicle_id BIGINT NULL,
    reference_id TEXT COLLATE "C" NOT NULL,
    hold_expires_at TIMESTAMPTZ NULL,
    created_at TIMESTAMPTZ NOT NULL,
    released_at TIMESTAMPTZ NULL,
    CONSTRAINT legal_hold_records_hold_type_check
        CHECK (hold_type IN ('NAIH_CONTESTED', 'CRIMINAL_OR_COURT_HOLD', 'DSAR_SNAPSHOT_HOLD', 'ART_17_3_E_CLAIM')),
    CONSTRAINT legal_hold_records_target_check
        CHECK (subject_user_id IS NOT NULL OR company_id IS NOT NULL OR vehicle_id IS NOT NULL),
    CONSTRAINT legal_hold_records_hold_type_length_check CHECK (char_length(hold_type) <= 32),
    CONSTRAINT legal_hold_records_reference_id_length_check CHECK (char_length(reference_id) <= 128)
);
CREATE INDEX legal_hold_records_subject_released_idx
    ON legal_hold_records (subject_user_id, released_at);
CREATE INDEX legal_hold_records_released_expires_idx
    ON legal_hold_records (released_at, hold_expires_at);
CREATE INDEX legal_hold_records_active_subject_idx
    ON legal_hold_records (subject_user_id, hold_expires_at)
    WHERE released_at IS NULL AND subject_user_id IS NOT NULL;
CREATE INDEX legal_hold_records_active_company_idx
    ON legal_hold_records (company_id, hold_expires_at)
    WHERE released_at IS NULL AND company_id IS NOT NULL;
CREATE INDEX legal_hold_records_active_vehicle_idx
    ON legal_hold_records (vehicle_id, hold_expires_at)
    WHERE released_at IS NULL AND vehicle_id IS NOT NULL;
CREATE INDEX legal_hold_records_active_expires_idx
    ON legal_hold_records (hold_expires_at)
    WHERE released_at IS NULL;

-- Append-only erasure tombstone ledger (EDPB 4/2019 para 82, zero PII).
CREATE TABLE IF NOT EXISTS erasure_tombstone_ledger (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    subject_hmac_id TEXT COLLATE "C" NOT NULL,
    erased_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT erasure_tombstone_ledger_subject_hmac_id_length_check CHECK (char_length(subject_hmac_id) <= 64)
);
CREATE INDEX erasure_tombstone_ledger_erased_at_idx
    ON erasure_tombstone_ledger (erased_at);

CREATE OR REPLACE FUNCTION prevent_erasure_tombstone_ledger_mutation()
RETURNS TRIGGER
LANGUAGE plpgsql
AS $$
BEGIN
    RAISE EXCEPTION
        USING ERRCODE = '42501',
              MESSAGE = 'erasure_tombstone_ledger is append-only; UPDATE and DELETE are forbidden';
END;
$$;
CREATE TRIGGER erasure_tombstone_ledger_append_only
BEFORE UPDATE OR DELETE ON erasure_tombstone_ledger
FOR EACH ROW
EXECUTE FUNCTION prevent_erasure_tombstone_ledger_mutation();

-- DSA Art. 16 & Ekertv. § 13 notice-and-action content report intake ledger.
CREATE TABLE IF NOT EXISTS content_reports (
    id BIGINT GENERATED ALWAYS AS IDENTITY PRIMARY KEY,
    track TEXT COLLATE "C" NOT NULL,
    target_type TEXT COLLATE "C" NOT NULL,
    target_id BIGINT NOT NULL,
    reason TEXT NOT NULL,
    exact_location TEXT COLLATE "C" NOT NULL,
    reporter_name TEXT COLLATE "pg_c_utf8" NULL,
    reporter_email TEXT COLLATE "C" NULL,
    good_faith_confirmed BOOLEAN NOT NULL,
    reporter_identity_secret BOOLEAN DEFAULT FALSE NOT NULL,
    submitted_by_user_id BIGINT NULL,
    submitted_at TIMESTAMPTZ NOT NULL,
    sla_due_at TIMESTAMPTZ NOT NULL,
    status TEXT COLLATE "C" NOT NULL,
    CONSTRAINT content_reports_track_check
        CHECK (track IN ('DSA_ART16', 'EKERTV_13_IP', 'EKERTV_13_MINOR', 'AUTHORITY_ORDER')),
    CONSTRAINT content_reports_target_type_check
        CHECK (target_type IN ('VEHICLE', 'VEHICLE_PICTURE', 'COMPANY')),
    CONSTRAINT content_reports_status_check
        CHECK (status IN ('OPEN', 'ACTIONED', 'REJECTED', 'RESTORED')),
    CONSTRAINT content_reports_minor_secret_check
        CHECK (track <> 'EKERTV_13_MINOR' OR reporter_identity_secret = TRUE),
    CONSTRAINT content_reports_track_length_check CHECK (char_length(track) <= 32),
    CONSTRAINT content_reports_target_type_length_check CHECK (char_length(target_type) <= 32),
    CONSTRAINT content_reports_exact_location_length_check CHECK (char_length(exact_location) <= 500),
    CONSTRAINT content_reports_reporter_name_length_check CHECK (char_length(reporter_name) <= 120),
    CONSTRAINT content_reports_reporter_email_length_check CHECK (char_length(reporter_email) <= 254),
    CONSTRAINT content_reports_status_length_check CHECK (char_length(status) <= 32)
);
CREATE INDEX content_reports_status_sla_due_idx
    ON content_reports (status, sla_due_at);
CREATE INDEX content_reports_target_idx
    ON content_reports (target_type, target_id);
CREATE INDEX content_reports_submitted_by_user_idx
    ON content_reports (submitted_by_user_id)
    WHERE submitted_by_user_id IS NOT NULL;
