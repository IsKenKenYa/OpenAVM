-- SPDX-License-Identifier: AGPL-3.0-only
-- Perfetto trace_processor v60. Use with frame-presentation.textproto.
-- A presented buffer can repeat the same content. No EGL submit is a presentation.
-- Exclude warmup and shutdown, align to status polls, and reject ambiguous layers.
CREATE PERFETTO TABLE openavm_window AS
WITH capture AS (
  -- SurfaceFlinger can replay old fences. Measure the recording, not event history.
  SELECT coalesce((SELECT int_value FROM metadata WHERE name='tracing_started_ns'),t.start_ts) AS start_ts,
     coalesce((SELECT int_value FROM metadata WHERE name='tracing_disabled_ns'),t.end_ts) AS end_ts
  FROM trace_bounds t
), b AS (
  SELECT start_ts,end_ts,end_ts-32000000000 AS lo,end_ts-2000000000 AS hi,
    end_ts-start_ts BETWEEN 34000000000 AND 36000000000 AS enough
  FROM capture
), polls AS (
  SELECT count(DISTINCT t.upid) AS sources,min(c.ts) AS first,max(c.ts) AS last
  FROM counter c JOIN process_counter_track t ON t.id=c.track_id CROSS JOIN b
  WHERE t.name='OpenAVM.sessions' AND c.ts BETWEEN b.lo AND b.hi
), measured AS (
  SELECT *,sources=1 AND last-first>=29000000000 AS aligned FROM b CROSS JOIN polls
)
SELECT start_ts,end_ts,enough,aligned, CASE WHEN aligned THEN first ELSE lo END AS lo,
    CASE WHEN aligned THEN last ELSE hi END AS hi
FROM measured;

-- Keep the poll-aligned desktop window. For guest-smoke only, also compare
-- the same fixed part of its animation on the guest and the native host.
-- Start the workload 0.75 s into a 35 s trace. Never trim to observed frames.
WITH windows AS (
  SELECT 'desktop' AS sample,lo,hi FROM openavm_window
  UNION ALL
  SELECT 'steady',start_ts+3500000000,end_ts-4000000000 FROM openavm_window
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
    CASE WHEN enough AND (aligned OR (sample='steady' AND route='host'))
              AND warnings=0 AND active_layers=1
              AND unpaired=0 AND repeated_presents=0 AND repeated_queues=0
         THEN round(distinct_moments/((hi-lo)*1e-9),3) END AS present_instants_s,
    p50_ms,p95_ms,p99_ms,max_gap_ms,sample,route,
    frame_id_span,id_step_1,id_step_2,id_step_3,max_id_step,
    queue_to_present_p50_ms,queue_to_present_p95_ms,gaps_over_12ms,
    matched_latches,queue_to_latch_p50_ms,latch_to_present_p50_ms
FROM windows CROSS JOIN (SELECT enough,aligned FROM openavm_window) CROSS JOIN stats_check
LEFT JOIN active USING(sample) LEFT JOIN totals USING(sample,layer_name)
LEFT JOIN continuity USING(sample,layer_name)
WHERE sample='steady' OR route IS NOT 'host'
ORDER BY sample,route;

-- One sessions marker starts each batch. Only report complete, monotone series.
-- Imports and fallbacks are per target and can predate the sampling window.
WITH points AS (
  SELECT t.upid,substr(t.name,9) AS k,c.value AS v,c.ts,c.id,
    sum(t.name='OpenAVM.sessions') OVER (PARTITION BY t.upid ORDER BY c.ts,c.id) AS poll
  FROM process_counter_track t JOIN counter c ON c.track_id=t.id
  WHERE t.name GLOB 'OpenAVM.*'
), selected AS (
  SELECT p.*, p.v-lag(p.v) OVER (PARTITION BY p.upid,p.k ORDER BY p.poll,p.id) AS delta
  FROM points p JOIN points s USING(upid,poll) CROSS JOIN openavm_window w
  WHERE s.k='sessions' AND s.ts BETWEEN w.lo AND w.hi AND w.aligned
), expected AS (
  SELECT count(*) AS n FROM selected WHERE k='sessions'
)
SELECT k,count(*) AS samples,
    CASE WHEN count(DISTINCT upid)=1 AND count(*)=n AND count(DISTINCT poll)=n
              AND min(v)>=0 AND min(delta)>=0 THEN max(v) END AS session_total,
    CASE WHEN count(DISTINCT upid)=1 AND count(*)=n AND count(DISTINCT poll)=n
              AND min(v)>=0 AND min(delta)>=0 THEN max(v)-min(v) END AS window_change
FROM selected CROSS JOIN expected
WHERE k IN ('sessions','bytes_in','bytes_out','pipe_reads','reply_direct_bytes','composes','compose_posts','compose_post_fails',
            'asg_created','asg_notifications','asg_errors',
            'native_swaps','native_swap_us','native_swap_fails','egl_lock_us',
            'ahb_import','ahb_fallback','display_reads','buffer_reads',
            'read_pixels','gl_read_bytes','gl_read_565','gl_read_repacks','gl_read_us',
            'ahb_read_bytes','ahb_read_us','ahb_read_fails',
            'vk_shared','vk_unshared','vk_to_gl_bytes','gl_to_vk_bytes',
            'vk_blocks','vk_maps','vk_map_errors','vk_linear_in','vk_linear_out',
            'vk_native_releases','vk_staged_releases','vk_staged_bytes',
            'vk_submits','vk_cb_imports','vk_cb_releases','vk_cb_wait_us',
            'vk_queue_idle','vk_queue_idle_us',
            'inputs','input_drops','dma_miss','scan_broken','unanswered')
GROUP BY k ORDER BY k;
