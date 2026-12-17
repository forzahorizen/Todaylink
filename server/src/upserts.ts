/**
 * 幂等写入 SQL（集中定义，便于单测直接复用同一份语句）。
 *
 * 1.5.4 起 memos / trips / stays 的主键是 **(user_id, id)** 复合键：
 * 同一个 id 在两个账号下是两行，互不影响；冲突目标必须写复合列，
 * 否则 SQLite 会报 "ON CONFLICT clause does not match any PRIMARY KEY"。
 *
 * 同用户重算同一个 id 仍然更新；跨用户同 id 现在是**各存一行**，
 * 不再有覆盖或丢弃。
 */

export const MEMO_UPSERT_SQL = `
  INSERT INTO memos (id, user_id, title, content, kind, plan_date, done, pinned, updated_at, deleted)
  VALUES (?,?,?,?,?,?,?,?,?,?)
  ON CONFLICT(user_id, id) DO UPDATE SET
    title=excluded.title,
    content=excluded.content,
    kind=excluded.kind,
    plan_date=excluded.plan_date,
    done=excluded.done,
    pinned=excluded.pinned,
    updated_at=excluded.updated_at,
    deleted=excluded.deleted
  WHERE excluded.updated_at > memos.updated_at
`;

export const TRIP_UPSERT_SQL = `
  INSERT INTO trips (id, user_id, start_ts, end_ts, distance_m, duration_ms, mode, polyline)
  VALUES (?,?,?,?,?,?,?,?)
  ON CONFLICT(user_id, id) DO UPDATE SET
    start_ts=excluded.start_ts,
    end_ts=excluded.end_ts,
    distance_m=excluded.distance_m,
    duration_ms=excluded.duration_ms,
    mode=excluded.mode,
    polyline=excluded.polyline
`;

export const STAY_UPSERT_SQL = `
  INSERT INTO stays (id, user_id, arrival_ts, departure_ts, lat, lon, radius_m, address)
  VALUES (?,?,?,?,?,?,?,?)
  ON CONFLICT(user_id, id) DO UPDATE SET
    arrival_ts=excluded.arrival_ts,
    departure_ts=excluded.departure_ts,
    lat=excluded.lat,
    lon=excluded.lon,
    radius_m=excluded.radius_m,
    address=excluded.address
`;
