package com.evidencevault;

import java.io.File;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

import jakarta.annotation.PreDestroy;

/**
 * Server-side engine for read-only legacy evidence auditing (dry-run) and
 * resumable, SHA-256 deduplicated backfill from kiemdinh.dbo.TBL_MINHCHUNG
 * into the Common Evidence Vault (IQA.dbo.evidence_vault_*).
 */
@Service
public class LegacyEvidenceMigrationService {

    public static final String JOB_AUDIT = "AUDIT";
    public static final String JOB_BACKFILL = "BACKFILL";

    private static final int AUDIT_BATCH_SIZE = 500;
    private static final int MAX_SAMPLE_ITEMS = 50;
    private static final int MAX_DUP_CLUSTERS = 25;
    private static final int MAX_TOP_ISSUERS = 20;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "evidence-vault-legacy-migration");
        t.setDaemon(true);
        return t;
    });

    private final AtomicLong activeJobId = new AtomicLong(0);
    private final AtomicBoolean cancelRequested = new AtomicBoolean(false);

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    @Qualifier("evidenceJdbcTemplate")
    private JdbcTemplate evidenceJdbcTemplate;

    @Autowired
    private EvidenceVaultService vaultService;

    @PreDestroy
    public void shutdown() {
        cancelRequested.set(true);
        executor.shutdownNow();
    }

    private static final class ExistingAssetInfo {
        final String assetUuid;
        final String assetCode;
        final Long currentFileId;
        boolean hasOcr;

        ExistingAssetInfo(String assetUuid, String assetCode, Long currentFileId, boolean hasOcr) {
            this.assetUuid = assetUuid;
            this.assetCode = assetCode;
            this.currentFileId = currentFileId;
            this.hasOcr = hasOcr;
        }
    }

    private static final class V17DocInfo {
        final int documentId;
        final String docCode;
        final String issueDate;
        final String expireDate;
        final String issuingBody;

        V17DocInfo(int documentId, String docCode, String issueDate, String expireDate, String issuingBody) {
            this.documentId = documentId;
            this.docCode = docCode;
            this.issueDate = issueDate;
            this.expireDate = expireDate;
            this.issuingBody = issuingBody;
        }
    }

    private static final class HashClusterStat {
        final String sha256;
        final long fileSize;
        String sampleTitle = "";
        String sampleCode = "";
        String samplePath = "";
        int rowCount = 0;
        boolean alreadyInVault = false;
        final Set<Integer> kdIds = new HashSet<>();

        HashClusterStat(String sha256, long fileSize) {
            this.sha256 = sha256;
            this.fileSize = fileSize;
        }
    }

    private static final class CycleAuditStat {
        final int kdId;
        final String doituongKd;
        int fromYear;
        int toYear;
        String standardAbbr = "";
        int totalRows = 0;
        int withPath = 0;
        int placeholderRows = 0;
        int existingFiles = 0;
        int missingFiles = 0;
        int alreadyLinked = 0;
        int withOcr = 0;
        long totalBytes = 0;

        CycleAuditStat(int kdId, String doituongKd) {
            this.kdId = kdId;
            this.doituongKd = doituongKd;
        }
    }

    private static final class IssuerAuditStat {
        final String rawIssuer;
        int count = 0;
        String matchedOrgId = "";
        String matchedOrgName = "";
        String inferredScope = "";

        IssuerAuditStat(String rawIssuer) {
            this.rawIssuer = rawIssuer;
        }
    }

    // -------------------------------------------------------------------------
    // 1. PUBLIC ENTRYPOINTS (TTKT / Admin Only)
    // -------------------------------------------------------------------------
    public JSONObject startAuditJob(VaultCallerContext caller, List<Integer> kdIds) {
        requireAdminOrTtkt(caller);
        reconcileStaleRunningJobs();

        if (!activeJobId.compareAndSet(0, -1)) {
            throw new EvidenceVaultService.VaultAccessException(
                409, "Đang có một tác vụ kiểm toán/di trú khác đang chạy (job_id=" + activeJobId.get() + "). Vui lòng đợi hoàn tất hoặc dừng tác vụ hiện tại."
            );
        }

        List<Integer> cleanKdIds = sanitizeKdIds(kdIds);
        JSONObject params = new JSONObject();
        params.put("kd_ids", new JSONArray(cleanKdIds));

        long jobId;
        try {
            jobId = insertJobRecord(JOB_AUDIT, params.toString(), caller);
            activeJobId.set(jobId);
            cancelRequested.set(false);
        } catch (Exception e) {
            activeJobId.set(0);
            throw e;
        }

        executor.submit(() -> {
            try {
                executeAuditJob(jobId, cleanKdIds);
            } finally {
                activeJobId.compareAndSet(jobId, 0);
            }
        });

        return getJobDetail(caller, jobId);
    }

    public JSONObject startBackfillJob(VaultCallerContext caller, JSONObject options) {
        requireAdminOrTtkt(caller);
        reconcileStaleRunningJobs();

        if (!activeJobId.compareAndSet(0, -1)) {
            throw new EvidenceVaultService.VaultAccessException(
                409, "Đang có một tác vụ kiểm toán/di trú khác đang chạy (job_id=" + activeJobId.get() + "). Vui lòng đợi hoàn tất hoặc dừng tác vụ hiện tại."
            );
        }

        JSONObject normalizedOpts = normalizeBackfillOptions(options);
        long jobId;
        try {
            jobId = insertJobRecord(JOB_BACKFILL, normalizedOpts.toString(), caller);
            activeJobId.set(jobId);
            cancelRequested.set(false);
        } catch (Exception e) {
            activeJobId.set(0);
            throw e;
        }

        executor.submit(() -> {
            try {
                executeBackfillJob(jobId, caller, normalizedOpts);
            } finally {
                activeJobId.compareAndSet(jobId, 0);
            }
        });

        return getJobDetail(caller, jobId);
    }

    public JSONArray listJobs(VaultCallerContext caller, int limit) {
        requireAdminOrTtkt(caller);
        reconcileStaleRunningJobs();
        int safeLimit = Math.min(Math.max(limit, 1), 100);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT TOP " + safeLimit + " " +
            "       job_id, job_type, status, params_json, total_candidates, processed_rows, " +
            "       skipped_missing_file, skipped_already_linked, created_assets, dedup_reused_assets, " +
            "       created_links, error_count, error_message, started_by, started_by_name, " +
            "       CONVERT(VARCHAR(19), started_at, 120) AS started_at, " +
            "       CONVERT(VARCHAR(19), finished_at, 120) AS finished_at, " +
            "       CONVERT(VARCHAR(19), updated_at, 120) AS updated_at " +
            "FROM dbo.evidence_vault_migration_jobs WITH (NOLOCK) " +
            "ORDER BY job_id DESC"
        );
        JSONArray arr = new JSONArray();
        for (Map<String, Object> r : rows) {
            arr.put(mapJobRow(r, false));
        }
        return arr;
    }

    public JSONObject getJobDetail(VaultCallerContext caller, long jobId) {
        requireAdminOrTtkt(caller);
        reconcileStaleRunningJobs();
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT job_id, job_type, status, params_json, total_candidates, processed_rows, " +
            "       skipped_missing_file, skipped_already_linked, created_assets, dedup_reused_assets, " +
            "       created_links, error_count, summary_json, error_message, started_by, started_by_name, " +
            "       CONVERT(VARCHAR(19), started_at, 120) AS started_at, " +
            "       CONVERT(VARCHAR(19), finished_at, 120) AS finished_at, " +
            "       CONVERT(VARCHAR(19), updated_at, 120) AS updated_at " +
            "FROM dbo.evidence_vault_migration_jobs WITH (NOLOCK) " +
            "WHERE job_id = ?",
            jobId
        );
        if (rows.isEmpty()) {
            throw new EvidenceVaultService.VaultAccessException(404, "Không tìm thấy tác vụ di trú job_id=" + jobId);
        }
        return mapJobRow(rows.get(0), true);
    }

    public JSONObject cancelJob(VaultCallerContext caller, long jobId) {
        requireAdminOrTtkt(caller);
        long current = activeJobId.get();
        if (current == jobId) {
            cancelRequested.set(true);
            JSONObject out = new JSONObject();
            out.put("job_id", jobId);
            out.put("cancelling", true);
            out.put("description", "Đã gửi yêu cầu dừng an toàn. Tác vụ sẽ dừng sau khi hoàn tất bản ghi hiện tại.");
            return out;
        }
        int updated = jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_migration_jobs SET status = 'CANCELLED', finished_at = SYSDATETIME(), updated_at = SYSDATETIME() " +
            "WHERE job_id = ? AND status IN ('PENDING','RUNNING')",
            jobId
        );
        JSONObject out = new JSONObject();
        out.put("job_id", jobId);
        out.put("cancelling", updated > 0);
        out.put("description", updated > 0 ? "Đã hủy tác vụ." : "Tác vụ không ở trạng thái đang chạy.");
        return out;
    }

    // -------------------------------------------------------------------------
    // 2. DRY-RUN AUDIT EXECUTION (Read-Only on TBL_MINHCHUNG & Disk)
    // -------------------------------------------------------------------------
    void executeAuditJob(long jobId, List<Integer> kdIds) {
        int processed = 0;
        int missingFile = 0;
        int alreadyLinked = 0;
        int totalCandidates = 0;
        int errorCount = 0;

        try {
            Set<Integer> linkedMcIds = vaultService.loadLinkedLegacyMcIdMap().keySet();
            Set<String> existingVaultHashes = loadExistingVaultHashes();
            List<LegacyMetadataParser.OrgRecord> orgs = vaultService.loadActiveOrgRecords();

            // 1. Cycle overview totals (including empty placeholder rows)
            Map<String, CycleAuditStat> cycleStats = new LinkedHashMap<>();
            StringBuilder aggSql = new StringBuilder(
                "SELECT m.kd_id, m.doituong_kd, k.FromYear, k.ToYear, s.abbr AS standard_abbr, " +
                "       COUNT(*) AS total_rows, " +
                "       SUM(CASE WHEN m.path IS NOT NULL AND LTRIM(RTRIM(m.path)) <> '' THEN 1 ELSE 0 END) AS with_path " +
                "FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " +
                "LEFT JOIN dbo.TBL_Kiemdinh k WITH (NOLOCK) ON k.ID = m.kd_id " +
                "LEFT JOIN dbo.TBL_Standard s WITH (NOLOCK) ON s.ID = k.standard_id " +
                "WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0) "
            );
            List<Object> aggParams = new ArrayList<>();
            appendKdFilter("m", kdIds, aggSql, aggParams);
            aggSql.append(" GROUP BY m.kd_id, m.doituong_kd, k.FromYear, k.ToYear, s.abbr ");

            int totalActiveRows = 0;
            int totalPlaceholderRows = 0;
            List<Map<String, Object>> aggRows = evidenceJdbcTemplate.queryForList(aggSql.toString(), aggParams.toArray());
            for (Map<String, Object> r : aggRows) {
                int kdId = toInt(r.get("kd_id"));
                String dt = str(r.get("doituong_kd"));
                int tot = toInt(r.get("total_rows"));
                int wp = toInt(r.get("with_path"));
                totalActiveRows += tot;
                totalCandidates += wp;
                totalPlaceholderRows += Math.max(0, tot - wp);

                CycleAuditStat cs = new CycleAuditStat(kdId, dt);
                cs.fromYear = toInt(r.get("FromYear"));
                cs.toYear = toInt(r.get("ToYear"));
                cs.standardAbbr = str(r.get("standard_abbr"));
                cs.totalRows = tot;
                cs.withPath = wp;
                cs.placeholderRows = Math.max(0, tot - wp);
                cycleStats.put(kdId + "|" + dt, cs);
            }

            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_migration_jobs SET total_candidates = ?, updated_at = SYSDATETIME() WHERE job_id = ?",
                totalCandidates, jobId
            );

            // 2. Keyset-paginated scan of candidate rows with path
            Map<String, String> pathHashCache = new HashMap<>();
            Map<String, Long> pathSizeCache = new HashMap<>();
            Map<String, HashClusterStat> clusters = new HashMap<>();
            Map<String, IssuerAuditStat> issuerStats = new HashMap<>();
            JSONArray missingSamples = new JSONArray();
            long totalExistingBytes = 0;
            int totalWithOcr = 0;
            int validFileRows = 0;

            int lastId = 0;
            while (!cancelRequested.get()) {
                StringBuilder batchSql = new StringBuilder(
                    "SELECT TOP " + AUDIT_BATCH_SIZE + " " +
                    "       m.ID, m.kd_id, m.doituong_kd, m.ma_mc, m.ma_mc_chung, m.ten_mc, m.path, " +
                    "       m.noi_ban_hanh, " +
                    "       CASE WHEN m.content IS NOT NULL AND DATALENGTH(m.content) > 0 THEN 1 ELSE 0 END AS has_ocr " +
                    "FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " +
                    "WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0) " +
                    "  AND m.path IS NOT NULL AND LTRIM(RTRIM(m.path)) <> '' " +
                    "  AND m.ID > ? "
                );
                List<Object> batchParams = new ArrayList<>();
                batchParams.add(lastId);
                appendKdFilter("m", kdIds, batchSql, batchParams);
                batchSql.append(" ORDER BY m.ID ASC ");

                List<Map<String, Object>> batch = evidenceJdbcTemplate.queryForList(batchSql.toString(), batchParams.toArray());
                if (batch.isEmpty()) break;

                for (Map<String, Object> row : batch) {
                    if (cancelRequested.get()) break;
                    int mcId = toInt(row.get("ID"));
                    lastId = mcId;
                    processed++;

                    int kdId = toInt(row.get("kd_id"));
                    String dt = str(row.get("doituong_kd"));
                    String path = str(row.get("path"));
                    String title = LegacyMetadataParser.normalizeNfc(str(row.get("ten_mc")));
                    String issuer = LegacyMetadataParser.normalizeNfc(str(row.get("noi_ban_hanh")));
                    boolean hasOcr = toInt(row.get("has_ocr")) == 1;
                    String displayCode = LegacyMetadataParser.resolveLegacyDisplayCode(
                        str(row.get("ma_mc")), str(row.get("ma_mc_chung")), path, "LEGACY-" + mcId
                    );

                    CycleAuditStat cs = cycleStats.computeIfAbsent(kdId + "|" + dt, k -> new CycleAuditStat(kdId, dt));
                    if (hasOcr) {
                        totalWithOcr++;
                        cs.withOcr++;
                    }
                    if (linkedMcIds.contains(mcId)) {
                        alreadyLinked++;
                        cs.alreadyLinked++;
                    }

                    // Issuer stats
                    String issuerKey = issuer.isEmpty() ? "(Không rõ nơi ban hành)" : issuer;
                    IssuerAuditStat is = issuerStats.computeIfAbsent(issuerKey, k -> {
                        IssuerAuditStat s = new IssuerAuditStat(k);
                        if (!issuer.isEmpty()) {
                            LegacyMetadataParser.OrgMatch om = LegacyMetadataParser.matchOwnerOrg(issuer, orgs);
                            s.matchedOrgId = om.matched ? om.orgId : "";
                            s.matchedOrgName = om.orgName;
                        }
                        s.inferredScope = LegacyMetadataParser.inferVisibilityScope(issuer, dt, title, LegacyMetadataParser.POLICY_SMART_DEFAULT);
                        return s;
                    });
                    is.count++;

                    String sha256;
                    long fSize;
                    if (pathHashCache.containsKey(path)) {
                        sha256 = pathHashCache.get(path);
                        fSize = pathSizeCache.getOrDefault(path, 0L);
                    } else {
                        File f = vaultService.resolveLegacyPhysicalFile(path);
                        if (f == null || !f.exists() || !f.isFile()) {
                            sha256 = "";
                            fSize = 0L;
                        } else {
                            sha256 = vaultService.computeFileSha256(f);
                            fSize = f.length();
                        }
                        pathHashCache.put(path, sha256);
                        pathSizeCache.put(path, fSize);
                    }

                    if (sha256 == null || sha256.isBlank()) {
                        missingFile++;
                        cs.missingFiles++;
                        if (missingSamples.length() < MAX_SAMPLE_ITEMS) {
                            JSONObject ms = new JSONObject();
                            ms.put("mc_id", mcId);
                            ms.put("kd_id", kdId);
                            ms.put("doituong_kd", dt);
                            ms.put("code", displayCode);
                            ms.put("title", truncate(title, 120));
                            ms.put("path", path);
                            missingSamples.put(ms);
                        }
                    } else {
                        validFileRows++;
                        cs.existingFiles++;
                        cs.totalBytes += fSize;
                        totalExistingBytes += fSize;

                        HashClusterStat hc = clusters.computeIfAbsent(sha256, k -> {
                            HashClusterStat c = new HashClusterStat(k, fSize);
                            c.sampleTitle = title;
                            c.sampleCode = displayCode;
                            c.samplePath = path;
                            c.alreadyInVault = existingVaultHashes.contains(k);
                            return c;
                        });
                        hc.rowCount++;
                        hc.kdIds.add(kdId);
                    }

                    if (processed % 100 == 0) {
                        updateJobProgress(jobId, processed, missingFile, alreadyLinked, 0, 0, 0, errorCount);
                    }
                }

                if (batch.size() < AUDIT_BATCH_SIZE) break;
            }

            // Build summary JSON
            long uniqueBytes = 0;
            long netNewBytes = 0;
            int alreadyInVaultClusters = 0;
            int newUniqueClusters = 0;
            List<HashClusterStat> dupList = new ArrayList<>();
            for (HashClusterStat hc : clusters.values()) {
                uniqueBytes += hc.fileSize;
                if (hc.alreadyInVault) {
                    alreadyInVaultClusters++;
                } else {
                    newUniqueClusters++;
                    netNewBytes += hc.fileSize;
                }
                if (hc.rowCount > 1) {
                    dupList.add(hc);
                }
            }
            dupList.sort(Comparator.comparingInt((HashClusterStat c) -> c.rowCount).reversed());

            JSONArray topDuplicates = new JSONArray();
            for (int i = 0; i < Math.min(MAX_DUP_CLUSTERS, dupList.size()); i++) {
                HashClusterStat c = dupList.get(i);
                JSONObject d = new JSONObject();
                d.put("sha256_short", c.sha256.substring(0, Math.min(12, c.sha256.length())));
                d.put("title", truncate(c.sampleTitle, 160));
                d.put("sample_code", c.sampleCode);
                d.put("row_count", c.rowCount);
                d.put("cycle_count", c.kdIds.size());
                d.put("file_size", c.fileSize);
                d.put("saved_bytes", c.fileSize * Math.max(0, c.rowCount - 1));
                d.put("already_in_vault", c.alreadyInVault);
                topDuplicates.put(d);
            }

            List<CycleAuditStat> cycleList = new ArrayList<>(cycleStats.values());
            cycleList.sort(Comparator.comparingInt((CycleAuditStat c) -> c.withPath).reversed());
            JSONArray cycleArr = new JSONArray();
            for (CycleAuditStat c : cycleList) {
                JSONObject co = new JSONObject();
                co.put("kd_id", c.kdId);
                co.put("doituong_kd", c.doituongKd);
                co.put("from_year", c.fromYear > 0 ? c.fromYear : JSONObject.NULL);
                co.put("to_year", c.toYear > 0 ? c.toYear : JSONObject.NULL);
                co.put("standard_abbr", c.standardAbbr);
                co.put("total_rows", c.totalRows);
                co.put("placeholder_rows", c.placeholderRows);
                co.put("with_path", c.withPath);
                co.put("existing_files", c.existingFiles);
                co.put("missing_files", c.missingFiles);
                co.put("already_linked", c.alreadyLinked);
                co.put("with_ocr", c.withOcr);
                co.put("total_bytes", c.totalBytes);
                cycleArr.put(co);
            }

            List<IssuerAuditStat> issuerList = new ArrayList<>(issuerStats.values());
            issuerList.sort(Comparator.comparingInt((IssuerAuditStat s) -> s.count).reversed());
            JSONArray issuerArr = new JSONArray();
            for (int i = 0; i < Math.min(MAX_TOP_ISSUERS, issuerList.size()); i++) {
                IssuerAuditStat s = issuerList.get(i);
                JSONObject io = new JSONObject();
                io.put("issuer", s.rawIssuer);
                io.put("count", s.count);
                io.put("matched_org_id", s.matchedOrgId);
                io.put("matched_org_name", s.matchedOrgName);
                io.put("inferred_scope", s.inferredScope);
                issuerArr.put(io);
            }

            JSONObject summary = new JSONObject();
            summary.put("total_active_rows", totalActiveRows);
            summary.put("placeholder_rows_skipped", totalPlaceholderRows);
            summary.put("total_with_path", totalCandidates);
            summary.put("valid_file_rows", validFileRows);
            summary.put("missing_file_rows", missingFile);
            summary.put("already_linked_rows", alreadyLinked);
            summary.put("with_ocr_rows", totalWithOcr);
            summary.put("unique_sha256_count", clusters.size());
            summary.put("already_in_vault_unique_count", alreadyInVaultClusters);
            summary.put("new_unique_assets_estimate", newUniqueClusters);
            summary.put("duplicate_rows_saved", Math.max(0, validFileRows - clusters.size()));
            summary.put("total_existing_bytes", totalExistingBytes);
            summary.put("unique_bytes", uniqueBytes);
            summary.put("net_new_bytes_estimate", netNewBytes);
            summary.put("dedup_ratio_pct", validFileRows > 0
                ? Math.round((validFileRows - clusters.size()) * 1000.0 / validFileRows) / 10.0
                : 0.0);
            summary.put("cycles", cycleArr);
            summary.put("top_duplicates", topDuplicates);
            summary.put("top_issuers", issuerArr);
            summary.put("missing_samples", missingSamples);

            String finalStatus = cancelRequested.get() ? "CANCELLED" : "COMPLETED";
            finalizeJob(jobId, finalStatus, processed, missingFile, alreadyLinked, 0, 0, 0, errorCount, summary.toString(), null);
        } catch (Exception e) {
            finalizeJob(jobId, "FAILED", processed, missingFile, alreadyLinked, 0, 0, 0, errorCount + 1, null, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 3. RESUMABLE DEDUPLICATED BACKFILL EXECUTION
    // -------------------------------------------------------------------------
    void executeBackfillJob(long jobId, VaultCallerContext caller, JSONObject options) {
        int processed = 0;
        int skippedMissing = 0;
        int skippedAlreadyLinked = 0;
        int createdAssets = 0;
        int dedupReusedAssets = 0;
        int createdLinks = 0;
        int errorCount = 0;
        JSONArray errorSamples = new JSONArray();
        JSONArray missingSamples = new JSONArray();

        try {
            List<Integer> kdIds = parseIntArray(options.optJSONArray("kd_ids"));
            String visibilityPolicy = options.optString("visibility_policy", LegacyMetadataParser.POLICY_SMART_DEFAULT);
            String storageMode = options.optString("storage_mode", "COPY");
            int archiveBeforeYear = options.optInt("archive_before_year", 0);
            boolean addReviewTags = options.optBoolean("add_review_tags", true);
            boolean matchV17Docs = options.optBoolean("match_v17_documents", true);

            Set<Integer> linkedMcIds = new HashSet<>(vaultService.loadLinkedLegacyMcIdMap().keySet());
            Map<String, ExistingAssetInfo> sha256ToAsset = loadExistingAssetsByHash();
            List<LegacyMetadataParser.OrgRecord> orgs = vaultService.loadActiveOrgRecords();
            List<Integer> reviewTagIds = addReviewTags ? loadReviewTagIds() : Collections.emptyList();
            Map<String, V17DocInfo> v17DocsByCode = matchV17Docs ? loadV17DocsByCode() : Collections.emptyMap();
            Map<Integer, List<Integer>> v17TagsByDocId = matchV17Docs ? loadV17DocTags() : Collections.emptyMap();

            StringBuilder sql = new StringBuilder(
                "SELECT m.ID, m.kd_id, m.doituong_kd, m.f_id, m.ma_mc, m.ma_mc_chung, m.ten_mc, m.ten_file, " +
                "       m.path, m.so_ngay_thang, m.noi_ban_hanh, m.content, m.is_locked, k.ToYear " +
                "FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " +
                "LEFT JOIN dbo.TBL_Kiemdinh k WITH (NOLOCK) ON k.ID = m.kd_id " +
                "WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0) " +
                "  AND m.path IS NOT NULL AND LTRIM(RTRIM(m.path)) <> '' "
            );
            List<Object> params = new ArrayList<>();
            appendKdFilter("m", kdIds, sql, params);
            sql.append(
                " ORDER BY CASE WHEN m.doituong_kd = 'cs' THEN 0 ELSE 1 END, " +
                "          CASE WHEN m.content IS NOT NULL AND DATALENGTH(m.content) > 0 THEN 0 ELSE 1 END, " +
                "          m.UploadedTime DESC, m.ID ASC "
            );

            List<Map<String, Object>> candidates = evidenceJdbcTemplate.queryForList(sql.toString(), params.toArray());
            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_migration_jobs SET total_candidates = ?, updated_at = SYSDATETIME() WHERE job_id = ?",
                candidates.size(), jobId
            );

            Map<String, String> pathHashCache = new HashMap<>();

            for (Map<String, Object> row : candidates) {
                if (cancelRequested.get()) break;
                processed++;

                int mcId = toInt(row.get("ID"));
                String path = str(row.get("path"));
                String maMc = str(row.get("ma_mc"));

                try {
                    if (linkedMcIds.contains(mcId)) {
                        skippedAlreadyLinked++;
                        continue;
                    }

                    File srcFile = vaultService.resolveLegacyPhysicalFile(path);
                    if (srcFile == null || !srcFile.exists() || !srcFile.isFile()) {
                        skippedMissing++;
                        if (missingSamples.length() < MAX_SAMPLE_ITEMS) {
                            JSONObject ms = new JSONObject();
                            ms.put("mc_id", mcId);
                            ms.put("ma_mc", maMc);
                            ms.put("path", path);
                            missingSamples.put(ms);
                        }
                        continue;
                    }

                    String sha256;
                    if (pathHashCache.containsKey(path)) {
                        sha256 = pathHashCache.get(path);
                    } else {
                        sha256 = vaultService.computeFileSha256(srcFile);
                        pathHashCache.put(path, sha256);
                    }
                    if (sha256 == null || sha256.isBlank()) {
                        errorCount++;
                        appendErrorSample(errorSamples, mcId, maMc, path, "Không thể tính mã băm SHA-256 của tệp");
                        continue;
                    }

                    int kdId = toInt(row.get("kd_id"));
                    String dt = str(row.get("doituong_kd"));
                    int frameId = toInt(row.get("f_id"));
                    int isLocked = toInt(row.get("is_locked"));
                    int toYear = toInt(row.get("ToYear"));
                    String displayCode = LegacyMetadataParser.resolveLegacyDisplayCode(
                        maMc, str(row.get("ma_mc_chung")), path, "LEGACY-" + mcId
                    );
                    String ocrContent = row.get("content") != null ? row.get("content").toString() : null;
                    boolean hasOcr = ocrContent != null && !ocrContent.isBlank();

                    ExistingAssetInfo existing = sha256ToAsset.get(sha256);
                    if (existing != null) {
                        if (!existing.hasOcr && hasOcr) {
                            jdbcTemplate.update(
                                "UPDATE dbo.evidence_vault_assets SET ocr_content = ?, updated_at = SYSDATETIME() WHERE asset_uuid = ?",
                                ocrContent, existing.assetUuid
                            );
                            existing.hasOcr = true;
                        }
                        Long pinId = (isLocked == 1) ? existing.currentFileId : null;
                        jdbcTemplate.update(
                            "INSERT INTO dbo.evidence_cycle_links " +
                            "(asset_uuid, kd_id, doituong_kd, frame_id, display_code, pinned_file_id, legacy_mc_id, notes, linked_by, linked_by_name) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            existing.assetUuid, kdId, dt, frameId, displayCode, pinId, mcId,
                            "Di trú tự động (chống trùng SHA-256)", caller.getUserId(), caller.getDisplayName()
                        );
                        linkedMcIds.add(mcId);
                        dedupReusedAssets++;
                        createdLinks++;
                    } else {
                        String rawTitle = !str(row.get("ten_mc")).isBlank() ? str(row.get("ten_mc")) : displayCode;
                        String titleVi = LegacyMetadataParser.normalizeNfc(rawTitle);
                        String issuerRaw = LegacyMetadataParser.normalizeNfc(str(row.get("noi_ban_hanh")));
                        LegacyMetadataParser.ParsedDocMeta parsed = LegacyMetadataParser.parseSoNgayThang(str(row.get("so_ngay_thang")));

                        String docNumber = parsed.docNumber;
                        String issueDate = parsed.issueDateIso;
                        String expireDate = null;
                        Integer sourceDocId = null;
                        String descNote = (parsed.note != null && !parsed.note.isBlank()) ? "Thời gian/Ghi chú gốc: " + parsed.note : null;

                        List<Integer> assetTags = new ArrayList<>(reviewTagIds);
                        if (matchV17Docs && docNumber != null && !docNumber.isBlank()) {
                            String normKey = normalizeDocKey(docNumber);
                            V17DocInfo v17 = v17DocsByCode.get(normKey);
                            if (v17 != null) {
                                sourceDocId = v17.documentId;
                                if ((issueDate == null || issueDate.isBlank()) && v17.issueDate != null && !v17.issueDate.isBlank()) {
                                    issueDate = v17.issueDate;
                                }
                                if (v17.expireDate != null && !v17.expireDate.isBlank()) {
                                    expireDate = v17.expireDate;
                                }
                                if (issuerRaw.isBlank() && v17.issuingBody != null && !v17.issuingBody.isBlank()) {
                                    issuerRaw = v17.issuingBody;
                                }
                                List<Integer> docTags = v17TagsByDocId.get(v17.documentId);
                                if (docTags != null) assetTags.addAll(docTags);
                            }
                        }

                        String categoryCode = LegacyMetadataParser.inferCategoryCode(titleVi, docNumber, path);
                        String visScope = LegacyMetadataParser.inferVisibilityScope(issuerRaw, dt, titleVi, visibilityPolicy);
                        LegacyMetadataParser.OrgMatch orgMatch = LegacyMetadataParser.matchOwnerOrg(issuerRaw, orgs);
                        String ownerOrgId = orgMatch.matched ? orgMatch.orgId : caller.getOrgId();
                        String ownerOrgName = orgMatch.matched ? orgMatch.orgName : (!issuerRaw.isBlank() ? issuerRaw : caller.getOrgName());
                        String status = (archiveBeforeYear > 0 && toYear > 0 && toYear < archiveBeforeYear) ? "ARCHIVED" : "ACTIVE";

                        String assetUuid = UUID.randomUUID().toString();
                        String assetCode = vaultService.generateNextAssetCode();

                        jdbcTemplate.update(
                            "INSERT INTO dbo.evidence_vault_assets " +
                            "(asset_uuid, asset_code, title_vi, description, doc_number, issue_date, expire_date, issuing_body, " +
                            " category_code, visibility_scope, owner_org_id, owner_org_name, source_document_id, source_legacy_mc_id, " +
                            " ocr_content, status, created_by, created_by_name, updated_by) " +
                            "VALUES (?, ?, ?, ?, ?, TRY_CONVERT(DATE, ?), TRY_CONVERT(DATE, ?), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            assetUuid, assetCode, truncate(titleVi, 500), emptyToNull(descNote),
                            emptyToNull(truncate(docNumber, 150)), emptyToNull(issueDate), emptyToNull(expireDate),
                            emptyToNull(truncate(issuerRaw, 255)),
                            categoryCode, visScope,
                            emptyToNull(ownerOrgId), emptyToNull(truncate(ownerOrgName, 255)),
                            sourceDocId, mcId,
                            hasOcr ? ocrContent : null, status,
                            caller.getUserId(), caller.getDisplayName(), caller.getUserId()
                        );

                        String origName = !str(row.get("ten_file")).isBlank() ? str(row.get("ten_file")) : srcFile.getName();
                        JSONObject stored = vaultService.copyOrLinkFileIntoVault(
                            assetUuid, srcFile, origName, 1, "ORIGINAL_VI", "NONE",
                            "Di trú tự động từ minh chứng cũ " + displayCode, storageMode, sha256, caller
                        );
                        long fileId = stored.getLong("file_id");
                        jdbcTemplate.update(
                            "UPDATE dbo.evidence_vault_assets SET current_file_id = ? WHERE asset_uuid = ?",
                            fileId, assetUuid
                        );

                        if (!assetTags.isEmpty()) {
                            vaultService.appendTags(assetUuid, assetTags);
                        }

                        Long pinId = (isLocked == 1) ? fileId : null;
                        jdbcTemplate.update(
                            "INSERT INTO dbo.evidence_cycle_links " +
                            "(asset_uuid, kd_id, doituong_kd, frame_id, display_code, pinned_file_id, legacy_mc_id, notes, linked_by, linked_by_name) " +
                            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                            assetUuid, kdId, dt, frameId, displayCode, pinId, mcId,
                            "Di trú tự động từ minh chứng gốc MOET", caller.getUserId(), caller.getDisplayName()
                        );

                        sha256ToAsset.put(sha256, new ExistingAssetInfo(assetUuid, assetCode, fileId, hasOcr));
                        linkedMcIds.add(mcId);
                        createdAssets++;
                        createdLinks++;
                    }
                } catch (Exception rowEx) {
                    errorCount++;
                    appendErrorSample(errorSamples, mcId, maMc, path, rowEx.getMessage());
                }

                if (processed % 25 == 0) {
                    updateJobProgress(jobId, processed, skippedMissing, skippedAlreadyLinked, createdAssets, dedupReusedAssets, createdLinks, errorCount);
                }
            }

            JSONObject summary = new JSONObject();
            summary.put("visibility_policy", visibilityPolicy);
            summary.put("storage_mode", storageMode);
            summary.put("archive_before_year", archiveBeforeYear);
            summary.put("add_review_tags", addReviewTags);
            summary.put("match_v17_documents", matchV17Docs);
            summary.put("error_samples", errorSamples);
            summary.put("missing_samples", missingSamples);

            String finalStatus = cancelRequested.get() ? "CANCELLED" : "COMPLETED";
            finalizeJob(jobId, finalStatus, processed, skippedMissing, skippedAlreadyLinked, createdAssets, dedupReusedAssets, createdLinks, errorCount, summary.toString(), null);
            vaultService.writeAudit(null, "BATCH_BACKFILL", caller,
                "Job #" + jobId + " (" + finalStatus + "): tạo " + createdAssets + " tài sản mới, chống trùng " +
                dedupReusedAssets + ", tạo " + createdLinks + " liên kết, thiếu tệp " + skippedMissing + ", lỗi " + errorCount);
        } catch (Exception e) {
            finalizeJob(jobId, "FAILED", processed, skippedMissing, skippedAlreadyLinked, createdAssets, dedupReusedAssets, createdLinks, errorCount + 1, null, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // INTERNAL HELPERS
    // -------------------------------------------------------------------------
    private void requireAdminOrTtkt(VaultCallerContext caller) {
        if (caller == null || !caller.isTtktOrAdmin()) {
            throw new EvidenceVaultService.VaultAccessException(403, "Chỉ quản trị viên hoặc cán bộ TTKT/ĐBCL mới được phép chạy kiểm toán và di trú dữ liệu cũ.");
        }
    }

    private void reconcileStaleRunningJobs() {
        if (activeJobId.get() != 0) return;
        try {
            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_migration_jobs " +
                "SET status = 'FAILED', finished_at = SYSDATETIME(), updated_at = SYSDATETIME(), " +
                "    error_message = N'Gián đoạn do máy chủ khởi động lại — có thể chạy lại để tiếp tục' " +
                "WHERE status IN ('PENDING','RUNNING')"
            );
        } catch (Exception ignored) {}
    }

    private long insertJobRecord(String jobType, String paramsJson, VaultCallerContext caller) {
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.evidence_vault_migration_jobs (job_type, status, params_json, started_by, started_by_name) " +
                "VALUES (?, 'RUNNING', ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, jobType);
            ps.setString(2, paramsJson);
            ps.setString(3, caller.getUserId());
            ps.setString(4, caller.getDisplayName());
            return ps;
        }, kh);
        return kh.getKey().longValue();
    }

    private void updateJobProgress(
            long jobId, int processed, int missing, int alreadyLinked,
            int createdAssets, int dedupReused, int createdLinks, int errors) {
        try {
            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_migration_jobs SET " +
                "  processed_rows = ?, skipped_missing_file = ?, skipped_already_linked = ?, " +
                "  created_assets = ?, dedup_reused_assets = ?, created_links = ?, error_count = ?, " +
                "  updated_at = SYSDATETIME() " +
                "WHERE job_id = ?",
                processed, missing, alreadyLinked, createdAssets, dedupReused, createdLinks, errors, jobId
            );
        } catch (Exception ignored) {}
    }

    private void finalizeJob(
            long jobId, String status, int processed, int missing, int alreadyLinked,
            int createdAssets, int dedupReused, int createdLinks, int errors,
            String summaryJson, String errorMessage) {
        try {
            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_migration_jobs SET " +
                "  status = ?, processed_rows = ?, skipped_missing_file = ?, skipped_already_linked = ?, " +
                "  created_assets = ?, dedup_reused_assets = ?, created_links = ?, error_count = ?, " +
                "  summary_json = ?, error_message = ?, finished_at = SYSDATETIME(), updated_at = SYSDATETIME() " +
                "WHERE job_id = ?",
                status, processed, missing, alreadyLinked, createdAssets, dedupReused, createdLinks, errors,
                summaryJson, errorMessage, jobId
            );
        } catch (Exception ignored) {}
    }

    private Set<String> loadExistingVaultHashes() {
        Set<String> hashes = new HashSet<>();
        try {
            List<String> rows = jdbcTemplate.queryForList(
                "SELECT DISTINCT f.sha256_hash " +
                "FROM dbo.evidence_vault_files f WITH (NOLOCK) " +
                "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = f.asset_uuid " +
                "WHERE f.is_deleted = 0 AND a.is_deleted = 0 AND f.sha256_hash IS NOT NULL AND f.sha256_hash <> ''",
                String.class
            );
            for (String h : rows) {
                if (h != null && !h.isBlank()) hashes.add(h.trim().toLowerCase(Locale.ROOT));
            }
        } catch (Exception ignored) {}
        return hashes;
    }

    private Map<String, ExistingAssetInfo> loadExistingAssetsByHash() {
        Map<String, ExistingAssetInfo> map = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT f.sha256_hash, CAST(a.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code, a.current_file_id, " +
                "       CASE WHEN a.ocr_content IS NOT NULL AND DATALENGTH(a.ocr_content) > 0 THEN 1 ELSE 0 END AS has_ocr " +
                "FROM dbo.evidence_vault_files f WITH (NOLOCK) " +
                "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = f.asset_uuid " +
                "WHERE f.is_deleted = 0 AND a.is_deleted = 0 AND f.sha256_hash IS NOT NULL AND f.sha256_hash <> '' " +
                "ORDER BY a.created_at ASC"
            );
            for (Map<String, Object> r : rows) {
                String hash = str(r.get("sha256_hash")).toLowerCase(Locale.ROOT);
                if (!hash.isEmpty() && !map.containsKey(hash)) {
                    map.put(hash, new ExistingAssetInfo(
                        str(r.get("asset_uuid")),
                        str(r.get("asset_code")),
                        r.get("current_file_id") instanceof Number ? ((Number) r.get("current_file_id")).longValue() : null,
                        toInt(r.get("has_ocr")) == 1
                    ));
                }
            }
        } catch (Exception ignored) {}
        return map;
    }

    private List<Integer> loadReviewTagIds() {
        try {
            return jdbcTemplate.queryForList(
                "SELECT tag_id FROM dbo.document_tags WITH (NOLOCK) WHERE tag_code IN ('LEGACY_IMPORT','CHO_RA_SOAT')",
                Integer.class
            );
        } catch (Exception ignored) {
            return Collections.emptyList();
        }
    }

    private Map<String, V17DocInfo> loadV17DocsByCode() {
        Map<String, V17DocInfo> map = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT document_id, doc_code, issuing_body, " +
                "       CONVERT(VARCHAR(10), issue_date, 120) AS issue_date, " +
                "       CONVERT(VARCHAR(10), expire_date, 120) AS expire_date " +
                "FROM dbo.documents WITH (NOLOCK) " +
                "WHERE (is_deleted IS NULL OR is_deleted = 0) AND doc_code IS NOT NULL AND LTRIM(RTRIM(doc_code)) <> ''"
            );
            for (Map<String, Object> r : rows) {
                String key = normalizeDocKey(str(r.get("doc_code")));
                if (!key.isEmpty() && !map.containsKey(key)) {
                    map.put(key, new V17DocInfo(
                        toInt(r.get("document_id")),
                        str(r.get("doc_code")),
                        str(r.get("issue_date")),
                        str(r.get("expire_date")),
                        str(r.get("issuing_body"))
                    ));
                }
            }
        } catch (Exception ignored) {}
        return map;
    }

    private Map<Integer, List<Integer>> loadV17DocTags() {
        Map<Integer, List<Integer>> map = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT document_id, tag_id FROM dbo.document_tag_map WITH (NOLOCK)"
            );
            for (Map<String, Object> r : rows) {
                map.computeIfAbsent(toInt(r.get("document_id")), k -> new ArrayList<>()).add(toInt(r.get("tag_id")));
            }
        } catch (Exception ignored) {}
        return map;
    }

    private JSONObject mapJobRow(Map<String, Object> r, boolean includeSummary) {
        JSONObject obj = new JSONObject();
        obj.put("job_id", ((Number) r.get("job_id")).longValue());
        obj.put("job_type", str(r.get("job_type")));
        obj.put("status", str(r.get("status")));
        obj.put("total_candidates", toInt(r.get("total_candidates")));
        obj.put("processed_rows", toInt(r.get("processed_rows")));
        obj.put("skipped_missing_file", toInt(r.get("skipped_missing_file")));
        obj.put("skipped_already_linked", toInt(r.get("skipped_already_linked")));
        obj.put("created_assets", toInt(r.get("created_assets")));
        obj.put("dedup_reused_assets", toInt(r.get("dedup_reused_assets")));
        obj.put("created_links", toInt(r.get("created_links")));
        obj.put("error_count", toInt(r.get("error_count")));
        obj.put("error_message", str(r.get("error_message")));
        obj.put("started_by", str(r.get("started_by")));
        obj.put("started_by_name", str(r.get("started_by_name")));
        obj.put("started_at", str(r.get("started_at")));
        obj.put("finished_at", str(r.get("finished_at")));
        obj.put("updated_at", str(r.get("updated_at")));

        String paramsRaw = r.get("params_json") != null ? r.get("params_json").toString() : "";
        if (!paramsRaw.isBlank()) {
            try { obj.put("params", new JSONObject(paramsRaw)); } catch (Exception ignored) { obj.put("params", new JSONObject()); }
        } else {
            obj.put("params", new JSONObject());
        }

        if (includeSummary) {
            String summaryRaw = r.get("summary_json") != null ? r.get("summary_json").toString() : "";
            if (!summaryRaw.isBlank()) {
                try { obj.put("summary", new JSONObject(summaryRaw)); } catch (Exception ignored) { obj.put("summary", JSONObject.NULL); }
            } else {
                obj.put("summary", JSONObject.NULL);
            }
        }
        return obj;
    }

    private JSONObject normalizeBackfillOptions(JSONObject options) {
        JSONObject out = new JSONObject();
        JSONObject src = options != null ? options : new JSONObject();
        out.put("kd_ids", new JSONArray(parseIntArray(src.optJSONArray("kd_ids"))));

        String policy = src.optString("visibility_policy", LegacyMetadataParser.POLICY_SMART_DEFAULT).trim().toUpperCase(Locale.ROOT);
        if (!LegacyMetadataParser.POLICY_ALL_DEPT_ONLY.equals(policy)
                && !LegacyMetadataParser.POLICY_ALL_INTERNAL_TTKT.equals(policy)
                && !LegacyMetadataParser.POLICY_ALL_INSTITUTE_PUBLIC.equals(policy)) {
            policy = LegacyMetadataParser.POLICY_SMART_DEFAULT;
        }
        out.put("visibility_policy", policy);

        String storageMode = "HARDLINK".equalsIgnoreCase(src.optString("storage_mode", "COPY")) ? "HARDLINK" : "COPY";
        out.put("storage_mode", storageMode);
        out.put("archive_before_year", Math.max(0, src.optInt("archive_before_year", 0)));
        out.put("add_review_tags", src.optBoolean("add_review_tags", true));
        out.put("match_v17_documents", src.optBoolean("match_v17_documents", true));
        return out;
    }

    private static void appendKdFilter(String alias, List<Integer> kdIds, StringBuilder sql, List<Object> params) {
        if (kdIds != null && !kdIds.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(kdIds.size(), "?"));
            sql.append(" AND ").append(alias).append(".kd_id IN (").append(placeholders).append(") ");
            params.addAll(kdIds);
        }
    }

    private static void appendErrorSample(JSONArray arr, int mcId, String maMc, String path, String errMsg) {
        if (arr.length() >= MAX_SAMPLE_ITEMS) return;
        JSONObject o = new JSONObject();
        o.put("mc_id", mcId);
        o.put("ma_mc", maMc);
        o.put("path", path);
        o.put("error", errMsg != null ? truncate(errMsg, 300) : "Unknown error");
        arr.put(o);
    }

    private static List<Integer> sanitizeKdIds(List<Integer> raw) {
        List<Integer> out = new ArrayList<>();
        if (raw == null) return out;
        for (Integer v : raw) {
            if (v != null && v > 0 && !out.contains(v)) out.add(v);
        }
        return out;
    }

    private static List<Integer> parseIntArray(JSONArray arr) {
        List<Integer> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            int v = arr.optInt(i, -1);
            if (v > 0 && !out.contains(v)) out.add(v);
        }
        return out;
    }

    private static String normalizeDocKey(String docCode) {
        if (docCode == null) return "";
        return LegacyMetadataParser.normalizeNfc(docCode).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String emptyToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static int toInt(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }
}
