# ICMP ingestion

POC / NOT_CERTIFIED.

Core validates Sensor `icmp_observation_v1` records with the existing ICMP decoder, including tenant, Sensor, and entity scope. Valid ICMP records are accepted alone or mixed with other supported telemetry, and publish through the existing Kafka transaction before acknowledgement.

Each ICMP record produces:

- `icmp.evidence`: value 1, one recorded ICMP observation. Its labels retain the complete validated envelope, status, quality, and any collection error code.
- `icmp.packet_loss_pct`: packet loss percentage, only when the Sensor supplied it.
- `icmp.rtt_avg_micros`: average round-trip time in microseconds, only when the Sensor supplied it.

These three metrics are readable through the existing metric observation API with `valueKind=NUMERIC`. Quality maps to GOOD = 1, PARTIAL = 2, and UNKNOWN = 0. Collection failures and unreachable probes do not create missing packet-loss or round-trip values and do not assert that a device is down. Invalid ICMP records reject the whole batch before reservation or publication.

No database migration or new dependency is required.
