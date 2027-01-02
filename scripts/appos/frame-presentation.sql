-- SPDX-License-Identifier: AGPL-3.0-only
-- Perfetto trace_processor v59-v60 schema; verified locally on v59.1.
-- Use with frame-presentation.textproto.
-- Trace timestamps are trace_processor's normalized clock (ns). Capture bounds use
-- metadata tracing_started_ns/tracing_disabled_ns only when both are positive and
-- ordered; otherwise they fall back to trace_bounds. Perfetto versions differ in
-- metadata keys, stats counters and optional columns; frame-report.py probes the
-- schema first and reports unsupported schema explicitly. Missing samples are never
-- treated as zero.
-- A presented buffer can repeat the same content. No EGL submit is a presentation.
-- Timestamp deduplication does not prove every frame has different content.
-- Exclude warmup and shutdown, align to status polls, and reject ambiguous layers.
-- frame-report.py may inject caller phases at the OPENAVM_EXTRA_WINDOWS and
-- OPENAVM_EXTRA_COUNTER_WINDOWS markers.
CREATE PERFETTO TABLE openavm_window AS
WITH bounds AS (
  SELECT coalesce(min(start_ts),0) AS bound_start,coalesce(max(end_ts),0) AS bound_end
  FROM trace_bounds
), meta AS (
  SELECT
    max(CASE WHEN name='tracing_started_ns' AND int_value>0 THEN int_value END) AS meta_start,
    max(CASE WHEN name='tracing_disabled_ns' AND int_value>0 THEN int_value END) AS meta_end
  FROM metadata
), capture AS (
  SELECT
    CASE WHEN m.meta_start IS NOT NULL AND m.meta_end IS NOT NULL AND m.meta_end>m.meta_start
         THEN m.meta_start ELSE b.bound_start END AS start_ts,
    CASE WHEN m.meta_start IS NOT NULL AND m.meta_end IS NOT NULL AND m.meta_end>m.meta_start
         THEN m.meta_end ELSE b.bound_end END AS end_ts,
    CASE WHEN m.meta_start IS NOT NULL AND m.meta_end IS NOT NULL AND m.meta_end>m.meta_start
         THEN 'metadata' ELSE 'trace_bounds' END AS time_base
  FROM bounds b CROSS JOIN meta m
), b AS (
  SELECT start_ts,end_ts,time_base,
    CASE WHEN end_ts>start_ts THEN end_ts-32000000000 ELSE 0 END AS lo,
    CASE WHEN end_ts>start_ts THEN end_ts-2000000000 ELSE 0 END AS hi,
    coalesce(end_ts-start_ts BETWEEN 34000000000 AND 36000000000,0) AS enough
  FROM capture
), polls AS (
  SELECT count(DISTINCT t.upid) AS sources,min(c.ts) AS first,max(c.ts) AS last,count(*) AS samples
  FROM counter c JOIN process_counter_track t ON t.id=c.track_id CROSS JOIN b
  WHERE t.name='OpenAVM.sessions' AND c.ts BETWEEN b.lo AND b.hi
), measured AS (
  SELECT *,coalesce(sources=1 AND last-first>=29000000000,0) AS aligned
  FROM b CROSS JOIN polls
)
SELECT start_ts,end_ts,time_base,enough,aligned,sources AS poll_sources,
    first AS poll_first,last AS poll_last,samples AS poll_samples,
    CASE WHEN aligned THEN first ELSE lo END AS lo,
    CASE WHEN aligned THEN last ELSE hi END AS hi
FROM measured;

-- Keep the poll-aligned desktop window. For guest-smoke only, also compare
-- the same fixed part of its animation on the guest and the native host.
-- Start the workload 0.75 s into a 35 s trace. Never trim to observed frames.
-- cold_start is the first 3.5 s (cold start/warmup), steady the fixed 27.5 s
-- comparison window, stop the last 4 s (active stop). Request/actual refresh
-- come from OpenAVM.host_vote_hz / OpenAVM.app_hz; when absent the value is
-- reported as unknown, never guessed.
WITH windows AS (
  SELECT 'desktop' AS sample,lo,hi,time_base,start_ts,end_ts FROM openavm_window
  UNION ALL
  SELECT 'steady',start_ts+3500000000,end_ts-4000000000,time_base,start_ts,end_ts FROM openavm_window
  UNION ALL
  SELECT 'cold_start',start_ts,start_ts+3500000000,time_base,start_ts,end_ts FROM openavm_window
  UNION ALL
  SELECT 'stop',end_ts-4000000000,end_ts,time_base,start_ts,end_ts FROM openavm_window
  /* OPENAVM_EXTRA_WINDOWS */
), mode_points AS (
  SELECT sample,name,v FROM (
    SELECT w.sample,t.name AS name,CAST(c.value AS INTEGER) AS v,
      row_number() OVER (PARTITION BY w.sample,t.name ORDER BY c.ts DESC) AS rn
    FROM windows w
    JOIN process_counter_track t ON t.name IN ('OpenAVM.host_vote_hz','OpenAVM.app_hz')
    JOIN counter c ON c.track_id=t.id
    WHERE c.value>0 AND c.ts>=w.start_ts AND c.ts<=w.hi AND w.hi>w.lo
  ) WHERE rn=1
), window_modes AS (
  SELECT sample,
    group_concat(DISTINCT CASE WHEN name='OpenAVM.host_vote_hz' THEN v END ORDER BY v) AS request_hz,
    group_concat(DISTINCT CASE WHEN name='OpenAVM.app_hz' THEN v END ORDER BY v) AS actual_hz
  FROM mode_points GROUP BY sample
), events AS (
  SELECT f.layer_name, f.frame_number, f.name, f.ts + f.dur AS t
  FROM gpu_track g JOIN frame_slice f ON f.track_id=g.id
  WHERE g.scope='graphics_frame_event' AND f.dur>=0
    AND f.name IN ('Queue','Latch','PresentFenceSignaled')
    AND ((instr(f.layer_name,'SurfaceView')>0 AND instr(f.layer_name,'org.openavm/')>0)
         OR instr(f.layer_name,'org.openavm.guestsmoke/org.openavm.guestsmoke.MainActivity')>0)
), per_frame AS (
  SELECT layer_name,frame_number,
    min(t) FILTER (WHERE name='Queue') AS queued,
    CASE WHEN count(*) FILTER (WHERE name='Latch')=1
         THEN min(t) FILTER (WHERE name='Latch') END AS latched,
    min(t) FILTER (WHERE name='PresentFenceSignaled') AS shown,
    count(*) FILTER (WHERE name='PresentFenceSignaled') AS reports,
    count(*) FILTER (WHERE name='Queue') AS submissions
  FROM events GROUP BY layer_name,frame_number
), classified AS (
  SELECT *, queued>lo AND queued<=hi AS q, shown>lo AND shown<=hi AS p,
    frame_number>0 AND queued<=shown AS paired
  FROM per_frame CROSS JOIN windows
), counts AS (
  SELECT sample,layer_name, count(*) FILTER (WHERE q) AS queued_frames,
    count(*) FILTER (WHERE p) AS presented_ids,
    count(*) FILTER (WHERE p AND paired AND NOT q) AS carried,
    count(*) FILTER (WHERE q AND shown IS NULL) AS missing_present,
    count(*) FILTER (WHERE p AND NOT coalesce(paired,0)) AS unpaired,
    sum(CASE WHEN p THEN reports-1 ELSE 0 END) AS repeated_presents,
    sum(CASE WHEN q THEN submissions-1 ELSE 0 END) AS repeated_queues
  FROM classified GROUP BY sample,layer_name
), moments AS (
  SELECT sample,layer_name,shown,count(*) AS ids,
    lag(shown) OVER timeline AS prev, min(frame_number) AS frame_id,
    min(frame_number)-lag(min(frame_number)) OVER timeline AS id_step,
    shown-min(queued) AS queue_to_present,
    -- Keep all presentations when a device omits or duplicates Latch.
    -- Only split latency for a single, ordered triple from the same ID.
    CASE WHEN count(*)=1 AND min(latched) BETWEEN min(queued) AND shown
         THEN min(latched)-min(queued) END AS queue_to_latch,
    CASE WHEN count(*)=1 AND min(latched) BETWEEN min(queued) AND shown
         THEN shown-min(latched) END AS latch_to_present
  FROM classified WHERE p AND paired GROUP BY sample,layer_name,shown
  WINDOW timeline AS (PARTITION BY sample,layer_name ORDER BY shown)
), totals AS (
  SELECT sample,layer_name,count(*) AS distinct_moments,sum(ids-1) AS simultaneous,
    round(percentile((shown-prev)/1e6,50),3) AS p50_ms,
    round(percentile((shown-prev)/1e6,95),3) AS p95_ms,
    round(percentile((shown-prev)/1e6,99),3) AS p99_ms,round(max(shown-prev)/1e6,3) AS max_gap_ms,
    count(*) FILTER (WHERE shown-prev>12000000) AS gaps_over_12ms
  FROM moments GROUP BY sample,layer_name
), continuity AS (
  -- IDs can skip even when the panel presents on every refresh. Their span
  -- is diagnostic only. Never use it as a presented, rendered or dropped count.
  -- A shared timestamp or a backwards step makes the sequence ambiguous.
  SELECT sample,layer_name,max(frame_id)-min(frame_id)+1 AS frame_id_span,
    count(*) FILTER (WHERE id_step=1) AS id_step_1,
    count(*) FILTER (WHERE id_step=2) AS id_step_2,
    count(*) FILTER (WHERE id_step=3) AS id_step_3,
    max(id_step) AS max_id_step,
    round(percentile(queue_to_present/1e6,50),3) AS queue_to_present_p50_ms,
    round(percentile(queue_to_present/1e6,95),3) AS queue_to_present_p95_ms,
    count(queue_to_latch) AS matched_latches,
    round(percentile(queue_to_latch/1e6,50),3) AS queue_to_latch_p50_ms,
    round(percentile(latch_to_present/1e6,50),3) AS latch_to_present_p50_ms
  FROM moments JOIN counts USING(sample,layer_name)
  WHERE unpaired=0 AND repeated_presents=0 AND repeated_queues=0
  GROUP BY sample,layer_name
  HAVING max(ids)=1 AND coalesce(min(id_step),1)>0
), active AS (
  SELECT *,count(*) OVER (PARTITION BY sample) AS active_layers,
    CASE WHEN instr(layer_name,'org.openavm.guestsmoke/')>0 THEN 'host' ELSE 'guest' END AS route
  FROM counts WHERE queued_frames>0 OR presented_ids>0
), layer_list AS (
  SELECT sample,group_concat(DISTINCT layer_name ORDER BY layer_name) AS layers FROM active GROUP BY sample
), desktop_layers AS (
  SELECT layers AS desktop_layers FROM layer_list WHERE sample='desktop'
), stats_check AS (
  -- Perfetto v60 increments its info counter for real PRESENT_FENCE events too.
  SELECT count(*) FILTER (WHERE value>0 AND (severity='data_loss' OR
    name GLOB 'clock_sync_failure*' OR name='invalid_clock_snapshots')) AS warnings,
    sum(value) FILTER (WHERE name='graphics_frame_event_parser_errors') AS parser_info
  FROM stats
)
SELECT enough,aligned,warnings,parser_info,coalesce(active_layers,0) AS active_layers,
    round((hi-lo)*1e-9,4) AS seconds,queued_frames,presented_ids,distinct_moments,
    carried,missing_present,unpaired,repeated_presents,repeated_queues,simultaneous,
    CASE WHEN enough AND hi>lo AND (aligned OR route='host')
              AND warnings=0 AND active_layers=1
              AND ((SELECT desktop_layers FROM desktop_layers) IS NULL
                   OR coalesce(layers,'')=(SELECT desktop_layers FROM desktop_layers))
              AND unpaired=0 AND missing_present=0
              AND repeated_presents=0 AND repeated_queues=0
         THEN round(distinct_moments/((hi-lo)*1e-9),3) END AS present_instants_s,
    p50_ms,p95_ms,p99_ms,max_gap_ms,sample,route,
    frame_id_span,id_step_1,id_step_2,id_step_3,max_id_step,
    queue_to_present_p50_ms,queue_to_present_p95_ms,gaps_over_12ms,
    matched_latches,queue_to_latch_p50_ms,latch_to_present_p50_ms,
    layers,coalesce(request_hz,'unknown') AS request_hz,coalesce(actual_hz,'unknown') AS actual_hz,
    time_base,start_ts,end_ts,
    CASE WHEN enough=0 THEN 'short_trace'
         WHEN hi<=lo THEN 'empty_window'
         WHEN warnings>0 THEN 'stats_warning'
         WHEN coalesce(active_layers,0)=0 THEN 'no_frames'
         WHEN active_layers>1 THEN 'multiple_layers'
         WHEN (SELECT desktop_layers FROM desktop_layers) IS NOT NULL
              AND coalesce(layers,'')!=(SELECT desktop_layers FROM desktop_layers)
              THEN 'layer_changed'
         WHEN unpaired>0 THEN 'unpaired'
         WHEN missing_present>0 THEN 'missing_present'
         WHEN repeated_presents>0 THEN 'duplicate_presents'
         WHEN repeated_queues>0 THEN 'duplicate_queues'
         WHEN coalesce(aligned,0)=0 AND coalesce(route,'')!='host' THEN 'unaligned_polls'
         ELSE 'ok' END AS reason
FROM windows CROSS JOIN (SELECT enough,aligned FROM openavm_window) CROSS JOIN stats_check
LEFT JOIN active USING(sample) LEFT JOIN totals USING(sample,layer_name)
LEFT JOIN continuity USING(sample,layer_name)
LEFT JOIN layer_list USING(sample)
LEFT JOIN window_modes USING(sample)
WHERE NOT (sample='desktop' AND coalesce(route,'')='host')
ORDER BY sample,route;

-- One sessions marker starts each batch. Only report complete, monotone series.
-- Imports and fallbacks are per target and can predate the sampling window.
-- Report the poll-aligned desktop window, the fixed steady window, cold_start
-- (warm-up) and stop (active stop), plus caller phases.
-- Unknown counters carry an explicit reason; never treat missing as zero.
WITH extra_windows AS (
  SELECT CAST(NULL AS TEXT) AS sample,CAST(0 AS INT64) AS lo,CAST(0 AS INT64) AS hi,CAST(0 AS INT64) AS inclusive WHERE 0
  /* OPENAVM_EXTRA_COUNTER_WINDOWS */
), windows AS (
  SELECT 'desktop' AS sample,lo,hi,1 AS inclusive FROM openavm_window
  UNION ALL SELECT 'steady',start_ts+3500000000,end_ts-4000000000,1 FROM openavm_window
  UNION ALL SELECT 'cold_start',start_ts,start_ts+3500000000,0 FROM openavm_window
  UNION ALL SELECT 'stop',end_ts-4000000000,end_ts,1 FROM openavm_window
  UNION ALL SELECT sample,lo,hi,inclusive FROM extra_windows
), points AS (
  SELECT t.upid,substr(t.name,9) AS k,c.value AS v,c.ts,c.id,
    sum(t.name='OpenAVM.sessions') OVER (PARTITION BY t.upid ORDER BY c.ts,c.id) AS poll
  FROM process_counter_track t JOIN counter c ON c.track_id=t.id
  WHERE t.name GLOB 'OpenAVM.*'
), wanted(k) AS (
  VALUES ('sessions'),('pipes'),('bytes_in'),('bytes_out'),('pipe_reads'),('reply_direct_bytes'),
    ('composes'),('compose_posts'),('compose_post_fails'),
    ('asg_created'),('asg_notifications'),('asg_errors'),
    ('native_swaps'),('native_swap_us'),('native_swap_fails'),('egl_lock_us'),
    ('ahb_import'),('ahb_fallback'),('display_reads'),('buffer_reads'),
    ('read_pixels'),('gl_read_bytes'),('gl_read_565'),('gl_read_repacks'),('gl_read_us'),
    ('ahb_read_bytes'),('ahb_read_us'),('ahb_read_fails'),
    ('vk_shared'),('vk_unshared'),('vk_to_gl_bytes'),('gl_to_vk_bytes'),
    ('vk_blocks'),('vk_maps'),('vk_map_errors'),('vk_linear_in'),('vk_linear_out'),
    ('vk_native_releases'),('vk_staged_releases'),('vk_staged_bytes'),
    ('vk_submits'),('vk_cb_imports'),('vk_cb_releases'),('vk_cb_wait_us'),
    ('vk_queue_idle'),('vk_queue_idle_us'),
    ('inputs'),('input_drops'),('dma'),('dma_miss'),('scan_broken'),
    ('surface_fences'),('triggers'),('incs'),('unanswered')
), sessions AS (
  SELECT w.sample,p.upid,p.poll,p.ts
  FROM windows w
  JOIN points p ON p.k='sessions' AND p.ts>=w.lo
       AND (p.ts<w.hi OR (w.inclusive=1 AND p.ts=w.hi))
  WHERE w.hi>w.lo
), expected AS (
  SELECT sample,count(*) AS n,count(DISTINCT upid) AS sources,count(DISTINCT poll) AS polls,
    min(ts) AS first_ts,max(ts) AS last_ts
  FROM sessions GROUP BY sample
), selected AS (
  SELECT s.sample,p.*
  FROM sessions s JOIN points p ON p.upid=s.upid AND p.poll=s.poll
), ordered AS (
  SELECT o.*,lag(o.v) OVER (PARTITION BY o.sample,o.upid,o.k ORDER BY o.poll,o.id) AS prev_v
  FROM selected o
), per_key AS (
  SELECT sample,k,count(*) AS samples,count(DISTINCT poll) AS polls,
    count(DISTINCT upid) AS sources,
    sum(CASE WHEN v IS NULL THEN 1 ELSE 0 END) AS nulls,
    min(v) AS min_v,max(v) AS max_v,
    sum(CASE WHEN prev_v IS NOT NULL AND v<prev_v THEN 1 ELSE 0 END) AS regressions
  FROM ordered GROUP BY sample,k
), combined AS (
  SELECT w.k,ww.sample,ww.lo,ww.hi,
    coalesce(pk.samples,0) AS samples,coalesce(pk.polls,0) AS polls,
    coalesce(pk.sources,0) AS sources,coalesce(pk.nulls,0) AS nulls,
    pk.min_v,pk.max_v,coalesce(pk.regressions,0) AS regressions,
    coalesce(e.n,0) AS expected,coalesce(e.polls,0) AS expected_polls,
    coalesce(e.sources,0) AS expected_sources,e.first_ts,e.last_ts,
    ow.enough,coalesce(ow.aligned,0) AS aligned,coalesce(ow.poll_sources,0) AS poll_sources,
    (ww.hi>ww.lo) AS positive
  FROM wanted w CROSS JOIN windows ww CROSS JOIN openavm_window ow
  LEFT JOIN expected e ON e.sample=ww.sample
  LEFT JOIN per_key pk ON pk.sample=ww.sample AND pk.k=w.k
), checked AS (
  SELECT *,
    (enough=1 AND aligned=1 AND positive=1 AND expected>0 AND samples>0 AND sources=1
     AND samples=expected AND polls=expected_polls AND nulls=0 AND min_v>=0
     AND regressions=0) AS valid,
    CASE WHEN enough=0 THEN 'short_trace'
         WHEN poll_sources=0 THEN 'missing_sessions'
         WHEN poll_sources>1 THEN 'multiple_sources'
         WHEN aligned=0 THEN 'unaligned_polls'
         WHEN positive=0 THEN 'empty_window'
         WHEN expected=0 THEN 'missing_sessions'
         WHEN samples=0 THEN 'missing_counter'
         WHEN sources>1 THEN 'multiple_sources'
         WHEN samples!=expected OR polls!=expected_polls THEN 'missing_or_duplicate_polls'
         WHEN nulls>0 THEN 'null_value'
         WHEN min_v<0 THEN 'negative_value'
         WHEN regressions>0 THEN 'counter_regressed'
         ELSE 'ok' END AS reason
  FROM combined
)
SELECT sample,k,samples,round((hi-lo)*1e-9,4) AS window_s,
    round((last_ts-first_ts)*1e-9,4) AS observed_s,
    CASE WHEN valid THEN max_v END AS session_total,
    CASE WHEN valid THEN max_v-min_v END AS window_change,
    CASE WHEN valid THEN 'ok' ELSE 'unknown' END AS status,
    reason
FROM checked ORDER BY sample,k;
