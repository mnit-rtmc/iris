\set ON_ERROR_STOP

SET SESSION AUTHORIZATION 'tms';
BEGIN;

-- Remove unused system attributes
DELETE FROM iris.system_attribute WHERE name IN (
    'email_rate_limit_hours',
    'email_sender_server',
    'email_smtp_host'
);

-- Update gate arm event descriptions
UPDATE event.event_description SET description = 'Gate Arm SYSTEM DISABLE'
    WHERE event_desc_id = 308;
INSERT INTO event.event_description (event_desc_id, description) VALUES
    (309, 'Gate Arm COMM FAIL'),
    (310, 'Gate Arm CONFLICT OPEN'),
    (311, 'Gate Arm CONFLICT CLOSED');

COMMIT;
