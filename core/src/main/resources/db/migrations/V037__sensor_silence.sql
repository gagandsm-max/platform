-- A Sensor that stops calling opens one incident. Its notification has no alert behind it.

CREATE TABLE IF NOT EXISTS platform.sensor_contact (
    sensor_id VARCHAR(128) PRIMARY KEY,
    tenant_id UUID NOT NULL,
    last_contact_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT fk_sensor_contact_sensor
        FOREIGN KEY (tenant_id, sensor_id) REFERENCES platform.sensor (tenant_id, sensor_id) ON DELETE CASCADE
);

ALTER TABLE platform.incident ALTER COLUMN root_entity_id DROP NOT NULL;
ALTER TABLE platform.incident ADD COLUMN sensor_id VARCHAR(128) NULL;
ALTER TABLE platform.incident ADD COLUMN unmonitored_devices INT NULL;
ALTER TABLE platform.incident ADD CONSTRAINT chk_incident_subject
    CHECK ((root_entity_id IS NULL) <> (sensor_id IS NULL));

ALTER TABLE platform.alert_notify_delivery ALTER COLUMN alert_id DROP NOT NULL;
ALTER TABLE platform.alert_notify_delivery ADD COLUMN incident_id UUID NULL REFERENCES platform.incident (incident_id);
ALTER TABLE platform.alert_notify_delivery ADD CONSTRAINT chk_alert_notify_subject
    CHECK ((alert_id IS NULL) <> (incident_id IS NULL));
CREATE UNIQUE INDEX IF NOT EXISTS uq_alert_notify_incident
    ON platform.alert_notify_delivery (tenant_id, incident_id, event_kind, channel) WHERE incident_id IS NOT NULL;
