-- V4: when a user's password was last changed or reset (issue #83).

-- JWTs issued before that moment are rejected. NULL: not changed since this column exists, so
-- tokens issued before the upgrade keep working.
ALTER TABLE users ADD COLUMN IF NOT EXISTS password_changed_at TIMESTAMPTZ;
