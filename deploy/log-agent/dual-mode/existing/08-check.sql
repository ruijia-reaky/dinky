CREATE TABLE meter_events (
  meter_id INT,
  reading_w INT,
  event_time AS PROCTIME()
) WITH (
  'connector' = 'datagen',
  'rows-per-second' = '20',
  'number-of-rows' = '1300',
  'fields.meter_id.min' = '1',
  'fields.meter_id.max' = '32',
  'fields.reading_w.min' = '100',
  'fields.reading_w.max' = '3500'
);

CREATE TABLE meter_summary (
  window_start TIMESTAMP(3),
  meter_id INT,
  samples BIGINT,
  peak_w INT
) WITH (
  'connector' = 'blackhole'
);

INSERT INTO meter_summary
SELECT TUMBLE_START(event_time, INTERVAL '10' SECOND),
       meter_id, COUNT(*), MAX(reading_w)
FROM meter_events
GROUP BY TUMBLE(event_time, INTERVAL '10' SECOND), meter_id;
