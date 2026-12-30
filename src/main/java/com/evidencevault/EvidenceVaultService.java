package com.evidencevault;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import com.config.Config;
import com.document.DocumentExtend;
import com.minhchung.MCExtend;

@Service
public class EvidenceVaultService {

    public static class VaultAccessException extends RuntimeException {
        private final int statusCode;
        public VaultAccessException(int statusCode, String message) {
            super(message);
            this.statusCode = statusCode;
        }
        public int getStatusCode() { return statusCode; }
    }

    public static class ResolvedVaultFile {
        public final String status; // NOT_LINKED, FORBIDDEN, NOT_FOUND, FOUND
        public final File file;
        public final String displayFilename;
        public final String mimeType;
        public final String assetUuid;
        public final String visibilityScope;

        public ResolvedVaultFile(String status, File file, String displayFilename, String mimeType, String assetUuid, String visibilityScope) {
            this.status = status;
            this.file = file;
            this.displayFilename = displayFilename;
            this.mimeType = mimeType;
            this.assetUuid = assetUuid;
            this.visibilityScope = visibilityScope;
        }

        public static ResolvedVaultFile notLinked() {
            return new ResolvedVaultFile("NOT_LINKED", null, null, null, null, null);
        }
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    @Qualifier("evidenceJdbcTemplate")
    private JdbcTemplate evidenceJdbcTemplate;

    @Autowired(required = false)
    private MCExtend mcExtend;

    @Autowired(required = false)
    private DocumentExtend documentExtend;

    // -------------------------------------------------------------------------
    // 1. LIST / SEARCH VAULT ASSETS (Visibility-enforced in SQL)
    // -------------------------------------------------------------------------
    public JSONObject listAssets(
            VaultCallerContext caller,
            String keyword,
            String categoryCode,
            String visibilityFilter,
            String status,
            List<Integer> tagIds,
            String tagMode,
            Boolean hasEnglish,
            int page,
            int pageSize) {
        return listAssets(caller, keyword, categoryCode, visibilityFilter, status, tagIds, tagMode, hasEnglish, "newest", page, pageSize);
    }

    public JSONObject listAssets(
            VaultCallerContext caller,
            String keyword,
            String categoryCode,
            String visibilityFilter,
            String status,
            List<Integer> tagIds,
            String tagMode,
            Boolean hasEnglish,
            String sortBy,
            int page,
            int pageSize) {

        int safePage = Math.max(page, 1);
        int safePageSize = Math.min(Math.max(pageSize, 1), 100);
        int offset = (safePage - 1) * safePageSize;

        StringBuilder where = new StringBuilder(" WHERE a.is_deleted = 0 ");
        List<Object> params = new ArrayList<>();

        // Strict server-side visibility enforcement
        appendVisibilityWhere("a", caller, where, params);

        if (visibilityFilter != null && !visibilityFilter.isBlank() && !"ALL".equalsIgnoreCase(visibilityFilter)) {
            String normVis = EvidenceVaultAuthHelper.normalizeScope(visibilityFilter);
            if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(normVis) && !caller.isTtktOrAdmin()) {
                JSONObject empty = new JSONObject();
                empty.put("items", new JSONArray());
                empty.put("total", 0);
                empty.put("page", safePage);
                empty.put("page_size", safePageSize);
                empty.put("stats", getVaultStats(caller));
                return empty;
            }
            where.append(" AND a.visibility_scope = ? ");
            params.add(normVis);
        }

        if (categoryCode != null && !categoryCode.isBlank() && !"ALL".equalsIgnoreCase(categoryCode)) {
            where.append(" AND a.category_code = ? ");
            params.add(categoryCode.trim().toUpperCase(Locale.ROOT));
        }

        if (status != null && !status.isBlank() && !"ALL".equalsIgnoreCase(status)) {
            where.append(" AND a.status = ? ");
            params.add(status.trim().toUpperCase(Locale.ROOT));
        }

        if (keyword != null && !keyword.isBlank()) {
            String pattern = "%" + keyword.trim() + "%";
            where.append(" AND (a.asset_code LIKE ? OR a.title_vi LIKE ? OR a.title_en LIKE ? ")
                 .append("      OR a.doc_number LIKE ? OR a.issuing_body LIKE ? OR a.ocr_content LIKE ?) ");
            for (int i = 0; i < 6; i++) params.add(pattern);
        }

        if (Boolean.TRUE.equals(hasEnglish)) {
            where.append(" AND EXISTS (SELECT 1 FROM dbo.evidence_vault_files ef WITH (NOLOCK) ")
                 .append("             WHERE ef.asset_uuid = a.asset_uuid AND ef.is_deleted = 0 ")
                 .append("               AND ef.variant_type IN ('ORIGINAL_EN','TRANSLATION_EN','EXEC_SUMMARY_EN')) ");
        } else if (Boolean.FALSE.equals(hasEnglish)) {
            where.append(" AND NOT EXISTS (SELECT 1 FROM dbo.evidence_vault_files ef WITH (NOLOCK) ")
                 .append("                 WHERE ef.asset_uuid = a.asset_uuid AND ef.is_deleted = 0 ")
                 .append("                   AND ef.variant_type IN ('ORIGINAL_EN','TRANSLATION_EN','EXEC_SUMMARY_EN')) ");
        }

        if (tagIds != null && !tagIds.isEmpty()) {
            String placeholders = String.join(",", Collections.nCopies(tagIds.size(), "?"));
            if ("OR".equalsIgnoreCase(tagMode)) {
                where.append(" AND EXISTS (SELECT 1 FROM dbo.evidence_vault_tag_map tm WITH (NOLOCK) ")
                     .append("             WHERE tm.asset_uuid = a.asset_uuid AND tm.tag_id IN (").append(placeholders).append(")) ");
                params.addAll(tagIds);
            } else {
                where.append(" AND a.asset_uuid IN (SELECT tm.asset_uuid FROM dbo.evidence_vault_tag_map tm WITH (NOLOCK) ")
                     .append("                        WHERE tm.tag_id IN (").append(placeholders).append(") ")
                     .append("                        GROUP BY tm.asset_uuid HAVING COUNT(DISTINCT tm.tag_id) = ?) ");
                params.addAll(tagIds);
                params.add(tagIds.size());
            }
        }

        String countSql = "SELECT COUNT(*) FROM dbo.evidence_vault_assets a WITH (NOLOCK) " + where;
        Integer total = jdbcTemplate.queryForObject(countSql, Integer.class, params.toArray());
        int totalCount = total != null ? total : 0;

        String orderClause;
        if ("usage_desc".equalsIgnoreCase(sortBy)) {
            orderClause = " ORDER BY usage_count DESC, a.created_at DESC ";
        } else if ("title_asc".equalsIgnoreCase(sortBy)) {
            orderClause = " ORDER BY a.title_vi ASC, a.created_at DESC ";
        } else {
            orderClause = " ORDER BY a.created_at DESC ";
        }

        String dataSql =
            "SELECT CAST(a.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code, a.title_vi, a.title_en, " +
            "       a.description, a.doc_number, CONVERT(VARCHAR(10), a.issue_date, 120) AS issue_date, " +
            "       CONVERT(VARCHAR(10), a.effective_date, 120) AS effective_date, " +
            "       CONVERT(VARCHAR(10), a.expire_date, 120) AS expire_date, " +
            "       a.issuing_body, a.category_code, a.visibility_scope, a.owner_org_id, a.owner_org_name, " +
            "       a.source_document_id, a.source_legacy_mc_id, a.current_file_id, a.status, " +
            "       CASE WHEN a.ocr_content IS NOT NULL AND LEN(a.ocr_content) > 0 THEN 1 ELSE 0 END AS has_ocr, " +
            "       a.created_by, a.created_by_name, CONVERT(VARCHAR(19), a.created_at, 120) AS created_at, " +
            "       CONVERT(VARCHAR(19), a.updated_at, 120) AS updated_at, " +
            "       cf.original_filename AS current_filename, cf.file_ext AS current_file_ext, " +
            "       cf.file_size AS current_file_size, cf.version_no AS current_version_no, cf.mime_type AS current_mime_type, " +
            "       (SELECT COUNT(*) FROM dbo.evidence_cycle_links cl WITH (NOLOCK) WHERE cl.asset_uuid = a.asset_uuid AND cl.is_deleted = 0) AS usage_count, " +
            "       (SELECT COUNT(*) FROM dbo.evidence_vault_files ef WITH (NOLOCK) WHERE ef.asset_uuid = a.asset_uuid AND ef.is_deleted = 0 " +
            "          AND ef.variant_type IN ('ORIGINAL_EN','TRANSLATION_EN','EXEC_SUMMARY_EN')) AS en_file_count " +
            "FROM dbo.evidence_vault_assets a WITH (NOLOCK) " +
            "LEFT JOIN dbo.evidence_vault_files cf WITH (NOLOCK) ON cf.file_id = a.current_file_id " +
            where +
            orderClause +
            " OFFSET ? ROWS FETCH NEXT ? ROWS ONLY";

        List<Object> dataParams = new ArrayList<>(params);
        dataParams.add(offset);
        dataParams.add(safePageSize);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(dataSql, dataParams.toArray());
        List<String> uuids = new ArrayList<>();
        for (Map<String, Object> r : rows) {
            uuids.add(str(r.get("asset_uuid")));
        }

        Map<String, JSONArray> tagsByAsset = loadTagsForAssets(uuids);

        JSONArray items = new JSONArray();
        for (Map<String, Object> r : rows) {
            String uuid = str(r.get("asset_uuid"));
            String visScope = str(r.get("visibility_scope"));
            String ownerOrgId = str(r.get("owner_org_id"));
            String createdBy = str(r.get("created_by"));

            JSONObject obj = new JSONObject();
            obj.put("asset_uuid", uuid);
            obj.put("asset_code", str(r.get("asset_code")));
            obj.put("title_vi", str(r.get("title_vi")));
            obj.put("title_en", str(r.get("title_en")));
            obj.put("description", str(r.get("description")));
            obj.put("doc_number", str(r.get("doc_number")));
            obj.put("issue_date", nullableStr(r.get("issue_date")));
            obj.put("effective_date", nullableStr(r.get("effective_date")));
            obj.put("expire_date", nullableStr(r.get("expire_date")));
            obj.put("issuing_body", str(r.get("issuing_body")));
            obj.put("category_code", str(r.get("category_code")));
            obj.put("visibility_scope", visScope);
            obj.put("owner_org_id", ownerOrgId);
            obj.put("owner_org_name", str(r.get("owner_org_name")));
            obj.put("source_document_id", r.get("source_document_id") != null ? r.get("source_document_id") : JSONObject.NULL);
            obj.put("source_legacy_mc_id", r.get("source_legacy_mc_id") != null ? r.get("source_legacy_mc_id") : JSONObject.NULL);
            obj.put("current_file_id", r.get("current_file_id") != null ? r.get("current_file_id") : JSONObject.NULL);
            obj.put("current_filename", str(r.get("current_filename")));
            obj.put("current_file_ext", str(r.get("current_file_ext")));
            obj.put("current_file_size", r.get("current_file_size") != null ? ((Number) r.get("current_file_size")).longValue() : 0L);
            obj.put("current_version_no", r.get("current_version_no") != null ? ((Number) r.get("current_version_no")).intValue() : 1);
            obj.put("current_mime_type", str(r.get("current_mime_type")));
            obj.put("status", str(r.get("status")));
            obj.put("has_ocr", toInt(r.get("has_ocr")) == 1);
            obj.put("has_english", toInt(r.get("en_file_count")) > 0);
            obj.put("usage_count", toInt(r.get("usage_count")));
            obj.put("created_by", createdBy);
            obj.put("created_by_name", str(r.get("created_by_name")));
            obj.put("created_at", str(r.get("created_at")));
            obj.put("updated_at", str(r.get("updated_at")));
            obj.put("tags", tagsByAsset.getOrDefault(uuid, new JSONArray()));
            obj.put("can_edit", EvidenceVaultAuthHelper.canModifyAsset(caller, createdBy, visScope, ownerOrgId));
            items.put(obj);
        }

        JSONObject out = new JSONObject();
        out.put("items", items);
        out.put("total", totalCount);
        out.put("page", safePage);
        out.put("page_size", safePageSize);
        out.put("stats", getVaultStats(caller));
        return out;
    }

    private void appendVisibilityWhere(String alias, VaultCallerContext caller, StringBuilder where, List<Object> params) {
        if (!caller.isTtktOrAdmin()) {
            where.append(" AND (").append(alias).append(".visibility_scope = 'INSTITUTE_PUBLIC' ")
                 .append("      OR (").append(alias).append(".visibility_scope = 'DEPT_ONLY' AND ( ")
                 .append("           (").append(alias).append(".owner_org_id IS NOT NULL AND ").append(alias).append(".owner_org_id <> '' AND ").append(alias).append(".owner_org_id = ?) ")
                 .append("           OR ").append(alias).append(".created_by = ? ");
            params.add(caller.getOrgId());
            params.add(caller.getUserId());
            if (!caller.getEmail().isBlank()) {
                where.append(" OR LOWER(").append(alias).append(".created_by) = LOWER(?) ");
                params.add(caller.getEmail());
            }
            where.append("      ))) ");
        }
    }

    public JSONObject getVaultStats(VaultCallerContext caller) {
        StringBuilder visWhere = new StringBuilder(" WHERE a.is_deleted = 0 ");
        List<Object> params = new ArrayList<>();
        appendVisibilityWhere("a", caller, visWhere, params);

        String sql =
            "SELECT COUNT(*) AS total_assets, " +
            "       COALESCE(SUM(CASE WHEN a.visibility_scope = 'INSTITUTE_PUBLIC' THEN 1 ELSE 0 END), 0) AS public_count, " +
            "       COALESCE(SUM(CASE WHEN a.visibility_scope = 'DEPT_ONLY' THEN 1 ELSE 0 END), 0) AS dept_count, " +
            "       COALESCE(SUM(CASE WHEN a.visibility_scope = 'INTERNAL_TTKT' THEN 1 ELSE 0 END), 0) AS ttkt_count, " +
            "       COALESCE(SUM(CASE WHEN en.asset_uuid IS NOT NULL THEN 1 ELSE 0 END), 0) AS en_ready_count " +
            "FROM dbo.evidence_vault_assets a WITH (NOLOCK) " +
            "LEFT JOIN ( " +
            "    SELECT DISTINCT ef.asset_uuid " +
            "    FROM dbo.evidence_vault_files ef WITH (NOLOCK) " +
            "    WHERE ef.is_deleted = 0 " +
            "      AND ef.variant_type IN ('ORIGINAL_EN','TRANSLATION_EN','EXEC_SUMMARY_EN') " +
            ") en ON en.asset_uuid = a.asset_uuid " +
            visWhere;

        Map<String, Object> row = jdbcTemplate.queryForMap(sql, params.toArray());

        StringBuilder linksWhere = new StringBuilder(" WHERE cl.is_deleted = 0 AND ax.is_deleted = 0 ");
        List<Object> linkParams = new ArrayList<>();
        appendVisibilityWhere("ax", caller, linksWhere, linkParams);

        String linksSql =
            "SELECT COUNT(*) " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets ax WITH (NOLOCK) ON ax.asset_uuid = cl.asset_uuid " +
            linksWhere;

        Integer totalLinks = jdbcTemplate.queryForObject(linksSql, Integer.class, linkParams.toArray());

        JSONObject stats = new JSONObject();
        stats.put("total_assets", toInt(row.get("total_assets")));
        stats.put("public_count", toInt(row.get("public_count")));
        stats.put("dept_count", toInt(row.get("dept_count")));
        stats.put("ttkt_count", caller.isTtktOrAdmin() ? toInt(row.get("ttkt_count")) : 0);
        stats.put("total_links", totalLinks != null ? totalLinks : 0);
        stats.put("en_ready_count", toInt(row.get("en_ready_count")));
        return stats;
    }

    // -------------------------------------------------------------------------
    // 2. ASSET DETAIL & "WHERE USED"
    // -------------------------------------------------------------------------
    public JSONObject getAssetDetail(VaultCallerContext caller, String assetUuidStr) {
        Map<String, Object> a = findAssetRow(assetUuidStr);
        if (a == null) {
            throw new VaultAccessException(404, "Không tìm thấy minh chứng trong Kho dùng chung");
        }
        String visScope = str(a.get("visibility_scope"));
        String ownerOrgId = str(a.get("owner_org_id"));
        String createdBy = str(a.get("created_by"));
        if (!EvidenceVaultAuthHelper.canViewAsset(caller, visScope, ownerOrgId, createdBy)) {
            throw new VaultAccessException(403, "Bạn không có quyền truy cập minh chứng này (Giới hạn bảo mật: " + visScope + ")");
        }

        JSONObject obj = new JSONObject();
        obj.put("asset_uuid", str(a.get("asset_uuid")));
        obj.put("asset_code", str(a.get("asset_code")));
        obj.put("title_vi", str(a.get("title_vi")));
        obj.put("title_en", str(a.get("title_en")));
        obj.put("description", str(a.get("description")));
        obj.put("doc_number", str(a.get("doc_number")));
        obj.put("issue_date", nullableStr(a.get("issue_date")));
        obj.put("effective_date", nullableStr(a.get("effective_date")));
        obj.put("expire_date", nullableStr(a.get("expire_date")));
        obj.put("issuing_body", str(a.get("issuing_body")));
        obj.put("category_code", str(a.get("category_code")));
        obj.put("visibility_scope", visScope);
        obj.put("owner_org_id", ownerOrgId);
        obj.put("owner_org_name", str(a.get("owner_org_name")));
        obj.put("source_document_id", a.get("source_document_id") != null ? a.get("source_document_id") : JSONObject.NULL);
        obj.put("source_legacy_mc_id", a.get("source_legacy_mc_id") != null ? a.get("source_legacy_mc_id") : JSONObject.NULL);
        obj.put("current_file_id", a.get("current_file_id") != null ? a.get("current_file_id") : JSONObject.NULL);
        obj.put("ocr_content", str(a.get("ocr_content")));
        obj.put("status", str(a.get("status")));
        obj.put("created_by", createdBy);
        obj.put("created_by_name", str(a.get("created_by_name")));
        obj.put("created_at", str(a.get("created_at")));
        obj.put("updated_at", str(a.get("updated_at")));
        obj.put("can_edit", EvidenceVaultAuthHelper.canModifyAsset(caller, createdBy, visScope, ownerOrgId));

        // Tags
        Map<String, JSONArray> tagMap = loadTagsForAssets(Collections.singletonList(assetUuidStr));
        obj.put("tags", tagMap.getOrDefault(assetUuidStr, new JSONArray()));

        // Files (versions & variants)
        List<Map<String, Object>> fRows = jdbcTemplate.queryForList(
            "SELECT file_id, version_no, variant_type, translation_status, original_filename, " +
            "       storage_path, file_size, file_ext, mime_type, sha256_hash, change_note, " +
            "       is_current, uploaded_by_name, CONVERT(VARCHAR(19), uploaded_at, 120) AS uploaded_at " +
            "FROM dbo.evidence_vault_files WITH (NOLOCK) " +
            "WHERE asset_uuid = ? AND is_deleted = 0 " +
            "ORDER BY CASE WHEN variant_type = 'ORIGINAL_VI' THEN 0 ELSE 1 END, version_no DESC, uploaded_at DESC",
            assetUuidStr
        );
        JSONArray filesArr = new JSONArray();
        for (Map<String, Object> fr : fRows) {
            JSONObject fo = new JSONObject();
            fo.put("file_id", ((Number) fr.get("file_id")).longValue());
            fo.put("version_no", toInt(fr.get("version_no")));
            fo.put("variant_type", str(fr.get("variant_type")));
            fo.put("translation_status", str(fr.get("translation_status")));
            fo.put("original_filename", str(fr.get("original_filename")));
            fo.put("file_size", fr.get("file_size") != null ? ((Number) fr.get("file_size")).longValue() : 0L);
            fo.put("file_ext", str(fr.get("file_ext")));
            fo.put("mime_type", str(fr.get("mime_type")));
            fo.put("sha256_hash", str(fr.get("sha256_hash")));
            fo.put("change_note", str(fr.get("change_note")));
            fo.put("is_current", toInt(fr.get("is_current")) == 1 || Boolean.TRUE.equals(fr.get("is_current")));
            fo.put("uploaded_by_name", str(fr.get("uploaded_by_name")));
            fo.put("uploaded_at", str(fr.get("uploaded_at")));
            filesArr.put(fo);
        }
        obj.put("files", filesArr);

        // Where Used links enriched with kiemdinh info
        List<Map<String, Object>> lRows = jdbcTemplate.queryForList(
            "SELECT link_id, kd_id, doituong_kd, frame_id, display_code, display_title, pinned_file_id, " +
            "       legacy_mc_id, notes, linked_by_name, CONVERT(VARCHAR(19), linked_at, 120) AS linked_at " +
            "FROM dbo.evidence_cycle_links WITH (NOLOCK) " +
            "WHERE asset_uuid = ? AND is_deleted = 0 ORDER BY linked_at DESC",
            assetUuidStr
        );
        JSONArray linksArr = enrichCycleLinks(lRows);
        obj.put("links", linksArr);
        obj.put("usage_count", linksArr.length());

        // Recent audit logs (only for editors / TTKT)
        if (caller.isTtktOrAdmin() || EvidenceVaultAuthHelper.canModifyAsset(caller, createdBy, visScope, ownerOrgId)) {
            List<Map<String, Object>> auditRows = jdbcTemplate.queryForList(
                "SELECT TOP 20 log_id, action, actor_name, details, CONVERT(VARCHAR(19), created_at, 120) AS created_at " +
                "FROM dbo.evidence_vault_audit_logs WITH (NOLOCK) " +
                "WHERE asset_uuid = ? ORDER BY created_at DESC",
                assetUuidStr
            );
            JSONArray auditArr = new JSONArray();
            for (Map<String, Object> lr : auditRows) {
                JSONObject lo = new JSONObject();
                lo.put("log_id", ((Number) lr.get("log_id")).longValue());
                lo.put("action", str(lr.get("action")));
                lo.put("actor_name", str(lr.get("actor_name")));
                lo.put("details", str(lr.get("details")));
                lo.put("created_at", str(lr.get("created_at")));
                auditArr.put(lo);
            }
            obj.put("audit_logs", auditArr);
        }

        return obj;
    }

    // -------------------------------------------------------------------------
    // 3. SHA-256 DUPLICATE CHECK (Does not leak INTERNAL_TTKT metadata)
    // -------------------------------------------------------------------------
    public JSONObject checkDuplicateByHash(String sha256, VaultCallerContext caller) {
        JSONObject out = new JSONObject();
        out.put("duplicate", false);
        if (sha256 == null || sha256.isBlank()) return out;

        String cleanHash = sha256.trim().toLowerCase(Locale.ROOT);
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT TOP 5 CAST(a.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code, a.title_vi, a.doc_number, " +
            "       a.visibility_scope, a.owner_org_id, a.created_by, f.original_filename, f.version_no " +
            "FROM dbo.evidence_vault_files f WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = f.asset_uuid " +
            "WHERE f.sha256_hash = ? AND f.is_deleted = 0 AND a.is_deleted = 0",
            cleanHash
        );

        JSONArray matches = new JSONArray();
        boolean hiddenConfidentialExists = false;
        for (Map<String, Object> r : rows) {
            if (EvidenceVaultAuthHelper.canViewAsset(caller, str(r.get("visibility_scope")), str(r.get("owner_org_id")), str(r.get("created_by")))) {
                JSONObject m = new JSONObject();
                m.put("asset_uuid", str(r.get("asset_uuid")));
                m.put("asset_code", str(r.get("asset_code")));
                m.put("title_vi", str(r.get("title_vi")));
                m.put("doc_number", str(r.get("doc_number")));
                m.put("visibility_scope", str(r.get("visibility_scope")));
                m.put("original_filename", str(r.get("original_filename")));
                m.put("version_no", toInt(r.get("version_no")));
                matches.put(m);
            } else {
                hiddenConfidentialExists = true;
            }
        }
        out.put("duplicate", matches.length() > 0);
        out.put("matches", matches);
        out.put("confidential_match_exists", hiddenConfidentialExists);
        return out;
    }

    // -------------------------------------------------------------------------
    // 4. UPLOAD / CREATE NEW VAULT ASSET
    // -------------------------------------------------------------------------
    public JSONObject createAsset(
            VaultCallerContext caller,
            MultipartFile file,
            String titleVi,
            String titleEn,
            String description,
            String docNumber,
            String issueDate,
            String effectiveDate,
            String expireDate,
            String issuingBody,
            String categoryCode,
            String visibilityScope,
            String ownerOrgId,
            String ownerOrgName,
            String variantType,
            String translationStatus,
            List<Integer> tagIds,
            Integer sourceDocumentId,
            String ocrContent) throws Exception {

        if (titleVi == null || titleVi.isBlank()) {
            throw new VaultAccessException(400, "Tiêu đề minh chứng không được để trống");
        }
        if (file == null || file.isEmpty()) {
            throw new VaultAccessException(400, "Vui lòng chọn tệp minh chứng để tải lên");
        }

        String normScope = EvidenceVaultAuthHelper.normalizeScope(visibilityScope);
        if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(normScope) && !caller.isTtktOrAdmin()) {
            throw new VaultAccessException(403, "Chỉ cán bộ TTKT/Admin mới có quyền đặt mức bảo mật Nội bộ TTKT");
        }

        String effectiveOrgId = (ownerOrgId != null && !ownerOrgId.isBlank()) ? ownerOrgId.trim() : caller.getOrgId();
        String effectiveOrgName = (ownerOrgName != null && !ownerOrgName.isBlank()) ? ownerOrgName.trim() : caller.getOrgName();
        String catCode = (categoryCode != null && !categoryCode.isBlank()) ? categoryCode.trim().toUpperCase(Locale.ROOT) : "KHAC";
        String varType = normalizeVariantType(variantType);
        String transStatus = normalizeTranslationStatus(translationStatus, varType);

        String assetUuid = UUID.randomUUID().toString();
        String assetCode = generateNextAssetCode();

        jdbcTemplate.update(
            "INSERT INTO dbo.evidence_vault_assets " +
            "(asset_uuid, asset_code, title_vi, title_en, description, doc_number, issue_date, effective_date, expire_date, " +
            " issuing_body, category_code, visibility_scope, owner_org_id, owner_org_name, source_document_id, ocr_content, " +
            " status, created_by, created_by_name, updated_by) " +
            "VALUES (?, ?, ?, ?, ?, ?, TRY_CONVERT(DATE, ?), TRY_CONVERT(DATE, ?), TRY_CONVERT(DATE, ?), ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)",
            assetUuid, assetCode, titleVi.trim(), emptyToNull(titleEn), emptyToNull(description), emptyToNull(docNumber),
            emptyToNull(issueDate), emptyToNull(effectiveDate), emptyToNull(expireDate),
            emptyToNull(issuingBody), catCode, normScope, emptyToNull(effectiveOrgId), emptyToNull(effectiveOrgName),
            sourceDocumentId, emptyToNull(ocrContent),
            caller.getUserId(), caller.getDisplayName(), caller.getUserId()
        );

        JSONObject savedFile = storeAndInsertVaultFile(assetUuid, file, 1, varType, transStatus, "Phiên bản đầu tiên", caller);
        long fileId = savedFile.getLong("file_id");

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_assets SET current_file_id = ?, updated_at = SYSDATETIME() WHERE asset_uuid = ?",
            fileId, assetUuid
        );

        replaceTags(assetUuid, tagIds);
        writeAudit(assetUuid, "UPLOAD", caller, "Tải lên kho dùng chung (" + normScope + "): " + savedFile.getString("original_filename"));

        return getAssetDetail(caller, assetUuid);
    }

    // -------------------------------------------------------------------------
    // 5. ADD NEW VERSION OR BILINGUAL VARIANT
    // -------------------------------------------------------------------------
    public JSONObject addFileVariant(
            VaultCallerContext caller,
            String assetUuid,
            MultipartFile file,
            String variantType,
            String translationStatus,
            String changeNote) throws Exception {

        if (file == null || file.isEmpty()) {
            throw new VaultAccessException(400, "Vui lòng chọn tệp để tải lên");
        }
        Map<String, Object> a = findAssetRow(assetUuid);
        if (a == null) throw new VaultAccessException(404, "Không tìm thấy minh chứng");

        String visScope = str(a.get("visibility_scope"));
        String ownerOrgId = str(a.get("owner_org_id"));
        String createdBy = str(a.get("created_by"));
        if (!EvidenceVaultAuthHelper.canModifyAsset(caller, createdBy, visScope, ownerOrgId)) {
            throw new VaultAccessException(403, "Bạn không có quyền cập nhật phiên bản cho minh chứng này");
        }

        String varType = normalizeVariantType(variantType);
        String transStatus = normalizeTranslationStatus(translationStatus, varType);

        Integer maxVer = jdbcTemplate.queryForObject(
            "SELECT COALESCE(MAX(version_no), 0) FROM dbo.evidence_vault_files WHERE asset_uuid = ? AND variant_type = ? AND is_deleted = 0",
            Integer.class, assetUuid, varType
        );
        int nextVer = (maxVer != null ? maxVer : 0) + 1;

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_files SET is_current = 0 WHERE asset_uuid = ? AND variant_type = ? AND is_deleted = 0",
            assetUuid, varType
        );

        JSONObject savedFile = storeAndInsertVaultFile(assetUuid, file, nextVer, varType, transStatus, changeNote, caller);
        long newFileId = savedFile.getLong("file_id");
        String newStoragePath = savedFile.getString("storage_path");
        String newOrigName = savedFile.getString("original_filename");

        if ("ORIGINAL_VI".equals(varType)) {
            jdbcTemplate.update(
                "UPDATE dbo.evidence_vault_assets SET current_file_id = ?, updated_by = ?, updated_at = SYSDATETIME() WHERE asset_uuid = ?",
                newFileId, caller.getUserId(), assetUuid
            );
            // Update UNPINNED active projected rows in kiemdinh.dbo.TBL_MINHCHUNG (pinned historical cycles remain intact!)
            List<Map<String, Object>> unpinned = jdbcTemplate.queryForList(
                "SELECT legacy_mc_id FROM dbo.evidence_cycle_links " +
                "WHERE asset_uuid = ? AND is_deleted = 0 AND pinned_file_id IS NULL AND legacy_mc_id IS NOT NULL",
                assetUuid
            );
            for (Map<String, Object> ul : unpinned) {
                Integer legacyId = toNullableInt(ul.get("legacy_mc_id"));
                if (legacyId != null) {
                    try {
                        evidenceJdbcTemplate.update(
                            "UPDATE dbo.TBL_MINHCHUNG SET path = ?, ten_file = ?, UpdatedTime = GETDATE(), UpdatedBy = ? WHERE ID = ? AND (is_locked IS NULL OR is_locked = 0)",
                            newStoragePath, truncate(newOrigName, 950), caller.getNumericUserId(), legacyId
                        );
                    } catch (Exception ignored) {}
                }
            }
        }

        writeAudit(assetUuid, "NEW_VERSION", caller, "Tải lên " + varType + " v" + nextVer + ": " + newOrigName);
        return getAssetDetail(caller, assetUuid);
    }

    // -------------------------------------------------------------------------
    // 6. UPDATE METADATA, VISIBILITY SCOPE & TAGS
    // -------------------------------------------------------------------------
    public JSONObject updateAsset(VaultCallerContext caller, String assetUuid, JSONObject body) {
        Map<String, Object> existing = findAssetRow(assetUuid);
        if (existing == null) throw new VaultAccessException(404, "Không tìm thấy minh chứng");

        String oldScope = str(existing.get("visibility_scope"));
        String ownerOrgId = str(existing.get("owner_org_id"));
        String createdBy = str(existing.get("created_by"));
        if (!EvidenceVaultAuthHelper.canModifyAsset(caller, createdBy, oldScope, ownerOrgId)) {
            throw new VaultAccessException(403, "Bạn không có quyền chỉnh sửa minh chứng này");
        }

        String newScope = body.has("visibility_scope")
                ? EvidenceVaultAuthHelper.normalizeScope(body.optString("visibility_scope", oldScope))
                : oldScope;
        if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(newScope) && !caller.isTtktOrAdmin() && !EvidenceVaultAuthHelper.SCOPE_TTKT.equals(oldScope)) {
            throw new VaultAccessException(403, "Chỉ cán bộ TTKT/Admin mới có quyền đặt mức bảo mật Nội bộ TTKT");
        }

        String titleVi = body.has("title_vi") ? body.optString("title_vi", str(existing.get("title_vi"))).trim() : str(existing.get("title_vi"));
        if (titleVi.isBlank()) throw new VaultAccessException(400, "Tiêu đề tiếng Việt không được để trống");

        String titleEn = body.has("title_en") ? emptyToNull(body.optString("title_en", "")) : nullableStrRaw(existing.get("title_en"));
        String desc = body.has("description") ? emptyToNull(body.optString("description", "")) : nullableStrRaw(existing.get("description"));
        String docNumber = body.has("doc_number") ? emptyToNull(body.optString("doc_number", "")) : nullableStrRaw(existing.get("doc_number"));
        String issueDate = body.has("issue_date") ? emptyToNull(body.optString("issue_date", "")) : nullableStrRaw(existing.get("issue_date"));
        String effectiveDate = body.has("effective_date") ? emptyToNull(body.optString("effective_date", "")) : nullableStrRaw(existing.get("effective_date"));
        String expireDate = body.has("expire_date") ? emptyToNull(body.optString("expire_date", "")) : nullableStrRaw(existing.get("expire_date"));
        String issuingBody = body.has("issuing_body") ? emptyToNull(body.optString("issuing_body", "")) : nullableStrRaw(existing.get("issuing_body"));
        String categoryCode = body.has("category_code") ? body.optString("category_code", str(existing.get("category_code"))).trim().toUpperCase(Locale.ROOT) : str(existing.get("category_code"));
        String status = body.has("status") ? body.optString("status", str(existing.get("status"))).trim().toUpperCase(Locale.ROOT) : str(existing.get("status"));
        String newOrgId = body.has("owner_org_id") ? emptyToNull(body.optString("owner_org_id", "")) : nullableStrRaw(existing.get("owner_org_id"));
        String newOrgName = body.has("owner_org_name") ? emptyToNull(body.optString("owner_org_name", "")) : nullableStrRaw(existing.get("owner_org_name"));
        String ocrContent = body.has("ocr_content") ? emptyToNull(body.optString("ocr_content", "")) : nullableStrRaw(existing.get("ocr_content"));

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_assets SET " +
            "  title_vi = ?, title_en = ?, description = ?, doc_number = ?, " +
            "  issue_date = TRY_CONVERT(DATE, ?), effective_date = TRY_CONVERT(DATE, ?), expire_date = TRY_CONVERT(DATE, ?), " +
            "  issuing_body = ?, category_code = ?, visibility_scope = ?, owner_org_id = ?, owner_org_name = ?, " +
            "  status = ?, ocr_content = ?, updated_by = ?, updated_at = SYSDATETIME() " +
            "WHERE asset_uuid = ?",
            titleVi, titleEn, desc, docNumber, issueDate, effectiveDate, expireDate,
            issuingBody, categoryCode, newScope, newOrgId, newOrgName, status, ocrContent, caller.getUserId(), assetUuid
        );

        if (body.has("tag_ids")) {
            List<Integer> tagIds = new ArrayList<>();
            JSONArray arr = body.optJSONArray("tag_ids");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    tagIds.add(arr.getInt(i));
                }
            }
            replaceTags(assetUuid, tagIds);
        }

        if (!oldScope.equals(newScope)) {
            writeAudit(assetUuid, "CHANGE_VISIBILITY", caller, "Đổi phạm vi bảo mật: " + oldScope + " → " + newScope);
        } else {
            writeAudit(assetUuid, "UPDATE_META", caller, "Cập nhật thông tin minh chứng");
        }

        return getAssetDetail(caller, assetUuid);
    }

    // -------------------------------------------------------------------------
    // 7. SAFE DELETE (Blocked while usage_count > 0)
    // -------------------------------------------------------------------------
    public void deleteAsset(VaultCallerContext caller, String assetUuid) {
        Map<String, Object> existing = findAssetRow(assetUuid);
        if (existing == null) throw new VaultAccessException(404, "Không tìm thấy minh chứng");

        if (!EvidenceVaultAuthHelper.canModifyAsset(caller, str(existing.get("created_by")), str(existing.get("visibility_scope")), str(existing.get("owner_org_id")))) {
            throw new VaultAccessException(403, "Bạn không có quyền xóa minh chứng này");
        }

        Integer activeLinks = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM dbo.evidence_cycle_links WHERE asset_uuid = ? AND is_deleted = 0",
            Integer.class, assetUuid
        );
        if (activeLinks != null && activeLinks > 0) {
            throw new VaultAccessException(409,
                "Không thể xóa vì minh chứng đang được sử dụng trong " + activeLinks + " đợt/tiêu chí kiểm định. Vui lòng gỡ liên kết trước khi xóa.");
        }

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_assets SET is_deleted = 1, updated_by = ?, updated_at = SYSDATETIME() WHERE asset_uuid = ?",
            caller.getUserId(), assetUuid
        );
        writeAudit(assetUuid, "DELETE", caller, "Xóa mềm minh chứng khỏi Kho dùng chung");
    }

    // -------------------------------------------------------------------------
    // 8. AUTO-SUGGEST DISPLAY CODE FOR A CYCLE CRITERION
    // -------------------------------------------------------------------------
    public JSONObject suggestNextCode(int kdId, String doituongKd, int frameId, String requestedPattern) {
        String fIndex = "";
        String fFIndex = "";
        try {
            List<Map<String, Object>> fRows = evidenceJdbcTemplate.queryForList(
                "SELECT F_INDEX, F_F_INDEX FROM dbo.TBL_FRAME WHERE ID = ?", frameId
            );
            if (!fRows.isEmpty()) {
                fIndex = str(fRows.get(0).get("F_INDEX"));
                fFIndex = str(fRows.get(0).get("F_F_INDEX"));
            }
        } catch (Exception ignored) {}

        String detectedPattern = requestedPattern;
        if (detectedPattern == null || detectedPattern.isBlank() || "AUTO".equalsIgnoreCase(detectedPattern)) {
            try {
                List<Map<String, Object>> kdRows = evidenceJdbcTemplate.queryForList(
                    "SELECT s.abbr, s.ten FROM dbo.TBL_Kiemdinh k INNER JOIN dbo.TBL_Standard s ON s.ID = k.standard_id WHERE k.ID = ?",
                    kdId
                );
                if (!kdRows.isEmpty()) {
                    detectedPattern = DynamicCodeGenerator.detectPattern(str(kdRows.get(0).get("abbr")), str(kdRows.get(0).get("ten")));
                } else {
                    detectedPattern = "MOET";
                }
            } catch (Exception e) {
                detectedPattern = "MOET";
            }
        }

        Set<String> existingCodes = new HashSet<>();
        try {
            List<String> mcCodes = evidenceJdbcTemplate.queryForList(
                "SELECT ma_mc FROM dbo.TBL_MINHCHUNG WHERE kd_id = ? AND (IsDeleted IS NULL OR IsDeleted = 0) AND ma_mc IS NOT NULL",
                String.class, kdId
            );
            existingCodes.addAll(mcCodes);
        } catch (Exception ignored) {}

        try {
            List<String> linkCodes = jdbcTemplate.queryForList(
                "SELECT display_code FROM dbo.evidence_cycle_links WHERE kd_id = ? AND is_deleted = 0 AND display_code IS NOT NULL",
                String.class, kdId
            );
            existingCodes.addAll(linkCodes);
        } catch (Exception ignored) {}

        String suggested = DynamicCodeGenerator.suggestNextCode(detectedPattern, fIndex, fFIndex, existingCodes);
        JSONObject out = new JSONObject();
        out.put("suggested_code", suggested);
        out.put("pattern", detectedPattern.toUpperCase(Locale.ROOT));
        out.put("f_index", fIndex);
        out.put("f_f_index", fFIndex);
        return out;
    }

    // -------------------------------------------------------------------------
    // 9. VERIFY DISPLAY CODE (Format + Unique Document via asset_uuid / SHA-256)
    // -------------------------------------------------------------------------
    public JSONObject verifyDisplayCode(
            VaultCallerContext caller,
            String assetUuid,
            int kdId,
            String doituongKd,
            int frameId,
            String rawDisplayCode,
            Long pinFileId) {

        JSONObject result = new JSONObject();
        String formatError = DynamicCodeGenerator.validateDisplayCode(rawDisplayCode);
        if (formatError != null) {
            result.put("valid", false);
            result.put("status", "INVALID_FORMAT");
            result.put("http_status", 400);
            result.put("message", formatError);
            return result;
        }

        Map<String, Object> asset = findAssetRow(assetUuid);
        if (asset == null) {
            throw new VaultAccessException(404, "Không tìm thấy minh chứng trong Kho dùng chung");
        }
        String visScope = str(asset.get("visibility_scope"));
        if (!EvidenceVaultAuthHelper.canViewAsset(caller, visScope, str(asset.get("owner_org_id")), str(asset.get("created_by")))) {
            throw new VaultAccessException(403, "Bạn không có quyền sử dụng minh chứng này");
        }

        String targetHash = resolveTargetFileHash(assetUuid, pinFileId != null ? pinFileId : toNullableLong(asset.get("current_file_id")));
        Set<Integer> linkedLegacyIds = new HashSet<>();
        boolean matchedSameDocElsewhere = false;

        // Check 1: Active links in IQA.dbo.evidence_cycle_links
        List<Map<String, Object>> linkRows = jdbcTemplate.queryForList(
            "SELECT cl.link_id, CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, cl.frame_id, cl.legacy_mc_id, " +
            "       cl.display_code, a.asset_code, a.title_vi, a.visibility_scope, a.owner_org_id, a.created_by, " +
            "       f.sha256_hash, f.storage_path " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "LEFT JOIN dbo.evidence_vault_files f WITH (NOLOCK) ON f.file_id = COALESCE(cl.pinned_file_id, a.current_file_id) " +
            "WHERE cl.kd_id = ? AND cl.doituong_kd = ? AND UPPER(cl.display_code) = UPPER(?) " +
            "  AND cl.is_deleted = 0 AND a.is_deleted = 0",
            kdId, doituongKd, rawDisplayCode
        );

        for (Map<String, Object> r : linkRows) {
            Integer legacyId = toNullableInt(r.get("legacy_mc_id"));
            if (legacyId != null) linkedLegacyIds.add(legacyId);

            if (toInt(r.get("frame_id")) == frameId) {
                result.put("valid", false);
                result.put("status", "DUPLICATE_IN_FRAME");
                result.put("http_status", 409);
                result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã được gán ở tiêu chí này.");
                return result;
            }

            String existingHash = str(r.get("sha256_hash"));
            if (existingHash.isBlank()) {
                File f = resolveVaultDiskFile(str(r.get("storage_path")));
                if (f != null && f.exists() && f.isFile()) {
                    existingHash = computeFileSha256(f);
                }
            }

            boolean sameAsset = assetUuid.equalsIgnoreCase(str(r.get("asset_uuid")));
            boolean sameHash = !targetHash.isBlank() && !existingHash.isBlank() && targetHash.equalsIgnoreCase(existingHash);
            if (!sameAsset && !sameHash) {
                boolean canSeeConflict = EvidenceVaultAuthHelper.canViewAsset(
                    caller,
                    str(r.get("visibility_scope")),
                    str(r.get("owner_org_id")),
                    str(r.get("created_by"))
                );
                String msg = canSeeConflict
                    ? "Mã minh chứng '" + rawDisplayCode + "' đã trỏ tới tài liệu khác (" + str(r.get("asset_code")) + " - " + str(r.get("title_vi")) + ", khác nội dung/SHA-256). Một mã minh chứng chỉ được trỏ tới một tài liệu duy nhất."
                    : "Mã minh chứng '" + rawDisplayCode + "' đã được sử dụng cho một tài liệu bảo mật khác trong đợt này. Vui lòng chọn mã khác.";
                result.put("valid", false);
                result.put("status", "CONFLICT_DIFFERENT_DOCUMENT");
                result.put("http_status", 409);
                result.put("message", msg);
                return result;
            }
            matchedSameDocElsewhere = true;
        }

        // Check 2: Legacy records in kiemdinh.dbo.TBL_MINHCHUNG (not already linked above)
        try {
            List<Map<String, Object>> legacyRows = evidenceJdbcTemplate.queryForList(
                "SELECT ID, f_id, ma_mc, ten_mc, path " +
                "FROM dbo.TBL_MINHCHUNG WITH (NOLOCK) " +
                "WHERE kd_id = ? AND doituong_kd = ? AND UPPER(LTRIM(RTRIM(ma_mc))) = UPPER(?) " +
                "  AND (IsDeleted IS NULL OR IsDeleted = 0)",
                kdId, doituongKd, rawDisplayCode
            );
            for (Map<String, Object> m : legacyRows) {
                if (linkedLegacyIds.contains(toInt(m.get("ID")))) {
                    continue;
                }
                if (toInt(m.get("f_id")) == frameId) {
                    result.put("valid", false);
                    result.put("status", "DUPLICATE_IN_FRAME");
                    result.put("http_status", 409);
                    result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã tồn tại ở tiêu chí này trong danh sách minh chứng MOET.");
                    return result;
                }
                File lf = resolveLegacyPhysicalFile(str(m.get("path")));
                String legacyHash = (lf != null && lf.exists() && lf.isFile()) ? computeFileSha256(lf) : "";
                if (!targetHash.isBlank() && !legacyHash.isBlank() && targetHash.equalsIgnoreCase(legacyHash)) {
                    matchedSameDocElsewhere = true;
                } else {
                    String reason = legacyHash.isBlank()
                        ? "không thể xác minh trùng mã băm SHA-256 với tệp gốc"
                        : "khác mã băm SHA-256";
                    result.put("valid", false);
                    result.put("status", "CONFLICT_DIFFERENT_DOCUMENT");
                    result.put("http_status", 409);
                    result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã được dùng cho minh chứng MOET khác ('" + str(m.get("ten_mc")) + "', " + reason + "). Một mã minh chứng chỉ được trỏ tới một tài liệu duy nhất.");
                    return result;
                }
            }
        } catch (Exception ignored) {}

        result.put("valid", true);
        result.put("http_status", 200);
        if (matchedSameDocElsewhere) {
            result.put("status", "SAME_DOCUMENT_REUSE");
            result.put("message", "Mã hợp lệ: cùng tài liệu (khớp SHA-256/tài liệu gốc) đã dùng ở tiêu chí khác — cho phép tham chiếu chéo.");
        } else {
            result.put("status", "AVAILABLE");
            result.put("message", "Mã hợp lệ và chưa được sử dụng trong đợt kiểm định này.");
        }
        return result;
    }

    // -------------------------------------------------------------------------
    // 10. LINK VAULT ASSET TO CYCLE + PROJECT THIN ROW INTO TBL_MINHCHUNG
    // -------------------------------------------------------------------------
    public JSONObject linkAssetToCycle(
            VaultCallerContext caller,
            String assetUuid,
            int kdId,
            String doituongKd,
            int frameId,
            String displayCode,
            String displayTitle,
            Long pinFileId,
            String notes) {

        JSONObject verify = verifyDisplayCode(caller, assetUuid, kdId, doituongKd, frameId, displayCode, pinFileId);
        if (!verify.optBoolean("valid", false)) {
            throw new VaultAccessException(verify.optInt("http_status", 400), verify.optString("message", "Mã minh chứng không hợp lệ"));
        }
        String code = displayCode;

        Map<String, Object> asset = findAssetRow(assetUuid);
        if (asset == null) throw new VaultAccessException(404, "Không tìm thấy minh chứng trong Kho dùng chung");
        String visScope = str(asset.get("visibility_scope"));

        // Resolve file (pinned or current)
        Long resolvedFileId = pinFileId != null ? pinFileId : toNullableLong(asset.get("current_file_id"));
        String storagePath = "";
        String origFilename = "";
        if (resolvedFileId != null) {
            List<Map<String, Object>> fRows = jdbcTemplate.queryForList(
                "SELECT file_id, storage_path, original_filename FROM dbo.evidence_vault_files WHERE file_id = ? AND asset_uuid = ? AND is_deleted = 0",
                resolvedFileId, assetUuid
            );
            if (!fRows.isEmpty()) {
                storagePath = str(fRows.get(0).get("storage_path"));
                origFilename = str(fRows.get(0).get("original_filename"));
            }
        }

        // Read frame metadata for compatibility columns tieu_chuan / tieu_chi
        String fIndex = "";
        String fFIndex = "";
        try {
            List<Map<String, Object>> fRows = evidenceJdbcTemplate.queryForList(
                "SELECT F_INDEX, F_F_INDEX FROM dbo.TBL_FRAME WHERE ID = ?", frameId
            );
            if (!fRows.isEmpty()) {
                fIndex = str(fRows.get(0).get("F_INDEX"));
                fFIndex = str(fRows.get(0).get("F_F_INDEX"));
            }
        } catch (Exception ignored) {}

        String tieuChuan = DynamicCodeGenerator.extractTieuChuan(code, fIndex);
        String tieuChi = DynamicCodeGenerator.extractTieuChi(code, fIndex, fFIndex);
        String title = (displayTitle != null && !displayTitle.isBlank()) ? displayTitle.trim() : str(asset.get("title_vi"));
        String docNumDate = buildSoNgayThang(str(asset.get("doc_number")), str(asset.get("issue_date")));
        String ocrContent = nullableStrRaw(asset.get("ocr_content"));

        // Project thin row into kiemdinh.dbo.TBL_MINHCHUNG (ZERO file copy on disk!)
        Integer legacyMcId = evidenceJdbcTemplate.queryForObject(
            "INSERT INTO dbo.TBL_MINHCHUNG " +
            "(tieu_chuan, tieu_chi, ma_mc, ten_mc, ten_file, path, so_ngay_thang, noi_ban_hanh, content, " +
            " kd_id, doituong_kd, f_id, status, is_locked, IsDeleted, CreatedBy, CreatedTime, UploadedBy, UploadedTime) " +
            "OUTPUT INSERTED.ID " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, 0, 0, ?, GETDATE(), ?, GETDATE())",
            Integer.class,
            truncate(tieuChuan, 50),
            truncate(tieuChi, 50),
            truncate(code, 50),
            truncate(title, 990),
            truncate(origFilename, 990),
            truncate(storagePath, 990),
            truncate(docNumDate, 490),
            truncate(str(asset.get("issuing_body")), 490),
            ocrContent,
            kdId,
            truncate(doituongKd, 250),
            frameId,
            caller.getNumericUserId(),
            caller.getNumericUserId()
        );

        // Insert authoritative link in IQA.dbo.evidence_cycle_links
        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.evidence_cycle_links " +
                "(asset_uuid, kd_id, doituong_kd, frame_id, display_code, display_title, pinned_file_id, legacy_mc_id, notes, linked_by, linked_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, assetUuid);
            ps.setInt(2, kdId);
            ps.setString(3, doituongKd);
            ps.setInt(4, frameId);
            ps.setString(5, code);
            ps.setString(6, emptyToNull(displayTitle));
            if (pinFileId != null) ps.setLong(7, pinFileId); else ps.setNull(7, java.sql.Types.BIGINT);
            if (legacyMcId != null) ps.setInt(8, legacyMcId); else ps.setNull(8, java.sql.Types.INTEGER);
            ps.setString(9, emptyToNull(notes));
            ps.setString(10, caller.getUserId());
            ps.setString(11, caller.getDisplayName());
            return ps;
        }, kh);
        long linkId = kh.getKey() != null ? kh.getKey().longValue() : 0L;

        if (mcExtend != null && legacyMcId != null && ocrContent != null && !ocrContent.isBlank()) {
            try {
                mcExtend.indexOcrDocument(legacyMcId, kdId, ocrContent);
            } catch (Exception ignored) {}
        }

        writeAudit(assetUuid, "LINK", caller,
            "Gán vào đợt kd_id=" + kdId + " (" + doituongKd + "), mã hiển thị=" + code + ", legacy_mc_id=" + legacyMcId);

        JSONObject out = new JSONObject();
        out.put("link_id", linkId);
        out.put("asset_uuid", assetUuid);
        out.put("legacy_mc_id", legacyMcId != null ? legacyMcId : JSONObject.NULL);
        out.put("display_code", code);
        out.put("display_title", title);
        out.put("visibility_scope", visScope);
        out.put("is_confidential_ttkt", EvidenceVaultAuthHelper.SCOPE_TTKT.equals(visScope));
        return out;
    }

    // -------------------------------------------------------------------------
    // 10. UNLINK & SYNC HOOKS (Unlink != Destroy Vault!)
    // -------------------------------------------------------------------------
    public void unlinkFromCycle(VaultCallerContext caller, long linkId) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT link_id, CAST(asset_uuid AS VARCHAR(36)) AS asset_uuid, legacy_mc_id, display_code, kd_id " +
            "FROM dbo.evidence_cycle_links WHERE link_id = ? AND is_deleted = 0",
            linkId
        );
        if (rows.isEmpty()) throw new VaultAccessException(404, "Không tìm thấy liên kết minh chứng");

        Map<String, Object> link = rows.get(0);
        String assetUuid = str(link.get("asset_uuid"));
        Integer legacyMcId = toNullableInt(link.get("legacy_mc_id"));

        jdbcTemplate.update("UPDATE dbo.evidence_cycle_links SET is_deleted = 1 WHERE link_id = ?", linkId);
        if (legacyMcId != null) {
            try {
                evidenceJdbcTemplate.update("UPDATE dbo.TBL_MINHCHUNG SET IsDeleted = 1 WHERE ID = ?", legacyMcId);
            } catch (Exception ignored) {}
        }
        writeAudit(assetUuid, "UNLINK", caller,
            "Gỡ liên kết mã " + str(link.get("display_code")) + " khỏi đợt kd_id=" + link.get("kd_id"));
    }

    public void markLinkDeletedByLegacyMcId(int legacyMcId) {
        try {
            jdbcTemplate.update(
                "UPDATE dbo.evidence_cycle_links SET is_deleted = 1 WHERE legacy_mc_id = ? AND is_deleted = 0",
                legacyMcId
            );
        } catch (Exception e) {
            System.err.println("[EvidenceVault] markLinkDeletedByLegacyMcId notice: " + e.getMessage());
        }
    }

    public void pinVersionForFrame(int frameId) {
        try {
            List<Integer> mcIds = collectFrameTreeMcIds(frameId);
            if (mcIds.isEmpty()) return;
            String inClause = String.join(",", Collections.nCopies(mcIds.size(), "?"));
            jdbcTemplate.update(
                "UPDATE cl SET cl.pinned_file_id = a.current_file_id " +
                "FROM dbo.evidence_cycle_links cl " +
                "INNER JOIN dbo.evidence_vault_assets a ON a.asset_uuid = cl.asset_uuid " +
                "WHERE cl.is_deleted = 0 AND cl.pinned_file_id IS NULL AND cl.legacy_mc_id IN (" + inClause + ")",
                mcIds.toArray()
            );
        } catch (Exception e) {
            System.err.println("[EvidenceVault] pinVersionForFrame notice: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 11. PROMOTE EXISTING LEGACY MOET PROOF INTO COMMON VAULT (SHA-256 Deduplicated)
    // -------------------------------------------------------------------------
    public JSONObject promoteLegacyProof(VaultCallerContext caller, int mcId, String visibilityScope, List<Integer> tagIds) throws Exception {
        JSONObject res = promoteLegacyProofWithResult(caller, mcId, visibilityScope, tagIds, "COPY", false);
        JSONObject detail = res.optJSONObject("detail");
        if (detail != null) {
            detail.put("deduplicated", res.optBoolean("deduplicated", false));
            return detail;
        }
        return res;
    }

    public JSONObject promoteLegacyProofWithResult(
            VaultCallerContext caller,
            int mcId,
            String visibilityScope,
            List<Integer> tagIds,
            String storageMode,
            boolean requireFileOnDisk) throws Exception {
        // Check if already promoted / linked
        List<Map<String, Object>> existingLink = jdbcTemplate.queryForList(
            "SELECT TOP 1 CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code, a.visibility_scope, a.owner_org_id, a.created_by " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "WHERE cl.legacy_mc_id = ? AND cl.is_deleted = 0 AND a.is_deleted = 0",
            mcId
        );
        if (!existingLink.isEmpty()) {
            Map<String, Object> el = existingLink.get(0);
            String existingUuid = str(el.get("asset_uuid"));
            JSONObject out = new JSONObject();
            out.put("asset_uuid", existingUuid);
            out.put("asset_code", str(el.get("asset_code")));
            out.put("deduplicated", true);
            out.put("already_linked", true);
            if (EvidenceVaultAuthHelper.canViewAsset(caller, str(el.get("visibility_scope")), str(el.get("owner_org_id")), str(el.get("created_by")))) {
                out.put("detail", getAssetDetail(caller, existingUuid));
                out.put("confidential_match", false);
            } else {
                out.put("confidential_match", true);
                out.put("visibility_scope", str(el.get("visibility_scope")));
            }
            return out;
        }

        List<Map<String, Object>> rows = evidenceJdbcTemplate.queryForList(
            "SELECT ID, ma_mc, ma_mc_chung, ten_mc, ten_file, path, so_ngay_thang, noi_ban_hanh, content, " +
            "       kd_id, doituong_kd, f_id, is_locked, org_id, UploadedTime, CreatedTime " +
            "FROM dbo.TBL_MINHCHUNG WHERE ID = ? AND (IsDeleted IS NULL OR IsDeleted = 0)",
            mcId
        );
        if (rows.isEmpty()) {
            throw new VaultAccessException(404, "Không tìm thấy minh chứng MOET ID=" + mcId);
        }
        Map<String, Object> mc = rows.get(0);

        String legacyPath = str(mc.get("path"));
        File srcFile = resolveLegacyPhysicalFile(legacyPath);
        if (requireFileOnDisk && (srcFile == null || !srcFile.exists() || !srcFile.isFile())) {
            throw new VaultAccessException(400, "Tệp vật lý không tồn tại trên máy chủ cho minh chứng ID=" + mcId + " (" + legacyPath + ")");
        }

        String sha256 = (srcFile != null && srcFile.exists() && srcFile.isFile()) ? computeFileSha256(srcFile) : "";
        int kdId = toInt(mc.get("kd_id"));
        String doituongKd = str(mc.get("doituong_kd"));
        int frameId = toInt(mc.get("f_id"));
        String displayCode = LegacyMetadataParser.resolveLegacyDisplayCode(
            str(mc.get("ma_mc")), str(mc.get("ma_mc_chung")), legacyPath, "LEGACY-" + mcId
        );
        String ocrContent = nullableStrRaw(mc.get("content"));

        // SHA-256 deduplication against existing Vault files
        if (!sha256.isBlank()) {
            List<Map<String, Object>> dupRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 CAST(a.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code, a.current_file_id, " +
                "       a.ocr_content, a.visibility_scope, a.owner_org_id, a.created_by " +
                "FROM dbo.evidence_vault_files f WITH (NOLOCK) " +
                "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = f.asset_uuid " +
                "WHERE f.sha256_hash = ? AND f.is_deleted = 0 AND a.is_deleted = 0 " +
                "ORDER BY a.created_at ASC",
                sha256
            );
            if (!dupRows.isEmpty()) {
                Map<String, Object> dup = dupRows.get(0);
                String dupUuid = str(dup.get("asset_uuid"));
                String dupCode = str(dup.get("asset_code"));
                Long dupCurrentFileId = toNullableLong(dup.get("current_file_id"));

                // Backfill OCR content if existing asset lacks it
                String existingOcr = str(dup.get("ocr_content"));
                if (existingOcr.isBlank() && ocrContent != null && !ocrContent.isBlank()) {
                    jdbcTemplate.update(
                        "UPDATE dbo.evidence_vault_assets SET ocr_content = ?, updated_at = SYSDATETIME() WHERE asset_uuid = ?",
                        ocrContent, dupUuid
                    );
                }

                Long pinId = (toInt(mc.get("is_locked")) == 1) ? dupCurrentFileId : null;
                jdbcTemplate.update(
                    "INSERT INTO dbo.evidence_cycle_links " +
                    "(asset_uuid, kd_id, doituong_kd, frame_id, display_code, pinned_file_id, legacy_mc_id, notes, linked_by, linked_by_name) " +
                    "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    dupUuid, kdId, doituongKd, frameId, displayCode, pinId, mcId,
                    "Tự động chống trùng SHA-256 từ minh chứng gốc MOET", caller.getUserId(), caller.getDisplayName()
                );

                appendTags(dupUuid, tagIds);
                writeAudit(dupUuid, "PROMOTE_LEGACY_DEDUP", caller,
                    "Liên kết minh chứng MOET ID=" + mcId + " (" + displayCode + ") vào tài sản hiện có " + dupCode + " (trùng SHA-256)");

                JSONObject out = new JSONObject();
                out.put("asset_uuid", dupUuid);
                out.put("asset_code", dupCode);
                out.put("deduplicated", true);
                out.put("already_linked", false);
                boolean canView = EvidenceVaultAuthHelper.canViewAsset(
                    caller, str(dup.get("visibility_scope")), str(dup.get("owner_org_id")), str(dup.get("created_by"))
                );
                if (canView) {
                    out.put("detail", getAssetDetail(caller, dupUuid));
                    out.put("confidential_match", false);
                } else {
                    out.put("confidential_match", true);
                    out.put("visibility_scope", str(dup.get("visibility_scope")));
                }
                return out;
            }
        }

        String rawScope = (visibilityScope != null && !visibilityScope.isBlank())
                ? EvidenceVaultAuthHelper.normalizeScope(visibilityScope)
                : LegacyMetadataParser.inferVisibilityScope(str(mc.get("noi_ban_hanh")), doituongKd, str(mc.get("ten_mc")), LegacyMetadataParser.POLICY_SMART_DEFAULT);
        if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(rawScope) && !caller.isTtktOrAdmin()) {
            throw new VaultAccessException(403, "Chỉ cán bộ TTKT/Admin mới có quyền đặt mức bảo mật Nội bộ TTKT");
        }

        String assetUuid = UUID.randomUUID().toString();
        String assetCode = generateNextAssetCode();
        String rawTitle = !str(mc.get("ten_mc")).isBlank() ? str(mc.get("ten_mc")) : displayCode;
        String titleVi = LegacyMetadataParser.normalizeNfc(rawTitle);
        String issuerRaw = LegacyMetadataParser.normalizeNfc(str(mc.get("noi_ban_hanh")));
        LegacyMetadataParser.ParsedDocMeta parsed = LegacyMetadataParser.parseSoNgayThang(str(mc.get("so_ngay_thang")));
        String docNumber = parsed.docNumber;
        String issueDate = parsed.issueDateIso;
        String descNote = (parsed.note != null && !parsed.note.isBlank()) ? "Thời gian/Ghi chú gốc: " + parsed.note : null;
        String categoryCode = LegacyMetadataParser.inferCategoryCode(titleVi, docNumber, legacyPath);

        LegacyMetadataParser.OrgMatch orgMatch = LegacyMetadataParser.matchOwnerOrg(issuerRaw, loadActiveOrgRecords());
        String ownerOrgId = orgMatch.matched ? orgMatch.orgId : caller.getOrgId();
        String ownerOrgName = orgMatch.matched ? orgMatch.orgName : (!issuerRaw.isBlank() ? issuerRaw : caller.getOrgName());

        jdbcTemplate.update(
            "INSERT INTO dbo.evidence_vault_assets " +
            "(asset_uuid, asset_code, title_vi, description, doc_number, issue_date, issuing_body, category_code, visibility_scope, " +
            " owner_org_id, owner_org_name, source_legacy_mc_id, ocr_content, status, created_by, created_by_name, updated_by) " +
            "VALUES (?, ?, ?, ?, ?, TRY_CONVERT(DATE, ?), ?, ?, ?, ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)",
            assetUuid, assetCode, truncate(titleVi, 500),
            emptyToNull(descNote),
            emptyToNull(truncate(docNumber, 150)),
            emptyToNull(issueDate),
            emptyToNull(truncate(issuerRaw, 255)),
            categoryCode, rawScope,
            emptyToNull(ownerOrgId), emptyToNull(truncate(ownerOrgName, 255)),
            mcId, ocrContent,
            caller.getUserId(), caller.getDisplayName(), caller.getUserId()
        );

        Long currentFileId = null;
        if (srcFile != null && srcFile.exists() && srcFile.isFile()) {
            String origName = !str(mc.get("ten_file")).isBlank() ? str(mc.get("ten_file")) : srcFile.getName();
            JSONObject stored = copyOrLinkFileIntoVault(
                assetUuid, srcFile, origName, 1, "ORIGINAL_VI", "NONE",
                "Chuyển từ minh chứng MOET " + displayCode, storageMode, sha256, caller
            );
            currentFileId = stored.getLong("file_id");
            jdbcTemplate.update("UPDATE dbo.evidence_vault_assets SET current_file_id = ? WHERE asset_uuid = ?", currentFileId, assetUuid);
        }

        replaceTags(assetUuid, tagIds);

        // Link back to original MOET record (do NOT alter TBL_MINHCHUNG file path!)
        Long pinId = (toInt(mc.get("is_locked")) == 1) ? currentFileId : null;
        jdbcTemplate.update(
            "INSERT INTO dbo.evidence_cycle_links " +
            "(asset_uuid, kd_id, doituong_kd, frame_id, display_code, pinned_file_id, legacy_mc_id, notes, linked_by, linked_by_name) " +
            "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
            assetUuid, kdId, doituongKd, frameId, displayCode, pinId, mcId,
            "Khởi tạo từ minh chứng gốc MOET", caller.getUserId(), caller.getDisplayName()
        );

        writeAudit(assetUuid, "PROMOTE_LEGACY", caller, "Đẩy minh chứng MOET ID=" + mcId + " (" + displayCode + ") vào Kho dùng chung");

        JSONObject out = new JSONObject();
        out.put("asset_uuid", assetUuid);
        out.put("asset_code", assetCode);
        out.put("deduplicated", false);
        out.put("already_linked", false);
        out.put("confidential_match", false);
        out.put("detail", getAssetDetail(caller, assetUuid));
        return out;
    }

    // -------------------------------------------------------------------------
    // 11B. LEGACY CYCLES, SEARCH & 1-CLICK PROMOTE-AND-LINK
    // -------------------------------------------------------------------------
    public JSONArray listLegacyCycles() {
        List<Map<String, Object>> rows = evidenceJdbcTemplate.queryForList(
            "SELECT m.kd_id, m.doituong_kd, k.FromYear, k.ToYear, s.abbr AS standard_abbr, s.ten AS standard_name, " +
            "       COUNT(*) AS total_rows, " +
            "       SUM(CASE WHEN m.path IS NOT NULL AND LTRIM(RTRIM(m.path)) <> '' THEN 1 ELSE 0 END) AS with_path_count, " +
            "       SUM(CASE WHEN m.content IS NOT NULL AND DATALENGTH(m.content) > 0 THEN 1 ELSE 0 END) AS with_ocr_count " +
            "FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " +
            "LEFT JOIN dbo.TBL_Kiemdinh k WITH (NOLOCK) ON k.ID = m.kd_id " +
            "LEFT JOIN dbo.TBL_Standard s WITH (NOLOCK) ON s.ID = k.standard_id " +
            "WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0) " +
            "GROUP BY m.kd_id, m.doituong_kd, k.FromYear, k.ToYear, s.abbr, s.ten " +
            "ORDER BY with_path_count DESC, k.ToYear DESC, m.kd_id DESC"
        );

        Map<String, Integer> linkedCounts = new HashMap<>();
        try {
            List<Map<String, Object>> linkAgg = jdbcTemplate.queryForList(
                "SELECT kd_id, doituong_kd, COUNT(DISTINCT legacy_mc_id) AS cnt " +
                "FROM dbo.evidence_cycle_links WITH (NOLOCK) " +
                "WHERE is_deleted = 0 AND legacy_mc_id IS NOT NULL " +
                "GROUP BY kd_id, doituong_kd"
            );
            for (Map<String, Object> lr : linkAgg) {
                linkedCounts.put(toInt(lr.get("kd_id")) + "|" + str(lr.get("doituong_kd")), toInt(lr.get("cnt")));
            }
        } catch (Exception ignored) {}

        JSONArray arr = new JSONArray();
        for (Map<String, Object> r : rows) {
            int kdId = toInt(r.get("kd_id"));
            String dt = str(r.get("doituong_kd"));
            JSONObject obj = new JSONObject();
            obj.put("kd_id", kdId);
            obj.put("doituong_kd", dt);
            obj.put("from_year", r.get("FromYear") != null ? toInt(r.get("FromYear")) : JSONObject.NULL);
            obj.put("to_year", r.get("ToYear") != null ? toInt(r.get("ToYear")) : JSONObject.NULL);
            obj.put("standard_abbr", str(r.get("standard_abbr")));
            obj.put("standard_name", str(r.get("standard_name")));
            obj.put("total_rows", toInt(r.get("total_rows")));
            obj.put("with_path_count", toInt(r.get("with_path_count")));
            obj.put("with_ocr_count", toInt(r.get("with_ocr_count")));
            obj.put("linked_to_vault_count", linkedCounts.getOrDefault(kdId + "|" + dt, 0));
            arr.put(obj);
        }
        return arr;
    }

    public JSONObject searchLegacyProofs(
            VaultCallerContext caller,
            String keyword,
            Integer kdId,
            boolean onlyUnlinked,
            int page,
            int pageSize) {
        int safePage = Math.max(page, 1);
        int safePageSize = Math.min(Math.max(pageSize, 1), 50);
        int offset = (safePage - 1) * safePageSize;

        StringBuilder where = new StringBuilder(
            " WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0) AND m.path IS NOT NULL AND LTRIM(RTRIM(m.path)) <> '' "
        );
        List<Object> params = new ArrayList<>();
        if (kdId != null && kdId > 0) {
            where.append(" AND m.kd_id = ? ");
            params.add(kdId);
        }
        if (keyword != null && !keyword.isBlank()) {
            String pat = "%" + keyword.trim() + "%";
            where.append(" AND (m.ma_mc LIKE ? OR m.ma_mc_chung LIKE ? OR m.ten_mc LIKE ? ")
                 .append("      OR m.so_ngay_thang LIKE ? OR m.noi_ban_hanh LIKE ? OR m.ten_file LIKE ? OR m.content LIKE ?) ");
            for (int i = 0; i < 7; i++) params.add(pat);
        }

        // Load linked legacy_mc_id map in-memory (avoids SQL Server 2100-parameter limit on NOT IN)
        Map<Integer, JSONObject> linkedMap = loadLinkedLegacyMcIdMap();

        String selectSql =
            "SELECT m.ID, m.kd_id, m.doituong_kd, m.f_id, m.ma_mc, m.ma_mc_chung, m.ten_mc, m.ten_file, m.path, " +
            "       m.so_ngay_thang, m.noi_ban_hanh, m.is_locked, " +
            "       CASE WHEN m.content IS NOT NULL AND DATALENGTH(m.content) > 0 THEN 1 ELSE 0 END AS has_ocr, " +
            "       CONVERT(VARCHAR(19), m.UploadedTime, 120) AS uploaded_time, " +
            "       k.FromYear, k.ToYear, s.abbr AS standard_abbr, f.NAME AS frame_name " +
            "FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " +
            "LEFT JOIN dbo.TBL_Kiemdinh k WITH (NOLOCK) ON k.ID = m.kd_id " +
            "LEFT JOIN dbo.TBL_Standard s WITH (NOLOCK) ON s.ID = k.standard_id " +
            "LEFT JOIN dbo.TBL_FRAME f WITH (NOLOCK) ON f.ID = m.f_id " +
            where;

        List<Map<String, Object>> pageRows = new ArrayList<>();
        int totalCount;
        boolean hasMore = false;

        if (!onlyUnlinked) {
            Integer cnt = evidenceJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " + where,
                Integer.class, params.toArray()
            );
            totalCount = cnt != null ? cnt : 0;
            List<Object> dataParams = new ArrayList<>(params);
            dataParams.add(offset);
            dataParams.add(safePageSize);
            pageRows = evidenceJdbcTemplate.queryForList(
                selectSql + " ORDER BY m.UploadedTime DESC, m.ID DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
                dataParams.toArray()
            );
            hasMore = offset + pageRows.size() < totalCount;
        } else {
            Integer rawTotalObj = evidenceJdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.TBL_MINHCHUNG m WITH (NOLOCK) " + where,
                Integer.class, params.toArray()
            );
            int rawTotal = rawTotalObj != null ? rawTotalObj : 0;
            totalCount = Math.max(0, rawTotal - (kdId == null || kdId <= 0 ? linkedMap.size() : 0));

            int batchSize = 200;
            int dbOffset = 0;
            int skippedUnlinked = 0;
            while (pageRows.size() < safePageSize + 1) {
                List<Object> batchParams = new ArrayList<>(params);
                batchParams.add(dbOffset);
                batchParams.add(batchSize);
                List<Map<String, Object>> batch = evidenceJdbcTemplate.queryForList(
                    selectSql + " ORDER BY m.UploadedTime DESC, m.ID DESC OFFSET ? ROWS FETCH NEXT ? ROWS ONLY",
                    batchParams.toArray()
                );
                if (batch.isEmpty()) break;
                for (Map<String, Object> r : batch) {
                    int mcId = toInt(r.get("ID"));
                    if (linkedMap.containsKey(mcId)) continue;
                    if (skippedUnlinked < offset) {
                        skippedUnlinked++;
                        continue;
                    }
                    pageRows.add(r);
                    if (pageRows.size() >= safePageSize + 1) break;
                }
                if (batch.size() < batchSize) break;
                dbOffset += batchSize;
                if (dbOffset > 20000) break; // safety guard
            }
            if (pageRows.size() > safePageSize) {
                hasMore = true;
                pageRows = pageRows.subList(0, safePageSize);
            }
            if (kdId != null && kdId > 0) {
                // Estimate more cleanly for filtered cycle when on first page and exhausted
                if (!hasMore && safePage == 1) {
                    totalCount = pageRows.size();
                } else {
                    totalCount = Math.max(totalCount, offset + pageRows.size() + (hasMore ? 1 : 0));
                }
            }
        }

        JSONArray items = new JSONArray();
        for (Map<String, Object> r : pageRows) {
            int mcId = toInt(r.get("ID"));
            String legacyPath = str(r.get("path"));
            String resolvedCode = LegacyMetadataParser.resolveLegacyDisplayCode(
                str(r.get("ma_mc")), str(r.get("ma_mc_chung")), legacyPath, "LEGACY-" + mcId
            );
            String title = LegacyMetadataParser.normalizeNfc(str(r.get("ten_mc")));
            String issuer = LegacyMetadataParser.normalizeNfc(str(r.get("noi_ban_hanh")));
            LegacyMetadataParser.ParsedDocMeta parsed = LegacyMetadataParser.parseSoNgayThang(str(r.get("so_ngay_thang")));
            String inferredCat = LegacyMetadataParser.inferCategoryCode(title, parsed.docNumber, legacyPath);
            String inferredScope = LegacyMetadataParser.inferVisibilityScope(issuer, str(r.get("doituong_kd")), title, LegacyMetadataParser.POLICY_SMART_DEFAULT);
            if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(inferredScope) && !caller.isTtktOrAdmin()) {
                inferredScope = EvidenceVaultAuthHelper.SCOPE_DEPT;
            }

            File diskFile = resolveLegacyPhysicalFile(legacyPath);
            boolean existsOnDisk = diskFile != null && diskFile.exists() && diskFile.isFile();
            long fileSize = existsOnDisk ? diskFile.length() : 0L;

            JSONObject linkInfo = linkedMap.get(mcId);
            JSONObject obj = new JSONObject();
            obj.put("id", mcId);
            obj.put("kd_id", toInt(r.get("kd_id")));
            obj.put("doituong_kd", str(r.get("doituong_kd")));
            obj.put("frame_id", toInt(r.get("f_id")));
            obj.put("frame_name", LegacyMetadataParser.normalizeNfc(str(r.get("frame_name"))));
            obj.put("standard_abbr", str(r.get("standard_abbr")));
            obj.put("from_year", r.get("FromYear") != null ? toInt(r.get("FromYear")) : JSONObject.NULL);
            obj.put("to_year", r.get("ToYear") != null ? toInt(r.get("ToYear")) : JSONObject.NULL);
            obj.put("ma_mc", str(r.get("ma_mc")));
            obj.put("ma_mc_chung", str(r.get("ma_mc_chung")));
            obj.put("resolved_code", resolvedCode);
            obj.put("ten_mc", title);
            obj.put("ten_file", str(r.get("ten_file")));
            obj.put("path", legacyPath);
            obj.put("so_ngay_thang", str(r.get("so_ngay_thang")));
            obj.put("noi_ban_hanh", issuer);
            obj.put("has_ocr", toInt(r.get("has_ocr")) == 1);
            obj.put("uploaded_time", str(r.get("uploaded_time")));
            obj.put("file_exists_on_disk", existsOnDisk);
            obj.put("file_size", fileSize);
            obj.put("parsed_doc_number", parsed.docNumber != null ? parsed.docNumber : "");
            obj.put("parsed_issue_date", parsed.issueDateIso != null ? parsed.issueDateIso : "");
            obj.put("inferred_category", inferredCat);
            obj.put("inferred_scope", inferredScope);
            obj.put("already_linked", linkInfo != null);
            if (linkInfo != null) {
                obj.put("linked_asset_uuid", linkInfo.optString("asset_uuid", ""));
                obj.put("linked_asset_code", linkInfo.optString("asset_code", ""));
            }
            items.put(obj);
        }

        JSONObject out = new JSONObject();
        out.put("items", items);
        out.put("total", totalCount);
        out.put("page", safePage);
        out.put("page_size", safePageSize);
        out.put("has_more", hasMore);
        return out;
    }

    public JSONObject verifyDisplayCodeForLegacy(
            VaultCallerContext caller,
            int mcId,
            int kdId,
            String doituongKd,
            int frameId,
            String rawDisplayCode) {
        JSONObject result = new JSONObject();
        String formatError = DynamicCodeGenerator.validateDisplayCode(rawDisplayCode);
        if (formatError != null) {
            result.put("valid", false);
            result.put("status", "INVALID_FORMAT");
            result.put("http_status", 400);
            result.put("message", formatError);
            return result;
        }

        // If already linked to a Vault asset, delegate to verifyDisplayCode
        List<Map<String, Object>> existingLink = jdbcTemplate.queryForList(
            "SELECT TOP 1 CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.visibility_scope, a.owner_org_id, a.created_by " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "WHERE cl.legacy_mc_id = ? AND cl.is_deleted = 0 AND a.is_deleted = 0",
            mcId
        );
        if (!existingLink.isEmpty()) {
            Map<String, Object> el = existingLink.get(0);
            if (EvidenceVaultAuthHelper.canViewAsset(caller, str(el.get("visibility_scope")), str(el.get("owner_org_id")), str(el.get("created_by")))) {
                return verifyDisplayCode(caller, str(el.get("asset_uuid")), kdId, doituongKd, frameId, rawDisplayCode, null);
            }
        }

        List<Map<String, Object>> mcRows = evidenceJdbcTemplate.queryForList(
            "SELECT ID, path FROM dbo.TBL_MINHCHUNG WITH (NOLOCK) WHERE ID = ? AND (IsDeleted IS NULL OR IsDeleted = 0)",
            mcId
        );
        if (mcRows.isEmpty()) {
            throw new VaultAccessException(404, "Không tìm thấy minh chứng cũ ID=" + mcId);
        }
        File srcFile = resolveLegacyPhysicalFile(str(mcRows.get(0).get("path")));
        String targetHash = (srcFile != null && srcFile.exists() && srcFile.isFile()) ? computeFileSha256(srcFile) : "";

        Set<Integer> linkedLegacyIds = new HashSet<>();
        boolean matchedSameDocElsewhere = false;

        List<Map<String, Object>> linkRows = jdbcTemplate.queryForList(
            "SELECT cl.link_id, CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, cl.frame_id, cl.legacy_mc_id, " +
            "       cl.display_code, a.asset_code, a.title_vi, a.visibility_scope, a.owner_org_id, a.created_by, " +
            "       f.sha256_hash, f.storage_path " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "LEFT JOIN dbo.evidence_vault_files f WITH (NOLOCK) ON f.file_id = COALESCE(cl.pinned_file_id, a.current_file_id) " +
            "WHERE cl.kd_id = ? AND cl.doituong_kd = ? AND UPPER(cl.display_code) = UPPER(?) " +
            "  AND cl.is_deleted = 0 AND a.is_deleted = 0",
            kdId, doituongKd, rawDisplayCode
        );
        for (Map<String, Object> r : linkRows) {
            Integer legacyId = toNullableInt(r.get("legacy_mc_id"));
            if (legacyId != null) linkedLegacyIds.add(legacyId);
            if (toInt(r.get("frame_id")) == frameId) {
                result.put("valid", false);
                result.put("status", "DUPLICATE_IN_FRAME");
                result.put("http_status", 409);
                result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã được gán ở tiêu chí này.");
                return result;
            }
            String existingHash = str(r.get("sha256_hash"));
            if (existingHash.isBlank()) {
                File f = resolveVaultDiskFile(str(r.get("storage_path")));
                if (f != null && f.exists() && f.isFile()) existingHash = computeFileSha256(f);
            }
            boolean sameHash = !targetHash.isBlank() && !existingHash.isBlank() && targetHash.equalsIgnoreCase(existingHash);
            if (!sameHash) {
                boolean canSee = EvidenceVaultAuthHelper.canViewAsset(
                    caller, str(r.get("visibility_scope")), str(r.get("owner_org_id")), str(r.get("created_by"))
                );
                String msg = canSee
                    ? "Mã minh chứng '" + rawDisplayCode + "' đã trỏ tới tài liệu khác (" + str(r.get("asset_code")) + " - " + str(r.get("title_vi")) + ", khác nội dung/SHA-256)."
                    : "Mã minh chứng '" + rawDisplayCode + "' đã được sử dụng cho một tài liệu bảo mật khác trong đợt này.";
                result.put("valid", false);
                result.put("status", "CONFLICT_DIFFERENT_DOCUMENT");
                result.put("http_status", 409);
                result.put("message", msg);
                return result;
            }
            matchedSameDocElsewhere = true;
        }

        try {
            List<Map<String, Object>> legacyRows = evidenceJdbcTemplate.queryForList(
                "SELECT ID, f_id, ma_mc, ten_mc, path " +
                "FROM dbo.TBL_MINHCHUNG WITH (NOLOCK) " +
                "WHERE kd_id = ? AND doituong_kd = ? AND UPPER(LTRIM(RTRIM(ma_mc))) = UPPER(?) " +
                "  AND (IsDeleted IS NULL OR IsDeleted = 0)",
                kdId, doituongKd, rawDisplayCode
            );
            for (Map<String, Object> m : legacyRows) {
                if (linkedLegacyIds.contains(toInt(m.get("ID")))) continue;
                if (toInt(m.get("f_id")) == frameId) {
                    result.put("valid", false);
                    result.put("status", "DUPLICATE_IN_FRAME");
                    result.put("http_status", 409);
                    result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã tồn tại ở tiêu chí này trong danh sách minh chứng MOET.");
                    return result;
                }
                File lf = resolveLegacyPhysicalFile(str(m.get("path")));
                String legacyHash = (lf != null && lf.exists() && lf.isFile()) ? computeFileSha256(lf) : "";
                if (!targetHash.isBlank() && !legacyHash.isBlank() && targetHash.equalsIgnoreCase(legacyHash)) {
                    matchedSameDocElsewhere = true;
                } else {
                    result.put("valid", false);
                    result.put("status", "CONFLICT_DIFFERENT_DOCUMENT");
                    result.put("http_status", 409);
                    result.put("message", "Mã minh chứng '" + rawDisplayCode + "' đã được dùng cho minh chứng MOET khác ('" + str(m.get("ten_mc")) + "').");
                    return result;
                }
            }
        } catch (Exception ignored) {}

        result.put("valid", true);
        result.put("http_status", 200);
        if (matchedSameDocElsewhere) {
            result.put("status", "SAME_DOCUMENT_REUSE");
            result.put("message", "Mã hợp lệ: cùng tài liệu (khớp SHA-256) đã dùng ở tiêu chí khác — cho phép tham chiếu chéo.");
        } else {
            result.put("status", "AVAILABLE");
            result.put("message", "Mã hợp lệ và chưa được sử dụng trong đợt kiểm định này.");
        }
        return result;
    }

    public JSONObject promoteAndLinkLegacyProof(
            VaultCallerContext caller,
            int mcId,
            int targetKdId,
            String targetDoituongKd,
            int targetFrameId,
            String displayCode,
            String displayTitle,
            String notes,
            String visibilityScope) throws Exception {
        String formatError = DynamicCodeGenerator.validateDisplayCode(displayCode);
        if (formatError != null) {
            throw new VaultAccessException(400, formatError);
        }

        // Attach LEGACY_IMPORT tag if present
        List<Integer> tagIds = new ArrayList<>();
        try {
            List<Integer> ids = jdbcTemplate.queryForList(
                "SELECT tag_id FROM dbo.document_tags WITH (NOLOCK) WHERE tag_code IN ('LEGACY_IMPORT')",
                Integer.class
            );
            tagIds.addAll(ids);
        } catch (Exception ignored) {}

        JSONObject promoteRes = promoteLegacyProofWithResult(caller, mcId, visibilityScope, tagIds, "COPY", true);
        String assetUuid = promoteRes.getString("asset_uuid");
        String assetCode = promoteRes.optString("asset_code", "");
        boolean deduplicated = promoteRes.optBoolean("deduplicated", false);

        JSONObject link = linkAssetToCycle(caller, assetUuid, targetKdId, targetDoituongKd, targetFrameId, displayCode, displayTitle, null, notes);

        JSONObject out = new JSONObject();
        out.put("asset_uuid", assetUuid);
        out.put("asset_code", assetCode);
        out.put("deduplicated", deduplicated);
        out.put("link", link);
        return out;
    }

    Map<Integer, JSONObject> loadLinkedLegacyMcIdMap() {
        Map<Integer, JSONObject> map = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT cl.legacy_mc_id, CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, a.asset_code " +
                "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
                "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
                "WHERE cl.is_deleted = 0 AND a.is_deleted = 0 AND cl.legacy_mc_id IS NOT NULL"
            );
            for (Map<String, Object> r : rows) {
                Integer legacyId = toNullableInt(r.get("legacy_mc_id"));
                if (legacyId != null) {
                    JSONObject o = new JSONObject();
                    o.put("asset_uuid", str(r.get("asset_uuid")));
                    o.put("asset_code", str(r.get("asset_code")));
                    map.put(legacyId, o);
                }
            }
        } catch (Exception ignored) {}
        return map;
    }

    List<LegacyMetadataParser.OrgRecord> loadActiveOrgRecords() {
        List<LegacyMetadataParser.OrgRecord> out = new ArrayList<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT id, ten, maDonVi, tenVietTat FROM dbo.orgs WITH (NOLOCK) WHERE isDeleted IS NULL OR isDeleted = 0"
            );
            for (Map<String, Object> r : rows) {
                out.add(new LegacyMetadataParser.OrgRecord(
                    str(r.get("id")),
                    str(r.get("ten")),
                    str(r.get("maDonVi")),
                    str(r.get("tenVietTat"))
                ));
            }
        } catch (Exception ignored) {}
        return out;
    }

    // -------------------------------------------------------------------------
    // 12. IMPORT FROM DocumentManagement (V17 dbo.documents)
    // -------------------------------------------------------------------------
    public JSONObject importFromDocument(VaultCallerContext caller, int documentId, String visibilityOverride) throws Exception {
        // Check if already imported
        List<Map<String, Object>> existing = jdbcTemplate.queryForList(
            "SELECT TOP 1 CAST(asset_uuid AS VARCHAR(36)) AS asset_uuid FROM dbo.evidence_vault_assets WHERE source_document_id = ? AND is_deleted = 0",
            documentId
        );
        if (!existing.isEmpty()) {
            return getAssetDetail(caller, str(existing.get(0).get("asset_uuid")));
        }

        List<Map<String, Object>> docRows = jdbcTemplate.queryForList(
            "SELECT d.document_id, d.doc_code, d.title, d.summary, d.issuing_body, " +
            "       CONVERT(VARCHAR(10), d.issue_date, 120) AS issue_date, " +
            "       CONVERT(VARCHAR(10), d.effective_date, 120) AS effective_date, " +
            "       CONVERT(VARCHAR(10), d.expire_date, 120) AS expire_date, " +
            "       d.visibility_scope, v.file_name, v.file_path, v.file_size, v.file_ext, v.mime_type " +
            "FROM dbo.documents d WITH (NOLOCK) " +
            "LEFT JOIN dbo.document_versions v WITH (NOLOCK) ON v.document_id = d.document_id AND v.is_current = 1 " +
            "WHERE d.document_id = ? AND d.is_deleted = 0",
            documentId
        );
        if (docRows.isEmpty()) throw new VaultAccessException(404, "Không tìm thấy văn bản ID=" + documentId);

        Map<String, Object> d = docRows.get(0);
        String scope = (visibilityOverride != null && !visibilityOverride.isBlank())
                ? EvidenceVaultAuthHelper.normalizeScope(visibilityOverride)
                : EvidenceVaultAuthHelper.normalizeScope(str(d.get("visibility_scope")));
        if (EvidenceVaultAuthHelper.SCOPE_TTKT.equals(scope) && !caller.isTtktOrAdmin()) {
            scope = EvidenceVaultAuthHelper.SCOPE_PUBLIC;
        }

        String assetUuid = UUID.randomUUID().toString();
        String assetCode = generateNextAssetCode();
        jdbcTemplate.update(
            "INSERT INTO dbo.evidence_vault_assets " +
            "(asset_uuid, asset_code, title_vi, description, doc_number, issue_date, effective_date, expire_date, " +
            " issuing_body, category_code, visibility_scope, owner_org_id, owner_org_name, source_document_id, " +
            " status, created_by, created_by_name, updated_by) " +
            "VALUES (?, ?, ?, ?, ?, TRY_CONVERT(DATE, ?), TRY_CONVERT(DATE, ?), TRY_CONVERT(DATE, ?), ?, 'QUY_DINH', ?, ?, ?, ?, 'ACTIVE', ?, ?, ?)",
            assetUuid, assetCode, truncate(str(d.get("title")), 500), nullableStrRaw(d.get("summary")),
            emptyToNull(str(d.get("doc_code"))), emptyToNull(str(d.get("issue_date"))),
            emptyToNull(str(d.get("effective_date"))), emptyToNull(str(d.get("expire_date"))),
            emptyToNull(str(d.get("issuing_body"))), scope,
            emptyToNull(caller.getOrgId()), emptyToNull(caller.getOrgName()), documentId,
            caller.getUserId(), caller.getDisplayName(), caller.getUserId()
        );

        // Copy tags from dbo.document_tag_map
        List<Integer> docTagIds = jdbcTemplate.queryForList(
            "SELECT tag_id FROM dbo.document_tag_map WHERE document_id = ?", Integer.class, documentId
        );
        replaceTags(assetUuid, docTagIds);

        // If physical file exists on disk, copy it into vault
        String docFilePath = str(d.get("file_path"));
        if (!docFilePath.isBlank()) {
            File src = resolveLegacyPhysicalFile(docFilePath);
            if (src != null && src.exists() && src.isFile()) {
                JSONObject stored = copyFileIntoVault(assetUuid, src, str(d.get("file_name")), 1, "ORIGINAL_VI", "NONE", "Nhập từ Quản lý Văn bản " + str(d.get("doc_code")), caller);
                jdbcTemplate.update("UPDATE dbo.evidence_vault_assets SET current_file_id = ? WHERE asset_uuid = ?", stored.getLong("file_id"), assetUuid);
            }
        }

        writeAudit(assetUuid, "IMPORT_DOCUMENT", caller, "Nhập từ Quản lý Văn bản ĐBCL ID=" + documentId + " (" + str(d.get("doc_code")) + ")");
        return getAssetDetail(caller, assetUuid);
    }

    // -------------------------------------------------------------------------
    // 13. CYCLE LINKS MAP (For McReport badges without altering legacy SQL)
    // -------------------------------------------------------------------------
    public JSONObject getLinksByCycle(int kdId, String doituongKd) {
        StringBuilder sql = new StringBuilder(
            "SELECT cl.link_id, cl.legacy_mc_id, CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, cl.display_code, " +
            "       a.asset_code, a.visibility_scope, a.title_en, cl.pinned_file_id, " +
            "       (SELECT COUNT(*) FROM dbo.evidence_cycle_links c2 WITH (NOLOCK) WHERE c2.asset_uuid = cl.asset_uuid AND c2.is_deleted = 0) AS usage_count " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "WHERE cl.kd_id = ? AND cl.is_deleted = 0 AND a.is_deleted = 0 AND cl.legacy_mc_id IS NOT NULL "
        );
        List<Object> params = new ArrayList<>();
        params.add(kdId);
        if (doituongKd != null && !doituongKd.isBlank()) {
            sql.append(" AND cl.doituong_kd = ? ");
            params.add(doituongKd.trim());
        }
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
        JSONObject map = new JSONObject();
        for (Map<String, Object> r : rows) {
            JSONObject entry = new JSONObject();
            entry.put("link_id", ((Number) r.get("link_id")).longValue());
            entry.put("asset_uuid", str(r.get("asset_uuid")));
            entry.put("asset_code", str(r.get("asset_code")));
            entry.put("display_code", str(r.get("display_code")));
            entry.put("visibility_scope", str(r.get("visibility_scope")));
            entry.put("title_en", str(r.get("title_en")));
            entry.put("pinned_file_id", r.get("pinned_file_id") != null ? r.get("pinned_file_id") : JSONObject.NULL);
            entry.put("usage_count", toInt(r.get("usage_count")));
            map.put(String.valueOf(r.get("legacy_mc_id")), entry);
        }
        return map;
    }

    // -------------------------------------------------------------------------
    // 14. FILE STREAM RESOLUTION (Used by Vault View & /mc/view/{id} bridge)
    // -------------------------------------------------------------------------
    public ResolvedVaultFile resolveVaultFileForLegacyMcId(int legacyMcId, VaultCallerContext caller) {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT TOP 1 CAST(cl.asset_uuid AS VARCHAR(36)) AS asset_uuid, cl.display_code, cl.pinned_file_id, " +
            "       a.visibility_scope, a.owner_org_id, a.created_by, a.title_vi, a.current_file_id " +
            "FROM dbo.evidence_cycle_links cl WITH (NOLOCK) " +
            "INNER JOIN dbo.evidence_vault_assets a WITH (NOLOCK) ON a.asset_uuid = cl.asset_uuid " +
            "WHERE cl.legacy_mc_id = ? AND cl.is_deleted = 0 AND a.is_deleted = 0",
            legacyMcId
        );
        if (rows.isEmpty()) {
            return ResolvedVaultFile.notLinked();
        }
        Map<String, Object> r = rows.get(0);
        String scope = str(r.get("visibility_scope"));
        String ownerOrgId = str(r.get("owner_org_id"));
        String createdBy = str(r.get("created_by"));
        String assetUuid = str(r.get("asset_uuid"));

        // Public assets are readable without restriction; DEPT_ONLY and INTERNAL_TTKT require authorized caller
        if (!EvidenceVaultAuthHelper.SCOPE_PUBLIC.equals(EvidenceVaultAuthHelper.normalizeScope(scope))) {
            if (caller == null || !EvidenceVaultAuthHelper.canViewAsset(caller, scope, ownerOrgId, createdBy)) {
                return new ResolvedVaultFile("FORBIDDEN", null, null, null, assetUuid, scope);
            }
        }

        Long fileId = r.get("pinned_file_id") != null
                ? ((Number) r.get("pinned_file_id")).longValue()
                : toNullableLong(r.get("current_file_id"));
        if (fileId == null) {
            return new ResolvedVaultFile("NOT_FOUND", null, null, null, assetUuid, scope);
        }

        List<Map<String, Object>> fRows = jdbcTemplate.queryForList(
            "SELECT storage_path, original_filename, file_ext, mime_type FROM dbo.evidence_vault_files WHERE file_id = ? AND is_deleted = 0",
            fileId
        );
        if (fRows.isEmpty()) {
            return new ResolvedVaultFile("NOT_FOUND", null, null, null, assetUuid, scope);
        }
        Map<String, Object> f = fRows.get(0);
        File diskFile = resolveVaultDiskFile(str(f.get("storage_path")));
        if (diskFile == null || !diskFile.exists() || !diskFile.isFile()) {
            return new ResolvedVaultFile("NOT_FOUND", null, null, null, assetUuid, scope);
        }
        String ext = str(f.get("file_ext"));
        String displayName = sanitizeFilename("[" + str(r.get("display_code")) + "] " + str(r.get("title_vi"))) + (ext.isBlank() ? "" : (ext.startsWith(".") ? ext : "." + ext));
        return new ResolvedVaultFile("FOUND", diskFile, displayName, detectMimeType(diskFile, str(f.get("mime_type"))), assetUuid, scope);
    }

    public ResolvedVaultFile resolveVaultFileForDownload(String assetUuid, Long requestedFileId, VaultCallerContext caller) {
        Map<String, Object> asset = findAssetRow(assetUuid);
        if (asset == null) {
            throw new VaultAccessException(404, "Không tìm thấy minh chứng");
        }
        String scope = str(asset.get("visibility_scope"));
        if (!EvidenceVaultAuthHelper.canViewAsset(caller, scope, str(asset.get("owner_org_id")), str(asset.get("created_by")))) {
            throw new VaultAccessException(403, "Bạn không có quyền xem hoặc tải minh chứng này");
        }

        Long targetFileId = requestedFileId != null ? requestedFileId : toNullableLong(asset.get("current_file_id"));
        if (targetFileId == null) {
            throw new VaultAccessException(404, "Minh chứng chưa có tệp đính kèm");
        }

        List<Map<String, Object>> fRows = jdbcTemplate.queryForList(
            "SELECT storage_path, original_filename, mime_type FROM dbo.evidence_vault_files " +
            "WHERE file_id = ? AND asset_uuid = ? AND is_deleted = 0",
            targetFileId, assetUuid
        );
        if (fRows.isEmpty()) throw new VaultAccessException(404, "Không tìm thấy phiên bản tệp");

        Map<String, Object> f = fRows.get(0);
        File diskFile = resolveVaultDiskFile(str(f.get("storage_path")));
        if (diskFile == null || !diskFile.exists() || !diskFile.isFile()) {
            throw new VaultAccessException(404, "Tệp vật lý không tồn tại trên máy chủ lưu trữ");
        }

        writeAudit(assetUuid, "VIEW", caller, "Xem/tải tệp file_id=" + targetFileId);
        return new ResolvedVaultFile("FOUND", diskFile, str(f.get("original_filename")), detectMimeType(diskFile, str(f.get("mime_type"))), assetUuid, scope);
    }

    // -------------------------------------------------------------------------
    // INTERNAL HELPERS
    // -------------------------------------------------------------------------
    private JSONObject storeAndInsertVaultFile(
            String assetUuid, MultipartFile multipartFile, int versionNo,
            String variantType, String translationStatus, String changeNote, VaultCallerContext caller) throws Exception {

        String originalName = multipartFile.getOriginalFilename() != null ? multipartFile.getOriginalFilename() : "evidence.bin";
        String ext = extractExtension(originalName);
        String mimeType = multipartFile.getContentType() != null ? multipartFile.getContentType() : "application/octet-stream";

        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.evidence_vault_files " +
                "(asset_uuid, version_no, variant_type, translation_status, original_filename, storage_path, file_size, file_ext, mime_type, change_note, is_current, uploaded_by, uploaded_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, assetUuid);
            ps.setInt(2, versionNo);
            ps.setString(3, variantType);
            ps.setString(4, translationStatus);
            ps.setString(5, truncate(originalName, 290));
            ps.setString(6, "PENDING");
            ps.setLong(7, multipartFile.getSize());
            ps.setString(8, ext);
            ps.setString(9, truncate(mimeType, 140));
            ps.setString(10, emptyToNull(changeNote));
            ps.setString(11, caller.getUserId());
            ps.setString(12, caller.getDisplayName());
            return ps;
        }, kh);
        long fileId = kh.getKey().longValue();

        LocalDate today = LocalDate.now();
        String relSub = String.format("vault/%04d/%02d/%s/%d%s", today.getYear(), today.getMonthValue(), assetUuid, fileId, ext);
        String storagePath = Config.homePath + "/" + relSub;
        File destFile = new File(Config.homeDir + "/" + relSub);
        if (!destFile.getParentFile().exists()) {
            destFile.getParentFile().mkdirs();
        }

        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        long bytesWritten = 0;
        try (InputStream is = multipartFile.getInputStream();
             DigestInputStream dis = new DigestInputStream(is, sha);
             FileOutputStream fos = new FileOutputStream(destFile)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = dis.read(buf)) > 0) {
                fos.write(buf, 0, n);
                bytesWritten += n;
            }
        }
        String hashHex = bytesToHex(sha.digest());

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_files SET storage_path = ?, file_size = ?, sha256_hash = ? WHERE file_id = ?",
            storagePath, bytesWritten, hashHex, fileId
        );

        JSONObject result = new JSONObject();
        result.put("file_id", fileId);
        result.put("storage_path", storagePath);
        result.put("original_filename", originalName);
        result.put("sha256_hash", hashHex);
        return result;
    }

    JSONObject copyOrLinkFileIntoVault(
            String assetUuid, File srcFile, String originalName, int versionNo,
            String variantType, String translationStatus, String changeNote,
            String storageMode, String precomputedSha256, VaultCallerContext caller) throws Exception {

        String ext = extractExtension(originalName != null && !originalName.isBlank() ? originalName : srcFile.getName());
        String mimeType = detectMimeType(srcFile, null);

        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.evidence_vault_files " +
                "(asset_uuid, version_no, variant_type, translation_status, original_filename, storage_path, file_size, file_ext, mime_type, change_note, is_current, uploaded_by, uploaded_by_name) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 1, ?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, assetUuid);
            ps.setInt(2, versionNo);
            ps.setString(3, variantType);
            ps.setString(4, translationStatus);
            ps.setString(5, truncate(originalName, 290));
            ps.setString(6, "PENDING");
            ps.setLong(7, srcFile.length());
            ps.setString(8, ext);
            ps.setString(9, truncate(mimeType, 140));
            ps.setString(10, emptyToNull(changeNote));
            ps.setString(11, caller.getUserId());
            ps.setString(12, caller.getDisplayName());
            return ps;
        }, kh);
        long fileId = kh.getKey().longValue();

        LocalDate today = LocalDate.now();
        String relSub = String.format("vault/%04d/%02d/%s/%d%s", today.getYear(), today.getMonthValue(), assetUuid, fileId, ext);
        String storagePath = Config.homePath + "/" + relSub;
        File destFile = new File(Config.homeDir + "/" + relSub);
        if (!destFile.getParentFile().exists()) destFile.getParentFile().mkdirs();

        String actualMode = "COPY";
        if ("HARDLINK".equalsIgnoreCase(storageMode)) {
            try {
                if (destFile.exists()) destFile.delete();
                Files.createLink(destFile.toPath(), srcFile.toPath());
                actualMode = "HARDLINK";
            } catch (Exception e) {
                Files.copy(srcFile.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
                actualMode = "COPY";
            }
        } else {
            Files.copy(srcFile.toPath(), destFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }

        String hashHex = (precomputedSha256 != null && !precomputedSha256.isBlank())
                ? precomputedSha256.trim().toLowerCase(Locale.ROOT)
                : computeFileSha256(destFile);

        jdbcTemplate.update(
            "UPDATE dbo.evidence_vault_files SET storage_path = ?, sha256_hash = ? WHERE file_id = ?",
            storagePath, hashHex, fileId
        );

        JSONObject out = new JSONObject();
        out.put("file_id", fileId);
        out.put("storage_path", storagePath);
        out.put("sha256_hash", hashHex);
        out.put("storage_mode", actualMode);
        return out;
    }

    private JSONObject copyFileIntoVault(
            String assetUuid, File srcFile, String originalName, int versionNo,
            String variantType, String translationStatus, String changeNote, VaultCallerContext caller) throws Exception {
        return copyOrLinkFileIntoVault(assetUuid, srcFile, originalName, versionNo, variantType, translationStatus, changeNote, "COPY", null, caller);
    }

    private Map<String, Object> findAssetRow(String assetUuid) {
        if (assetUuid == null || assetUuid.isBlank()) return null;
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT CAST(asset_uuid AS VARCHAR(36)) AS asset_uuid, asset_code, title_vi, title_en, description, doc_number, " +
                "       CONVERT(VARCHAR(10), issue_date, 120) AS issue_date, " +
                "       CONVERT(VARCHAR(10), effective_date, 120) AS effective_date, " +
                "       CONVERT(VARCHAR(10), expire_date, 120) AS expire_date, " +
                "       issuing_body, category_code, visibility_scope, owner_org_id, owner_org_name, " +
                "       source_document_id, source_legacy_mc_id, current_file_id, ocr_content, status, " +
                "       created_by, created_by_name, CONVERT(VARCHAR(19), created_at, 120) AS created_at, " +
                "       CONVERT(VARCHAR(19), updated_at, 120) AS updated_at " +
                "FROM dbo.evidence_vault_assets WITH (NOLOCK) WHERE asset_uuid = ? AND is_deleted = 0",
                assetUuid.trim()
            );
            return rows.isEmpty() ? null : rows.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    private Map<String, JSONArray> loadTagsForAssets(List<String> uuids) {
        Map<String, JSONArray> out = new HashMap<>();
        if (uuids == null || uuids.isEmpty()) return out;
        String placeholders = String.join(",", Collections.nCopies(uuids.size(), "?"));
        String sql =
            "SELECT CAST(tm.asset_uuid AS VARCHAR(36)) AS asset_uuid, t.tag_id, t.tag_code, t.tag_name, t.tag_group, t.color " +
            "FROM dbo.evidence_vault_tag_map tm WITH (NOLOCK) " +
            "INNER JOIN dbo.document_tags t WITH (NOLOCK) ON t.tag_id = tm.tag_id " +
            "WHERE tm.asset_uuid IN (" + placeholders + ") ORDER BY t.tag_name ASC";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, uuids.toArray());
        for (Map<String, Object> r : rows) {
            String u = str(r.get("asset_uuid"));
            JSONObject t = new JSONObject();
            t.put("tag_id", toInt(r.get("tag_id")));
            t.put("tag_code", str(r.get("tag_code")));
            t.put("tag_name", str(r.get("tag_name")));
            t.put("tag_group", str(r.get("tag_group")));
            t.put("color", str(r.get("color")).isBlank() ? "#3b82f6" : str(r.get("color")));
            out.computeIfAbsent(u, k -> new JSONArray()).put(t);
        }
        return out;
    }

    void replaceTags(String assetUuid, List<Integer> tagIds) {
        jdbcTemplate.update("DELETE FROM dbo.evidence_vault_tag_map WHERE asset_uuid = ?", assetUuid);
        appendTags(assetUuid, tagIds);
    }

    void appendTags(String assetUuid, List<Integer> tagIds) {
        if (tagIds == null || tagIds.isEmpty()) return;
        Set<Integer> unique = new HashSet<>(tagIds);
        for (Integer tagId : unique) {
            if (tagId != null && tagId > 0) {
                try {
                    jdbcTemplate.update(
                        "IF NOT EXISTS (SELECT 1 FROM dbo.evidence_vault_tag_map WHERE asset_uuid = ? AND tag_id = ?) " +
                        "INSERT INTO dbo.evidence_vault_tag_map (asset_uuid, tag_id) VALUES (?, ?)",
                        assetUuid, tagId, assetUuid, tagId
                    );
                } catch (Exception ignored) {}
            }
        }
    }

    private JSONArray enrichCycleLinks(List<Map<String, Object>> lRows) {
        JSONArray arr = new JSONArray();
        if (lRows.isEmpty()) return arr;

        Map<Integer, Map<String, Object>> kdMeta = new HashMap<>();
        Map<Integer, String> frameMeta = new HashMap<>();
        Set<Integer> kdIds = new HashSet<>();
        Set<Integer> frameIds = new HashSet<>();
        for (Map<String, Object> lr : lRows) {
            kdIds.add(toInt(lr.get("kd_id")));
            frameIds.add(toInt(lr.get("frame_id")));
        }

        if (!kdIds.isEmpty()) {
            try {
                String ph = String.join(",", Collections.nCopies(kdIds.size(), "?"));
                List<Map<String, Object>> kds = evidenceJdbcTemplate.queryForList(
                    "SELECT k.ID, k.FromYear, k.ToYear, k.cycle, s.ten AS standard_name, n.ten AS program_name " +
                    "FROM dbo.TBL_Kiemdinh k " +
                    "LEFT JOIN dbo.TBL_Standard s ON s.ID = k.standard_id " +
                    "LEFT JOIN dbo.TBL_Nganh_daotao n ON n.ID = k.CT_ID " +
                    "WHERE k.ID IN (" + ph + ")",
                    kdIds.toArray()
                );
                for (Map<String, Object> k : kds) {
                    kdMeta.put(toInt(k.get("ID")), k);
                }
            } catch (Exception ignored) {}
        }

        if (!frameIds.isEmpty()) {
            try {
                String ph = String.join(",", Collections.nCopies(frameIds.size(), "?"));
                List<Map<String, Object>> frames = evidenceJdbcTemplate.queryForList(
                    "SELECT ID, NAME FROM dbo.TBL_FRAME WHERE ID IN (" + ph + ")",
                    frameIds.toArray()
                );
                for (Map<String, Object> f : frames) {
                    frameMeta.put(toInt(f.get("ID")), str(f.get("NAME")));
                }
            } catch (Exception ignored) {}
        }

        for (Map<String, Object> lr : lRows) {
            int kdId = toInt(lr.get("kd_id"));
            int frameId = toInt(lr.get("frame_id"));
            Map<String, Object> km = kdMeta.get(kdId);
            JSONObject lo = new JSONObject();
            lo.put("link_id", ((Number) lr.get("link_id")).longValue());
            lo.put("kd_id", kdId);
            lo.put("doituong_kd", str(lr.get("doituong_kd")));
            lo.put("frame_id", frameId);
            lo.put("frame_name", frameMeta.getOrDefault(frameId, ""));
            lo.put("display_code", str(lr.get("display_code")));
            lo.put("display_title", str(lr.get("display_title")));
            lo.put("pinned_file_id", lr.get("pinned_file_id") != null ? lr.get("pinned_file_id") : JSONObject.NULL);
            lo.put("legacy_mc_id", lr.get("legacy_mc_id") != null ? lr.get("legacy_mc_id") : JSONObject.NULL);
            lo.put("notes", str(lr.get("notes")));
            lo.put("linked_by_name", str(lr.get("linked_by_name")));
            lo.put("linked_at", str(lr.get("linked_at")));
            if (km != null) {
                lo.put("standard_name", str(km.get("standard_name")));
                lo.put("program_name", str(km.get("program_name")));
                lo.put("period_label", str(km.get("FromYear")) + " - " + str(km.get("ToYear")));
                lo.put("cycle", km.get("cycle") != null ? km.get("cycle") : "");
            } else {
                lo.put("standard_name", "");
                lo.put("program_name", str(lr.get("doituong_kd")));
                lo.put("period_label", "");
                lo.put("cycle", "");
            }
            arr.put(lo);
        }
        return arr;
    }

    private List<Integer> collectFrameTreeMcIds(int rootFrameId) {
        String sql =
            "WITH RecursiveFrames AS ( " +
            "  SELECT ID FROM dbo.TBL_FRAME WHERE ID = ? AND (IsDeleted IS NULL OR IsDeleted = 0) " +
            "  UNION ALL " +
            "  SELECT f.ID FROM dbo.TBL_FRAME f INNER JOIN RecursiveFrames rf ON f.ParentID = rf.ID " +
            "  WHERE (f.IsDeleted IS NULL OR f.IsDeleted = 0) " +
            ") " +
            "SELECT m.ID FROM dbo.TBL_MINHCHUNG m INNER JOIN RecursiveFrames rf ON m.f_id = rf.ID " +
            "WHERE (m.IsDeleted IS NULL OR m.IsDeleted = 0)";
        return evidenceJdbcTemplate.queryForList(sql, Integer.class, rootFrameId);
    }

    String generateNextAssetCode() {
        int year = LocalDate.now().getYear();
        String prefix = "EV-" + year + "-";
        try {
            Long seq = jdbcTemplate.queryForObject(
                "SELECT NEXT VALUE FOR dbo.seq_evidence_vault_asset_code",
                Long.class
            );
            if (seq != null && seq > 0) {
                return String.format("%s%04d", prefix, seq);
            }
        } catch (Exception ignored) {
            // Fall back to COUNT(*)-based sequence when DB sequence is unavailable
        }
        Integer count = jdbcTemplate.queryForObject(
            "SELECT COUNT(*) FROM dbo.evidence_vault_assets WHERE asset_code LIKE ?",
            Integer.class, prefix + "%"
        );
        int seq = (count != null ? count : 0) + 1;
        String candidate = String.format("%s%04d", prefix, seq);
        while (true) {
            Integer exists = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM dbo.evidence_vault_assets WHERE asset_code = ?",
                Integer.class, candidate
            );
            if (exists == null || exists == 0) return candidate;
            seq++;
            candidate = String.format("%s%04d", prefix, seq);
        }
    }

    void writeAudit(String assetUuid, String action, VaultCallerContext caller, String details) {
        try {
            jdbcTemplate.update(
                "INSERT INTO dbo.evidence_vault_audit_logs (asset_uuid, action, actor_id, actor_name, details) VALUES (?, ?, ?, ?, ?)",
                assetUuid, action, caller != null ? caller.getUserId() : "SYSTEM",
                caller != null ? caller.getDisplayName() : "SYSTEM", details
            );
        } catch (Exception ignored) {}
    }

    private File resolveVaultDiskFile(String storagePath) {
        if (storagePath == null || storagePath.isBlank()) return null;
        String abs = storagePath.startsWith(Config.homePath)
                ? storagePath.replaceFirst(Config.homePath, Config.homeDir)
                : (storagePath.startsWith("/") ? Config.homeDir + storagePath : Config.homeDir + "/" + storagePath);
        return new File(abs);
    }

    File resolveLegacyPhysicalFile(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        String abs = rawPath.startsWith(Config.homePath)
                ? rawPath.replaceFirst(Config.homePath, Config.homeDir)
                : (rawPath.startsWith("/") ? Config.homeDir + rawPath : Config.homeDir + "/" + rawPath);
        File f = new File(abs);
        if (f.exists() && f.isFile()) return f;
        File direct = new File(rawPath);
        return (direct.exists() && direct.isFile()) ? direct : null;
    }

    private String detectMimeType(File file, String fallback) {
        try {
            String probed = Files.probeContentType(file.toPath());
            if (probed != null && !probed.isBlank()) return probed;
        } catch (Exception ignored) {}
        String lower = file.getName().toLowerCase(Locale.ROOT);
        if (lower.endsWith(".pdf")) return "application/pdf";
        if (lower.endsWith(".png")) return "image/png";
        if (lower.endsWith(".jpg") || lower.endsWith(".jpeg")) return "image/jpeg";
        if (lower.endsWith(".docx")) return "application/vnd.openxmlformats-officedocument.wordprocessingml.document";
        if (lower.endsWith(".doc")) return "application/msword";
        if (lower.endsWith(".xlsx")) return "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
        if (lower.endsWith(".xls")) return "application/vnd.ms-excel";
        return (fallback != null && !fallback.isBlank()) ? fallback : "application/octet-stream";
    }

    private static String normalizeVariantType(String raw) {
        if (raw == null || raw.isBlank()) return "ORIGINAL_VI";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("ORIGINAL_EN".equals(u) || "TRANSLATION_EN".equals(u) || "EXEC_SUMMARY_EN".equals(u)) return u;
        return "ORIGINAL_VI";
    }

    private static String normalizeTranslationStatus(String raw, String variantType) {
        if ("ORIGINAL_VI".equals(variantType)) return "NONE";
        if (raw == null || raw.isBlank()) return "DRAFT";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("APPROVED".equals(u) || "DRAFT".equals(u)) return u;
        return "DRAFT";
    }

    private static String extractExtension(String filename) {
        if (filename == null) return "";
        int idx = filename.lastIndexOf('.');
        if (idx >= 0 && idx < filename.length() - 1) {
            return filename.substring(idx).toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.]", "");
        }
        return "";
    }

    private String resolveTargetFileHash(String assetUuid, Long fileId) {
        if (fileId == null) return "";
        try {
            List<Map<String, Object>> fRows = jdbcTemplate.queryForList(
                "SELECT sha256_hash, storage_path FROM dbo.evidence_vault_files WITH (NOLOCK) " +
                "WHERE file_id = ? AND asset_uuid = ? AND is_deleted = 0",
                fileId, assetUuid
            );
            if (fRows.isEmpty()) return "";
            String hash = str(fRows.get(0).get("sha256_hash"));
            if (!hash.isBlank()) return hash;
            File diskFile = resolveVaultDiskFile(str(fRows.get(0).get("storage_path")));
            return (diskFile != null && diskFile.exists() && diskFile.isFile()) ? computeFileSha256(diskFile) : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    String computeFileSha256(File file) {
        if (file == null || !file.exists() || !file.isFile()) return "";
        try {
            MessageDigest sha = MessageDigest.getInstance("SHA-256");
            try (InputStream is = new FileInputStream(file);
                 DigestInputStream dis = new DigestInputStream(is, sha)) {
                byte[] buf = new byte[8192];
                while (dis.read(buf) > 0) { /* digest */ }
            }
            return bytesToHex(sha.digest());
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String bytesToHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static String sanitizeFilename(String name) {
        return name.replaceAll("[:\\\\/*?|<>\"\\r\\n]+", "_").trim();
    }

    private static String buildSoNgayThang(String docNum, String issueDate) {
        if (!docNum.isBlank() && issueDate != null && !issueDate.isBlank()) return docNum + " (" + issueDate + ")";
        if (!docNum.isBlank()) return docNum;
        return issueDate != null ? issueDate : "";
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

    private static Object nullableStr(Object o) {
        return (o == null || o.toString().isBlank()) ? JSONObject.NULL : o.toString();
    }

    private static String nullableStrRaw(Object o) {
        return o == null ? null : o.toString();
    }

    private static int toInt(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private static Integer toNullableInt(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : null;
    }

    private static Long toNullableLong(Object o) {
        return o instanceof Number ? ((Number) o).longValue() : null;
    }
}
