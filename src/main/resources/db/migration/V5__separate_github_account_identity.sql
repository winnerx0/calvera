ALTER TABLE users RENAME COLUMN username TO legacy_username;
ALTER TABLE users ALTER COLUMN legacy_username DROP NOT NULL;
ALTER TABLE users ADD COLUMN github_account_id BIGINT UNIQUE;

UPDATE users SET name = LEFT(legacy_username, 100) WHERE name IS NULL OR BTRIM(name) = '';
ALTER TABLE users ALTER COLUMN name SET NOT NULL;
