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

-- Rework email events
DROP VIEW email_event_view;

ALTER TABLE event.email_event DROP COLUMN subject;
ALTER TABLE event.email_event ADD COLUMN user_id VARCHAR(15);

CREATE VIEW email_event_view AS
    SELECT ev.id, event_date, ed.description, message, user_id
    FROM event.email_event ev
    JOIN event.event_description ed ON ev.event_desc = ed.event_desc_id;
GRANT SELECT ON email_event_view TO PUBLIC;

COMMIT;
