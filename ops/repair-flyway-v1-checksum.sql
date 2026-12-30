-- Normalize the V1 checksum shipped in commit 09284cb. Its only schema
-- difference was the omitted webhook table that V3 drops if present.
DO $$
DECLARE
    migration RECORD;
BEGIN
    SELECT installed_rank, script, type, checksum, success
    INTO STRICT migration
    FROM flyway_schema_history
    WHERE version = '1'
    FOR UPDATE;

    IF migration.script <> 'V1__init.sql' OR migration.type <> 'SQL'
        OR migration.success IS DISTINCT FROM TRUE THEN
        RAISE EXCEPTION 'Expected one successful V1__init.sql migration';
    END IF;

    IF migration.checksum = -937014275 THEN
        RAISE NOTICE 'Calvera V1 already has the canonical checksum';
        RETURN;
    END IF;

    IF migration.checksum IS DISTINCT FROM 1327575631 THEN
        RAISE EXCEPTION 'Unexpected Calvera V1 checksum: %', migration.checksum;
    END IF;

    IF to_regclass('wehbook_secrets') IS NOT NULL THEN
        RAISE EXCEPTION 'The legacy V1 checksum is inconsistent with the existing webhook table';
    END IF;

    UPDATE flyway_schema_history
    SET checksum = -937014275
    WHERE installed_rank = migration.installed_rank;
END $$;
