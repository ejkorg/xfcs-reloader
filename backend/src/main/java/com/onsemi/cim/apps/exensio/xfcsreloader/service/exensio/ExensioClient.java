package com.onsemi.cim.apps.exensio.xfcsreloader.service.exensio;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.onsemi.cim.apps.exensio.xfcsreloader.config.ExensioProperties;
import com.onsemi.cim.apps.exensio.xfcsreloader.entity.ReloadPendingFileEntity;
import com.onsemi.cim.apps.exensio.xfcsreloader.util.FilenameParser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * HTTP client for the Exensio API.
 *
 * <p>Confirmation lookup flow (mirrors exensioreload):</p>
 * <ul>
 *   <li>Per-schema token management (PRODUCTION / SANDBOX are separate sessions)</li>
 *   <li>Raw-SQL primary via {@code POST /v1/key/raw-sql} (Oracle SQL against op_log/lot/
 *       program/wf_log/wafer/df_export)</li>
 *   <li>Fallback to {@code POST /v1/key/lot-wafer-lookup} when raw-SQL finds nothing or errors</li>
 *   <li>Retry loop with exponential backoff for transient failures (429, 5xx, I/O)</li>
 *   <li>Automatic token invalidation and re-login on HTTP 401</li>
 *   <li>DP_LOG error probing for load-failure detection</li>
 *   <li>Data verification via verifyAndEnrich for parametric/defect classes</li>
 * </ul>
 */
@Service
public class ExensioClient {

    private static final Logger log = LoggerFactory.getLogger(ExensioClient.class);

    private static final int MAX_ATTEMPTS = 3;
    private static final long BASE_DELAY_MS = 1_000L;

    private final ExensioProperties props;
    private final ExensioAuthService authService;
    private final HttpClient httpClient;
    private final ObjectMapper objectMapper;

    public ExensioClient(ExensioProperties props,
                         ExensioAuthService authService,
                         ObjectMapper objectMapper) {
        this.props = props;
        this.authService = authService;
        this.httpClient = HttpClient.newBuilder()
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(Duration.ofSeconds(10))
                .build();
        this.objectMapper = objectMapper;
    }

    /**
     * Performs a batch lot/wafer confirmation lookup for pending files, grouped by Exensio schema.
     *
     * <p>Uses {@code pgc_key = 2} (Final Test) by default. Callers that know the session's
     * area/testerType should use {@link #lotWaferLookupBatch(List, int)}.</p>
     *
     * <p>Records whose {@code destinationFolder} is PRODUCTION are queried against the
     * PRODUCTION schema; SANDBOX against SANDBOX. Records with no destination folder
     * are returned as ERROR immediately — the monitor must detect the destination before
     * calling this.</p>
     */
    public List<BatchLookupResult.RecordUpdate> lotWaferLookupBatch(List<ReloadPendingFileEntity> records) {
        return lotWaferLookupBatch(records, ExensioPgcKeyResolver.PGC_KEY_FT);
    }

    /**
     * Performs a batch lot/wafer confirmation lookup for pending files, grouped by Exensio schema,
     * using the supplied {@code pgc_key}.
     *
     * @param records pending files awaiting Exensio confirmation
     * @param pgcKey  program-group-class key derived from the session's area/testerType
     * @return per-file updates (DONE / NOT_FOUND / ERROR)
     */
    public List<BatchLookupResult.RecordUpdate> lotWaferLookupBatch(List<ReloadPendingFileEntity> records, int pgcKey) {
        List<BatchLookupResult.RecordUpdate> combinedUpdates = new ArrayList<>();

        // Partition by resolved schema — each schema needs its own authenticated session.
        Map<String, List<ReloadPendingFileEntity>> bySchema = records.stream()
                .filter(r -> r.getDestinationFolder() != null)
                .collect(Collectors.groupingBy(r ->
                        props.resolvedDbschemaForDestination(r.getDestinationFolder())));

        for (Map.Entry<String, List<ReloadPendingFileEntity>> entry : bySchema.entrySet()) {
            String schema = entry.getKey();
            List<ReloadPendingFileEntity> batch = entry.getValue();
            log.debug("[ExensioClient] Querying schema={} for {} records", schema, batch.size());
            BatchLookupResult result = lotWaferLookupBatchForSchema(schema, batch, pgcKey);
            combinedUpdates.addAll(result.mapToRecordUpdates(batch));
        }

        // Records with no destination folder yet — return ERROR so monitor retries later.
        records.stream().filter(r -> r.getDestinationFolder() == null).forEach(pf -> {
            log.warn("[ExensioClient] No destination folder set for '{}' — cannot determine schema", pf.getAbsPath());
            combinedUpdates.add(new BatchLookupResult.RecordUpdate(
                    pf.getAbsPath(), BatchLookupResult.UpdateType.ERROR, null, null,
                    "Destination folder not yet determined (PRODUCTION or SANDBOX)",
                    null, null, null, null, null, null));
        });

        return combinedUpdates;
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Internal: retry loop (mirrors exensioreload lotWaferLookupBatch)
    // ─────────────────────────────────────────────────────────────────────────

    private BatchLookupResult lotWaferLookupBatchForSchema(String schema,
                                                           List<ReloadPendingFileEntity> records,
                                                           int pgcKey) {
        String traceId = UUID.randomUUID().toString().substring(0, 8);
        String token = null;
        boolean refreshToken = true;
        BatchLookupResult lastResult = null;

        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            if (refreshToken) {
                try {
                    token = authService.getToken(schema);
                    refreshToken = false;
                } catch (ExensioAuthService.ExensioAuthException e) {
                    log.warn("[ExensioClient] Auth failed (schema={}, traceId={}): {}", schema, traceId, e.getMessage());
                    return new BatchLookupResult("Auth failed for " + schema + ": " + e.getMessage());
                }
            }

            lastResult = doConfirmationLookup(schema, records, token, pgcKey, traceId);

            if (lastResult.isSuccess()) {
                return lastResult;
            }

            String error = lastResult.getErrorMessage();

            if (error != null && error.contains("HTTP 401")) {
                log.debug("[ExensioClient] 401 on attempt {} (schema={}, traceId={}), invalidating token and retrying",
                        attempt, schema, traceId);
                authService.invalidateToken(schema);
                refreshToken = true;
                // no delay — retry immediately with fresh token
                continue;
            }

            if (isTransientError(error)) {
                if (attempt < MAX_ATTEMPTS) {
                    long delay = BASE_DELAY_MS * (1L << (attempt - 1)); // exponential: 1s, 2s, 4s
                    log.warn("[ExensioClient] Transient error on attempt {}/{} (schema={}, traceId={}): {}. Retrying in {}ms.",
                            attempt, MAX_ATTEMPTS, schema, traceId, error, delay);
                    try { Thread.sleep(delay); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return new BatchLookupResult("Interrupted during retry");
                    }
                    continue;
                }
            }

            // Non-transient, non-401 error — fail fast.
            break;
        }

        return lastResult != null ? lastResult : new BatchLookupResult("Unknown error");
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Raw-SQL primary, then lot-wafer-lookup fallback
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Attempts confirmation via the raw-SQL endpoint first, then falls back to the
     * lot-wafer-lookup endpoint when raw-SQL finds nothing (or is disabled).
     *
     * <p>Updated to try filename-based discovery (raw_file JOIN op_log via rawfile_key)
     * before raw-SQL, matching the exensioreload pattern where the file's filename
     * and insert_time are the primary identifiers.</p>
     */
    private BatchLookupResult doConfirmationLookup(String schema,
                                                    List<ReloadPendingFileEntity> records,
                                                    String token,
                                                    int pgcKey,
                                                    String traceId) {
        // Step 1: Filename-based discovery (primary, mirrors exensioreload)
        Map<String, LoadedRow> filenameMatches = findLoadedByFilename(records, schema, pgcKey);
        if (!filenameMatches.isEmpty()) {
            log.info("[ExensioClient] Filename-based discovery found {} matches (schema={}, traceId={})",
                    filenameMatches.size(), schema, traceId);
            return convertLoadedRowsToBatchResult(filenameMatches, records);
        }

        // Step 2: Raw-SQL fallback
        if (props.isPreferRawSql()) {
            BatchLookupResult rawSqlResult = doRawSqlLookupBatch(schema, records, token, pgcKey, traceId);
            if (rawSqlResult.isSuccess() && !rawSqlResult.getLots().isEmpty()) {
                log.info("[ExensioClient] Raw-SQL found results (schema={}, lots={}, traceId={})",
                        schema, rawSqlResult.getLots().size(), traceId);
                return rawSqlResult;
            }
            if (rawSqlResult.isSuccess()) {
                log.debug("[ExensioClient] Raw-SQL returned empty (schema={}, traceId={}) — falling back to lot-wafer-lookup",
                        schema, traceId);
            } else {
                log.warn("[ExensioClient] Raw-SQL failed (schema={}, traceId={}): {} — falling back to lot-wafer-lookup",
                        schema, traceId, rawSqlResult.getErrorMessage());
            }
        }

        return doLotWaferLookupBatch(schema, records, token, pgcKey, traceId);
    }

    /**
     * Converts LoadedRow matches from filename-based discovery into a BatchLookupResult.
     *
     * <p>Each LoadedRow is matched back to its source {@link ReloadPendingFileEntity} by
     * filename prefix, so the resulting {@code lot_id} values match what
     * {@link #mapToRecordUpdates(List)} expects.</p>
     */
    private BatchLookupResult convertLoadedRowsToBatchResult(Map<String, LoadedRow> matches,
                                                              List<ReloadPendingFileEntity> records) {
        // The current-attempt query returns the request's absPath as REC_ID. Preserve that
        // exact correlation instead of re-matching by a filename prefix, which can be
        // ambiguous when Exensio prepends an id or two source files share a long prefix.
        Map<String, ReloadPendingFileEntity> recordsByPath = records.stream()
                .filter(r -> r.getAbsPath() != null)
                .collect(Collectors.toMap(
                        ReloadPendingFileEntity::getAbsPath,
                        r -> r,
                        (left, right) -> left,
                        LinkedHashMap::new));

        // Group matched files by userLotId (upper) to build lot-level results
        Map<String, BatchLookupResult.LotResult> byLotId = new LinkedHashMap<>();
        for (Map.Entry<String, LoadedRow> entry : matches.entrySet()) {
            ReloadPendingFileEntity pf = recordsByPath.get(entry.getKey());
            if (pf == null) continue;
            String lotId = pf.getUserLotId();
            if (lotId == null || lotId.isBlank()) lotId = "UNKNOWN";

            LoadedRow row = entry.getValue();
            final String finalLotId = lotId;
            final long finalLotKey = row.lotKey();
            final long finalPgKey = row.pgKey();
            BatchLookupResult.LotResult lotResult = byLotId.computeIfAbsent(
                    finalLotId.toUpperCase(Locale.ROOT),
                    k -> new BatchLookupResult.LotResult(finalLotId, finalLotKey, finalPgKey, new ArrayList<>()));

            lotResult.wafers().add(new BatchLookupResult.LotResult.WaferResult(
                    "", row.lgKey(), row.pgKey(), null,
                    row.insertTime(), row.fileName(), row.schemaName()));
        }

        return new BatchLookupResult(new ArrayList<>(byLotId.values()));
    }

    /**
     * Extracts a lot identifier from an Exensio filename for display purposes.
     * Falls back to the full filename prefix when no lot pattern is recognized.
     */
    private String extractLotFromFilename(String fileName) {
        if (fileName == null || fileName.isBlank()) return "UNKNOWN";
        String base = fileName.trim();
        int dot = base.lastIndexOf('.');
        if (dot > 0) base = base.substring(0, dot);
        return base;
    }

    /**
     * Executes a single raw-SQL batch query for all lots in this schema group.
     *
     * <p>Mirrors exensioreload's raw-SQL confirmation query: joins {@code op_log}/{@code lot}/
     * {@code program}/{@code wf_log}/{@code wafer}/{@code df_export}, filters by {@code pgc_key},
     * lot ID (upper/lower), optional wafer ID, and optional filename token.</p>
     */
    private BatchLookupResult doRawSqlLookupBatch(String schema,
                                                   List<ReloadPendingFileEntity> records,
                                                   String token,
                                                   int pgcKey,
                                                   String traceId) {
        try {
            String sql = buildBatchRawSql(records, pgcKey);
            if (sql == null) {
                return new BatchLookupResult("No valid lot ids in batch (schema=" + schema + ")");
            }

            String url = props.resolvedBaseUrl().replaceAll("/$", "") + "/v1/key/raw-sql";

            ObjectNode body = objectMapper.createObjectNode();
            body.put("sql", sql);

            log.info("[ExensioClient] POST raw-sql (schema={}, traceId={})", schema, traceId);
            log.debug("[ExensioClient] raw-sql SQL (traceId={}):\n{}", traceId, sql);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(props.getRawSqlTimeoutSeconds()))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());

            if (response.statusCode() == 401) {
                return new BatchLookupResult("HTTP 401");
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new BatchLookupResult("HTTP " + response.statusCode());
            }

            return parseRawSqlResponse(response.body());
        } catch (Exception e) {
            log.warn("[ExensioClient] Raw-SQL request failed (schema={}, traceId={}): {}",
                    schema, traceId, e.getMessage());
            return new BatchLookupResult("Raw-SQL error: " + e.getMessage());
        }
    }

    /**
     * Builds a single Oracle SQL statement that ORs one predicate block per record.
     * Each block filters by {@code pgc_key}, lot ID (upper+lower), optional wafer
     * (wf_id upper/lower/padded + wf_num), and optional filename token.
     */
    private String buildBatchRawSql(List<ReloadPendingFileEntity> records, int pgcKey) {
        List<String> clauses = new ArrayList<>();
        for (ReloadPendingFileEntity r : records) {
            String lot = r.getUserLotId();
            if (lot == null || lot.isBlank()) {
                continue;
            }
            String cleanLot = lot.trim();
            String wafer = FilenameParser.parseWaferId(r.getFileName());
            String filenameToken = filenameToken(r.getFileName());

            StringBuilder clause = new StringBuilder();
            clause.append("(ol.pgc_key = ").append(pgcKey)
                    .append(" AND l.lot_id IN ('")
                    .append(escapeSql(cleanLot.toUpperCase(Locale.ROOT)))
                    .append("', '")
                    .append(escapeSql(cleanLot.toLowerCase(Locale.ROOT)))
                    .append("')");

            if (wafer != null && !wafer.isBlank()) {
                String cleanWafer = stripWaferPrefix(wafer);
                String paddedWafer = zeroPadWafer(cleanWafer);
                clause.append(" AND (w.wf_id IN ('")
                        .append(escapeSql(cleanWafer.toUpperCase(Locale.ROOT)))
                        .append("', '")
                        .append(escapeSql(cleanWafer.toLowerCase(Locale.ROOT)))
                        .append("', '")
                        .append(escapeSql(paddedWafer.toUpperCase(Locale.ROOT)))
                        .append("', '")
                        .append(escapeSql(paddedWafer.toLowerCase(Locale.ROOT)))
                        .append("')");
                try {
                    int waferNum = Integer.parseInt(cleanWafer);
                    clause.append(" OR w.wf_num = ").append(waferNum);
                } catch (NumberFormatException ignored) {
                }
                clause.append(")");
            }

            if (filenameToken != null && !filenameToken.isBlank()) {
                clause.append(" AND UPPER(NVL(de.file_name,'')) LIKE '%")
                        .append(escapeLike(filenameToken.toUpperCase(Locale.ROOT)))
                        .append("%'");
            }

            // Time window: the Exensio load must have been inserted after the file was
            // (re)staged for reload, and within maxLookupWindowMinutes of that time.
            // process_datetime (re-stage) <= ol.insert_time < process_datetime + window.
            if (r.getCreatedAt() != null) {
                String refTime = oracleTimestamp(r.getCreatedAt());
                clause.append(" AND ol.insert_time >= TO_TIMESTAMP('")
                        .append(refTime)
                        .append("', 'YYYY-MM-DD HH24:MI:SS')");
                clause.append(" AND ol.insert_time < TO_TIMESTAMP('")
                        .append(refTime)
                        .append("', 'YYYY-MM-DD HH24:MI:SS') + NUMTODSINTERVAL(")
                        .append(props.getMaxLookupWindowMinutes())
                        .append(", 'MINUTE')");
            }

            clause.append(")");
            clauses.add(clause.toString());
        }

        if (clauses.isEmpty()) {
            return null;
        }

        return "SELECT lot_id, wafer_id, lot_key, wafer_key, pg_key, ppid, file_name FROM (" +
                " SELECT l.lot_id AS lot_id, NVL(w.wf_id,'') AS wafer_id," +
                "  ol.lot_key AS lot_key, NVL(w.wf_key,0) AS wafer_key," +
                "  NVL(ol.pg_key,0) AS pg_key, NVL(p.ppid,'') AS ppid," +
                "  NVL(de.file_name,'') AS file_name" +
                "  FROM op_log ol" +
                "  JOIN lot l ON l.lot_key = ol.lot_key" +
                "  JOIN program p ON p.pg_key = ol.pg_key" +
                "  LEFT JOIN wf_log wfl ON wfl.lg_key = ol.lg_key" +
                "  LEFT JOIN wafer w ON w.wf_key = wfl.wf_key" +
                "  LEFT JOIN df_export de ON de.lg_key = ol.lg_key AND (w.wf_key IS NULL OR de.wf_key = w.wf_key)" +
                "  WHERE (" + String.join(" OR ", clauses) + ")" +
                "  ORDER BY ol.end_time DESC" +
                ") WHERE ROWNUM <= " + props.getRawSqlRowLimit();
    }

    /**
     * Parses the raw-SQL JSON response (either a bare array or wrapped in {@code rows})
     * into a {@link BatchLookupResult}, grouping wafer rows by lot.
     */
    private BatchLookupResult parseRawSqlResponse(String body) {
        try {
            JsonNode root = objectMapper.readTree(body);
            JsonNode rows;
            if (root.isArray()) {
                rows = root;
            } else if (root.path("rows").isArray()) {
                rows = root.path("rows");
            } else {
                rows = objectMapper.createArrayNode();
            }

            // lotId (upper) → list of wafer results
            Map<String, List<BatchLookupResult.LotResult.WaferResult>> byLot = new LinkedHashMap<>();
            Map<String, Long> lotKeys = new LinkedHashMap<>();
            Map<String, Long> lotPgKeys = new LinkedHashMap<>();

            for (JsonNode row : rows) {
                long waferKey = getLong(row, "WAFER_KEY");
                long pgKey = getLong(row, "PG_KEY");
                String lotId = safeUpper(getText(row, "LOT_ID"));
                if (lotId == null || lotId.isBlank()) continue;

                if (waferKey > 0) {
                    String waferId = stripWaferPrefix(getText(row, "WAFER_ID"));
                    String ppid = getText(row, "PPID");
                    byLot.computeIfAbsent(lotId, k -> new ArrayList<>())
                            .add(new BatchLookupResult.LotResult.WaferResult(
                                    waferId == null ? "" : waferId, waferKey, pgKey, ppid,
                                    null, null, null));
                }

                long lotKey = getLong(row, "LOT_KEY");
                if (lotKey > 0) lotKeys.putIfAbsent(lotId, lotKey);
                if (pgKey > 0) lotPgKeys.putIfAbsent(lotId, pgKey);
            }

            List<BatchLookupResult.LotResult> lots = new ArrayList<>();
            for (Map.Entry<String, List<BatchLookupResult.LotResult.WaferResult>> e : byLot.entrySet()) {
                lots.add(new BatchLookupResult.LotResult(
                        e.getKey(),
                        lotKeys.getOrDefault(e.getKey(), 0L),
                        lotPgKeys.getOrDefault(e.getKey(), 0L),
                        e.getValue()));
            }

            return new BatchLookupResult(lots);
        } catch (Exception e) {
            log.warn("[ExensioClient] Failed to parse raw-SQL response: {}", e.getMessage());
            return new BatchLookupResult("Raw-SQL parse error: " + e.getMessage());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Internal: single HTTP call to POST /v1/key/lot-wafer-lookup
    // ─────────────────────────────────────────────────────────────────────────

    private BatchLookupResult doLotWaferLookupBatch(String schema,
                                                     List<ReloadPendingFileEntity> records,
                                                     String token,
                                                     int pgcKey,
                                                     String traceId) {
        long startMs = System.currentTimeMillis();
        try {
            String url = props.resolvedBaseUrl().replaceAll("/$", "") + "/v1/key/lot-wafer-lookup";

            // Collect unique lot ids — one API call covers all lots in this schema batch.
            Set<String> uniqueLots = new LinkedHashSet<>();
            Set<String> uniqueWafers = new LinkedHashSet<>();
            for (ReloadPendingFileEntity r : records) {
                if (r.getUserLotId() != null && !r.getUserLotId().isBlank()) {
                    uniqueLots.add(r.getUserLotId());
                }
                String wafer = FilenameParser.parseWaferId(r.getFileName());
                if (wafer != null && !wafer.isBlank()) {
                    uniqueWafers.add(stripWaferPrefix(wafer));
                }
            }

            if (uniqueLots.isEmpty()) {
                return new BatchLookupResult("No valid lot ids in batch (schema=" + schema + ")");
            }

            ObjectNode body = objectMapper.createObjectNode();
            body.put("pgc_key", pgcKey);
            ArrayNode lotIds = body.putArray("lot_ids");
            uniqueLots.forEach(lotIds::add);
            if (!uniqueWafers.isEmpty()) {
                ArrayNode waferIds = body.putArray("wafer_ids");
                uniqueWafers.forEach(waferIds::add);
            }

            log.info("[ExensioClient] POST lot-wafer-lookup (schema={}, lots={}, pgc_key={}, traceId={})",
                    schema, uniqueLots, pgcKey, traceId);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + token)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();

            HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
            long elapsedMs = System.currentTimeMillis() - startMs;

            log.debug("[ExensioClient] Response: schema={}, HTTP={}, elapsed={}ms, traceId={}",
                    schema, response.statusCode(), elapsedMs, traceId);

            if (response.statusCode() == 401) {
                return new BatchLookupResult("HTTP 401");
            }
            if (response.statusCode() == 429) {
                return new BatchLookupResult("HTTP 429 (rate limited)");
            }
            if (response.statusCode() >= 500) {
                return new BatchLookupResult("HTTP " + response.statusCode());
            }
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                return new BatchLookupResult("HTTP " + response.statusCode());
            }

            BatchLookupResult result = BatchLookupResult.parse(response.body(), objectMapper);
            log.info("[ExensioClient] Lookup done: schema={}, lots={}, found={}, traceId={}",
                    schema, uniqueLots.size(), result.getLots().size(), traceId);
            return result;

        } catch (Exception e) {
            long elapsedMs = System.currentTimeMillis() - startMs;
            log.warn("[ExensioClient] Request failed after {}ms (schema={}, traceId={}): {}",
                    elapsedMs, schema, traceId, e.getMessage());
            return new BatchLookupResult("Error: " + e.getMessage());
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Helpers
    // ─────────────────────────────────────────────────────────────────────────

    private boolean isTransientError(String msg) {
        if (msg == null) return false;
        return msg.contains("HTTP 429") || msg.contains("HTTP 500")
                || msg.contains("HTTP 502") || msg.contains("HTTP 503")
                || msg.contains("HTTP 504") || msg.contains("Timeout")
                || msg.startsWith("Error: "); // I/O errors from HttpClient
    }

    /**
     * Formats an {@link Instant} as an Oracle {@code TO_TIMESTAMP} literal
     * in UTC ({@code YYYY-MM-DD HH24:MI:SS}).
     */
    private String oracleTimestamp(Instant instant) {
        return java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(java.time.ZoneOffset.UTC)
                .format(instant);
    }

    /**
     * Builds the filename token used for {@code df_export.file_name} matching:
     * strips .gz, MD5 hash suffix, and reload timestamp suffix.
     */
    private String filenameToken(String fileName) {
        if (fileName == null || fileName.isBlank()) return null;
        String name = fileName.trim();
        if (name.toLowerCase(Locale.ROOT).endsWith(".gz")) {
            name = name.substring(0, name.length() - 3);
        }
        name = name.replaceAll("(?i)_MD5-[0-9a-fA-F]{32}", "");
        name = name.replaceAll("(?i)_reloaded_\\d{14}", "");
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            name = name.substring(0, dot);
        }
        return name.isBlank() ? null : name;
    }

    private String stripWaferPrefix(String wafer) {
        if (wafer == null || wafer.isBlank()) return "";
        return wafer.trim().replaceFirst("^[A-Za-z]+[-_]*", "");
    }

    private String zeroPadWafer(String wafer) {
        if (wafer == null) return "";
        String cleaned = wafer.trim();
        if (cleaned.matches("\\d{1,2}")) {
            return String.format("%02d", Integer.parseInt(cleaned));
        }
        return cleaned;
    }

    private String escapeSql(String value) {
        return value == null ? "" : value.replace("'", "''");
    }

    private String escapeLike(String value) {
        if (value == null) return "";
        return value.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")
                .replace("'", "''");
    }

    private String getText(JsonNode node, String field) {
        JsonNode v = getFieldNode(node, field);
        if (v == null || v.isNull()) return null;
        String text = v.asText();
        return text == null || text.isBlank() ? null : text;
    }

    private long getLong(JsonNode node, String field) {
        JsonNode v = getFieldNode(node, field);
        if (v == null || v.isNull()) return 0L;
        if (v.isNumber()) return v.asLong();
        try {
            return Long.parseLong(v.asText());
        } catch (Exception e) {
            return 0L;
        }
    }

    private JsonNode getFieldNode(JsonNode node, String field) {
        if (node == null || field == null) return null;
        JsonNode direct = node.get(field);
        if (direct != null) return direct;
        JsonNode upper = node.get(field.toUpperCase(Locale.ROOT));
        if (upper != null) return upper;
        return node.get(field.toLowerCase(Locale.ROOT));
    }

    private String safeUpper(String value) {
        return value == null ? null : value.toUpperCase(Locale.ROOT);
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Current-attempt filename verification (aligned with exensioreload)
    // ─────────────────────────────────────────────────────────────────────────

    /**
     * Builds the Exensio filename prefix LIKE pattern retained for compatibility with
     * existing pre-check tests. Monitoring itself uses {@link #sourceBaseName(String)}
     * and a bounded current-attempt query rather than an unbounded prefix scan.
     */
    public String buildLoadedFilePrefix(String rawFilename) {
        String base = sourceBaseName(rawFilename);
        return base.isBlank() ? "" : escapeLike(base) + "\\_%";
    }

    /** Backward-compatible overload; monitoring callers should pass the resolved pgc_key. */
    public Map<String, LoadedRow> findLoadedByFilename(
            List<ReloadPendingFileEntity> records, String schema) {
        return findLoadedByFilename(records, schema, ExensioPgcKeyResolver.PGC_KEY_FT);
    }

    /**
     * Authoritative Exensio load lookup for the current reload attempt.
     *
     * <p>This mirrors the exnr monitoring contract while keeping xfcs-reloader's entities
     * and state machine unchanged:</p>
     * <ul>
     *   <li>one raw-SQL request per chunk instead of one request per file;</li>
     *   <li>the session-derived pgc_key is used (not a hard-coded Final Test key);</li>
     *   <li>OP_LOG is joined to RAW_FILE through rawfile_key;</li>
     *   <li>INSERT_TIME is bounded on both sides around each file's persisted attempt time;</li>
     *   <li>only completed OP_LOG rows are accepted;</li>
     *   <li>the earliest completed row at/after the attempt baseline wins, with the nearest
     *       pre-baseline row accepted only inside the configured clock-skew allowance.</li>
     * </ul>
     */
    public Map<String, LoadedRow> findLoadedByFilename(
            List<ReloadPendingFileEntity> records, String schema, int pgcKey) {

        Map<String, LoadedRow> matches = new LinkedHashMap<>();
        if (records == null || records.isEmpty() || schema == null || schema.isBlank()) {
            return matches;
        }

        String normalizedSchema = schema.trim().toUpperCase(Locale.ROOT);
        if (!Set.of("PRODUCTION", "SANDBOX").contains(normalizedSchema)) {
            log.warn("[ExensioClient] Unsupported monitoring schema: {}", schema);
            return matches;
        }
        if (pgcKey <= 0) {
            log.warn("[ExensioClient] Invalid pgc_key={} for current-attempt monitoring", pgcKey);
            return matches;
        }

        String token;
        try {
            token = authService.getToken(normalizedSchema);
        } catch (ExensioAuthService.ExensioAuthException e) {
            log.warn("[ExensioClient] Current-attempt auth failed (schema={}): {}",
                    normalizedSchema, e.getMessage());
            return matches;
        }

        final int chunkSize = 25;
        String traceId = UUID.randomUUID().toString().substring(0, 8);
        for (int from = 0; from < records.size(); from += chunkSize) {
            int to = Math.min(from + chunkSize, records.size());
            List<ReloadPendingFileEntity> chunk = records.subList(from, to);
            Map<String, ReloadPendingFileEntity> byId = chunk.stream()
                    .filter(r -> r.getAbsPath() != null && r.getFileName() != null)
                    .collect(Collectors.toMap(
                            ReloadPendingFileEntity::getAbsPath,
                            r -> r,
                            (left, right) -> left,
                            LinkedHashMap::new));
            if (byId.isEmpty()) {
                continue;
            }

            try {
                String sql = buildCurrentAttemptFilenameSql(new ArrayList<>(byId.values()),
                        normalizedSchema, pgcKey);
                JsonNode rows = executeRawSqlWithRetry(sql, normalizedSchema, token, traceId);
                if (rows == null || !rows.isArray()) {
                    log.warn("[ExensioClient] Invalid raw-SQL response for current-attempt lookup "
                            + "(schema={}, traceId={})", normalizedSchema, traceId);
                    continue;
                }

                for (JsonNode row : rows) {
                    String absPath = getText(row, "REC_ID");
                    ReloadPendingFileEntity pending = absPath == null ? null : byId.get(absPath);
                    if (pending == null) {
                        continue;
                    }
                    String matchedFilename = getText(row, "FN");
                    if (!isLoadedFileOf(sourceBaseName(pending.getFileName()), matchedFilename)) {
                        log.debug("[ExensioClient] Ignoring non-correlated filename '{}' for '{}'",
                                matchedFilename, pending.getFileName());
                        continue;
                    }

                    matches.put(absPath, new LoadedRow(
                            matchedFilename,
                            getLong(row, "LG"),
                            getLong(row, "LK"),
                            getLong(row, "PK"),
                            pgcKey,
                            parseSqlUtcTimestamp(getText(row, "IT")),
                            normalizedSchema));
                }

                // The retry helper may have refreshed the schema token after a 401.
                token = authService.getToken(normalizedSchema);
            } catch (Exception e) {
                log.warn("[ExensioClient] Current-attempt lookup failed (schema={}, chunk={}..{}, "
                                + "traceId={}): {}",
                        normalizedSchema, from, to, traceId, e.getMessage());
            }
        }

        log.info("[ExensioClient] Current-attempt verification schema={} records={} matches={} "
                        + "pgc_key={} traceId={}",
                normalizedSchema, records.size(), matches.size(), pgcKey, traceId);
        return matches;
    }

    private String buildCurrentAttemptFilenameSql(List<ReloadPendingFileEntity> records,
                                                   String schema,
                                                   int pgcKey) {
        Instant now = Instant.now();
        int skewMinutes = Math.max(0, props.getFilenameInsertTime().getWindowBeforeMinutes());
        int windowMinutes = Math.max(1, props.getMaxLookupWindowMinutes());
        List<String> wants = new ArrayList<>();

        for (ReloadPendingFileEntity record : records) {
            Instant baseline = record.getCreatedAt() == null ? now : record.getCreatedAt();
            Instant lower = baseline.minus(Duration.ofMinutes(skewMinutes));
            Instant capped = baseline.plus(Duration.ofMinutes(windowMinutes));
            Instant upper = (now.isBefore(capped) ? now : capped).plus(Duration.ofMinutes(skewMinutes));
            if (!upper.isAfter(lower)) {
                upper = lower.plusSeconds(1);
            }
            String sourceToken = sourceBaseName(record.getFileName());
            if (sourceToken.isBlank()) {
                continue;
            }
            wants.add("SELECT '" + escapeSql(record.getAbsPath()) + "' AS rec_id, '"
                    + escapeSql(sourceToken.toUpperCase(Locale.ROOT)) + "' AS source_token, "
                    + "TIMESTAMP '" + oracleTimestamp(baseline) + "' AS baseline, "
                    + "TIMESTAMP '" + oracleTimestamp(lower) + "' AS lower_bound, "
                    + "TIMESTAMP '" + oracleTimestamp(upper) + "' AS upper_bound FROM dual");
        }
        if (wants.isEmpty()) {
            throw new IllegalArgumentException("No valid filenames for current-attempt lookup");
        }

        String defectCompletion = pgcKey == 14
                ? " AND EXISTS (SELECT 1 FROM " + schema + ".df_log df WHERE df.lg_key = ol.lg_key)"
                : "";

        return "WITH want AS (" + String.join(" UNION ALL ", wants) + "), "
                + "ranked AS ("
                + " SELECT w.rec_id, rf.file_name AS fn, ol.lg_key AS lg, ol.lot_key AS lk, "
                + "        ol.pg_key AS pk, TO_CHAR(ol.insert_time, 'YYYY-MM-DD HH24:MI:SS') AS it, "
                + "        ROW_NUMBER() OVER (PARTITION BY w.rec_id ORDER BY "
                + "          CASE WHEN ol.insert_time >= w.baseline THEN 0 ELSE 1 END, "
                + "          CASE WHEN ol.insert_time >= w.baseline THEN ol.insert_time END ASC, "
                + "          CASE WHEN ol.insert_time < w.baseline THEN ol.insert_time END DESC) AS rn "
                + " FROM want w CROSS JOIN " + schema + ".op_log ol "
                + " JOIN " + schema + ".raw_file rf ON rf.rawfile_key = ol.rawfile_key "
                + " WHERE ol.pgc_key = " + pgcKey
                + "   AND ol.insert_time >= w.lower_bound AND ol.insert_time <= w.upper_bound "
                + "   AND ol.end_time IS NOT NULL "
                + "   AND INSTR(UPPER(rf.file_name), w.source_token) > 0"
                + defectCompletion
                + ") SELECT rec_id, fn, lg, lk, pk, it FROM ranked WHERE rn = 1";
    }

    /**
     * Stable source token shared by the SQL predicate and Java response correlation.
     * Removes path, transport compression, MD5/reload suffixes and the final data extension.
     */
    private String sourceBaseName(String rawFilename) {
        String token = filenameToken(rawFilename);
        return token == null ? "" : token.trim();
    }

    /** True when an Exensio RAW_FILE name is a load of the supplied source token. */
    private boolean isLoadedFileOf(String sourceBase, String exensioFileName) {
        if (sourceBase == null || sourceBase.isBlank()
                || exensioFileName == null || exensioFileName.isBlank()) {
            return false;
        }
        String source = sourceBase.toLowerCase(Locale.ROOT);
        String name = exensioFileName.trim().replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) {
            name = name.substring(slash + 1);
        }
        name = name.toLowerCase(Locale.ROOT);

        int from = 0;
        while (true) {
            int idx = name.indexOf(source, from);
            if (idx < 0) return false;
            int end = idx + source.length();
            boolean startOk = idx == 0
                    || (idx >= 2 && name.charAt(idx - 1) == '_' && name.indexOf('_') == idx - 1);
            boolean endOk = end == name.length() || name.charAt(end) == '_' || name.charAt(end) == '.';
            if (startOk && endOk) return true;
            from = idx + 1;
        }
    }

    /**
     * Executes a raw-SQL query against the Exensio API with automatic token refresh on 401.
     */
    private JsonNode executeRawSqlWithRetry(String sql, String schema, String token, String traceId) {
        try {
            String result = doCallRawSql(sql, token, schema);
            if (result == null) {
                // 401 — refresh token and retry once
                authService.invalidateToken(schema);
                try {
                    token = authService.login(schema);
                } catch (ExensioAuthService.ExensioAuthException e) {
                    log.warn("[ExensioClient] Token refresh failed (schema={}): {}", schema, e.getMessage());
                    return null;
                }
                result = doCallRawSql(sql, token, schema);
            }
            if (result == null) return null;
            return objectMapper.readTree(result);
        } catch (Exception e) {
            log.warn("[ExensioClient] Raw-SQL error (schema={}): {}", schema, e.getMessage());
            return null;
        }
    }

    private String doCallRawSql(String sql, String token, String schema) throws Exception {
        String url = props.resolvedBaseUrl().replaceAll("/$", "") + "/v1/key/raw-sql";
        String bodyJson = objectMapper.createObjectNode().put("sql", sql).toString();

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(Duration.ofSeconds(props.getRawSqlTimeoutSeconds()))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(bodyJson))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 401) {
            return null;
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new RuntimeException("Exensio raw-sql returned HTTP " + response.statusCode()
                    + ": " + response.body());
        }
        return response.body();
    }

    /**
     * Parses an ANSI UTC timestamp string (yyyy-MM-dd HH:mm:ss or ISO) into Instant.
     */
    public Instant parseSqlUtcTimestamp(String it) {
        if (it == null || it.isBlank()) return null;
        String trimmed = it.trim();
        try {
            if (trimmed.contains("T")) {
                return Instant.parse(trimmed);
            }
            return java.time.LocalDateTime.parse(trimmed,
                    java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    .atZone(java.time.ZoneOffset.UTC)
                    .toInstant();
        } catch (Exception e) {
            log.warn("Failed to parse SQL UTC timestamp '{}': {}", it, e.getMessage());
            return null;
        }
    }

    /**
     * Result row from the filename-based discovery query.
     */
    public record LoadedRow(
            String fileName,
            long lgKey,
            long lotKey,
            long pgKey,
            int pgcKey,
            Instant insertTime,
            String schemaName) {
    }
}
