\set ON_ERROR_STOP

SET SESSION AUTHORIZATION 'tms';
BEGIN;

-- Remove unused system attributes
DELETE FROM iris.system_attribute WHERE name IN (
    'email_rate_limit_hours',
    'email_sender_server',
    'email_smtp_host'
);

COMMIT;
