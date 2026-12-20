-- V4 · 统一 corporate_events / corporate_event_coverage 时间戳格式（ISO-8601 UTC TEXT）
--
-- 背景：旧写入把 java.sql.Timestamp 绑定成 epoch 毫秒整数（SQLite 下实际存 integer），
-- 与库内其他 TEXT 时间戳（如 fin_data.fetched_at / universe.added_at）混用。
-- 新写入契约（CorporateEventStore）改为 Instant.now().toString() → ISO-8601 UTC TEXT；
-- 本迁移把存量整数（以及 SQLite CURRENT_TIMESTAMP 形态的文本）统一成 ISO UTC。

UPDATE corporate_events
   SET created_at = strftime('%Y-%m-%dT%H:%M:%fZ', created_at / 1000.0, 'unixepoch')
 WHERE typeof(created_at) IN ('integer', 'real');

UPDATE corporate_events
   SET created_at = strftime('%Y-%m-%dT%H:%M:%fZ', created_at)
 WHERE typeof(created_at) = 'text'
   AND created_at GLOB '????-??-?? ??:??:??*';

UPDATE corporate_event_coverage
   SET checked_at = strftime('%Y-%m-%dT%H:%M:%fZ', checked_at / 1000.0, 'unixepoch')
 WHERE typeof(checked_at) IN ('integer', 'real');

UPDATE corporate_event_coverage
   SET checked_at = strftime('%Y-%m-%dT%H:%M:%fZ', checked_at)
 WHERE typeof(checked_at) = 'text'
   AND checked_at GLOB '????-??-?? ??:??:??*';
