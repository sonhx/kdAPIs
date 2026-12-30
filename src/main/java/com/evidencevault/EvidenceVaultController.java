package com.evidencevault;

import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

@RestController
@RequestMapping("/api/evidence-vault")
@CrossOrigin(originPatterns = "*", maxAge = 3600, allowCredentials = "true")
public class EvidenceVaultController {

    @Autowired
    private EvidenceVaultAuthHelper authHelper;

    @Autowired
    private EvidenceVaultService vaultService;

    @Autowired
    private LegacyEvidenceMigrationService migrationService;

    private ResponseEntity<String> unauthorized() {
        JSONObject j = new JSONObject();
        j.put("code", 401);
        j.put("description", "Chưa đăng nhập hoặc phiên làm việc đã hết hạn");
        return ResponseEntity.status(401).contentType(MediaType.parseMediaType("application/json;charset=UTF-8")).body(j.toString());
    }

    private ResponseEntity<String> jsonOk(JSONObject payload) {
        payload.put("code", 200);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/json;charset=UTF-8")).body(payload.toString());
    }

    private ResponseEntity<String> jsonError(int status, String message) {
        JSONObject j = new JSONObject();
        j.put("code", status);
        j.put("description", message != null ? message : "Lỗi máy chủ");
        return ResponseEntity.status(status).contentType(MediaType.parseMediaType("application/json;charset=UTF-8")).body(j.toString());
    }

    // -------------------------------------------------------------------------
    // 1. LIST & SEARCH
    // -------------------------------------------------------------------------
    @GetMapping("/assets")
    public ResponseEntity<String> listAssets(
            HttpServletRequest request,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "categoryCode", required = false) String categoryCode,
            @RequestParam(name = "visibilityScope", required = false) String visibilityScope,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "tagIds", required = false) String tagIdsParam,
            @RequestParam(name = "tagMode", required = false, defaultValue = "AND") String tagMode,
            @RequestParam(name = "hasEnglish", required = false) Boolean hasEnglish,
            @RequestParam(name = "sortBy", required = false, defaultValue = "newest") String sortBy,
            @RequestParam(name = "page", required = false, defaultValue = "1") int page,
            @RequestParam(name = "pageSize", required = false, defaultValue = "20") int pageSize) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();

            List<Integer> tagIds = parseTagIds(tagIdsParam);
            JSONObject data = vaultService.listAssets(caller, keyword, categoryCode, visibilityScope, status, tagIds, tagMode, hasEnglish, sortBy, page, pageSize);
            JSONObject capabilities = new JSONObject();
            capabilities.put("is_ttkt_or_admin", caller.isTtktOrAdmin());
            capabilities.put("org_id", caller.getOrgId());
            capabilities.put("org_name", caller.getOrgName());
            capabilities.put("role_code", caller.getRoleCode());
            capabilities.put("user_id", caller.getUserId());
            data.put("caller", capabilities);
            return jsonOk(data);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi tải Kho minh chứng: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 2. ASSET DETAIL & "WHERE USED"
    // -------------------------------------------------------------------------
    @GetMapping("/assets/{assetUuid}")
    public ResponseEntity<String> getAssetDetail(HttpServletRequest request, @PathVariable("assetUuid") String assetUuid) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject detail = vaultService.getAssetDetail(caller, assetUuid);
            JSONObject out = new JSONObject();
            out.put("data", detail);
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 3. SHA-256 DUPLICATE CHECK
    // -------------------------------------------------------------------------
    @PostMapping("/assets/check-duplicate")
    public ResponseEntity<String> checkDuplicate(HttpServletRequest request, @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();
            String sha256 = body.optString("sha256", "");
            return jsonOk(vaultService.checkDuplicateByHash(sha256, caller));
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 4. UPLOAD / CREATE ASSET
    // -------------------------------------------------------------------------
    @PostMapping(value = "/assets", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> createAsset(
            HttpServletRequest request,
            @RequestParam("file") MultipartFile file,
            @RequestParam("title_vi") String titleVi,
            @RequestParam(name = "title_en", required = false) String titleEn,
            @RequestParam(name = "description", required = false) String description,
            @RequestParam(name = "doc_number", required = false) String docNumber,
            @RequestParam(name = "issue_date", required = false) String issueDate,
            @RequestParam(name = "effective_date", required = false) String effectiveDate,
            @RequestParam(name = "expire_date", required = false) String expireDate,
            @RequestParam(name = "issuing_body", required = false) String issuingBody,
            @RequestParam(name = "category_code", required = false, defaultValue = "KHAC") String categoryCode,
            @RequestParam(name = "visibility_scope", required = false, defaultValue = "INSTITUTE_PUBLIC") String visibilityScope,
            @RequestParam(name = "owner_org_id", required = false) String ownerOrgId,
            @RequestParam(name = "owner_org_name", required = false) String ownerOrgName,
            @RequestParam(name = "variant_type", required = false, defaultValue = "ORIGINAL_VI") String variantType,
            @RequestParam(name = "translation_status", required = false, defaultValue = "NONE") String translationStatus,
            @RequestParam(name = "tag_ids", required = false) String tagIdsParam,
            @RequestParam(name = "source_document_id", required = false) Integer sourceDocumentId,
            @RequestParam(name = "ocr_content", required = false) String ocrContent,
            @RequestParam(name = "session_id", required = false) String sessionId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, sessionId);
            if (caller == null) return unauthorized();
            List<Integer> tagIds = parseTagIds(tagIdsParam);
            JSONObject created = vaultService.createAsset(
                caller, file, titleVi, titleEn, description, docNumber,
                issueDate, effectiveDate, expireDate, issuingBody, categoryCode,
                visibilityScope, ownerOrgId, ownerOrgName, variantType, translationStatus,
                tagIds, sourceDocumentId, ocrContent
            );
            JSONObject out = new JSONObject();
            out.put("data", created);
            out.put("description", "Tải minh chứng lên Kho dùng chung thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi tải minh chứng: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 5. UPLOAD NEW VERSION OR ENGLISH VARIANT
    // -------------------------------------------------------------------------
    @PostMapping(value = "/assets/{assetUuid}/files", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<String> addFileVariant(
            HttpServletRequest request,
            @PathVariable("assetUuid") String assetUuid,
            @RequestParam("file") MultipartFile file,
            @RequestParam(name = "variant_type", required = false, defaultValue = "ORIGINAL_VI") String variantType,
            @RequestParam(name = "translation_status", required = false, defaultValue = "NONE") String translationStatus,
            @RequestParam(name = "change_note", required = false) String changeNote,
            @RequestParam(name = "session_id", required = false) String sessionId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, sessionId);
            if (caller == null) return unauthorized();
            JSONObject updated = vaultService.addFileVariant(caller, assetUuid, file, variantType, translationStatus, changeNote);
            JSONObject out = new JSONObject();
            out.put("data", updated);
            out.put("description", "Cập nhật tệp phiên bản mới thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 6. UPDATE METADATA / VISIBILITY / TAGS
    // -------------------------------------------------------------------------
    @PutMapping("/assets/{assetUuid}")
    public ResponseEntity<String> updateAsset(
            HttpServletRequest request,
            @PathVariable("assetUuid") String assetUuid,
            @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();
            JSONObject updated = vaultService.updateAsset(caller, assetUuid, body);
            JSONObject out = new JSONObject();
            out.put("data", updated);
            out.put("description", "Cập nhật minh chứng thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 7. SAFE DELETE (Blocked while usage_count > 0)
    // -------------------------------------------------------------------------
    @DeleteMapping("/assets/{assetUuid}")
    public ResponseEntity<String> deleteAsset(HttpServletRequest request, @PathVariable("assetUuid") String assetUuid) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            vaultService.deleteAsset(caller, assetUuid);
            JSONObject out = new JSONObject();
            out.put("description", "Đã xóa minh chứng khỏi Kho dùng chung");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 8. AUTHENTICATED FILE VIEW / DOWNLOAD
    // -------------------------------------------------------------------------
    @GetMapping("/view/{assetUuid}")
    public void viewFile(
            HttpServletRequest request,
            HttpServletResponse response,
            @PathVariable("assetUuid") String assetUuid,
            @RequestParam(name = "fileId", required = false) Long fileId,
            @RequestParam(name = "download", required = false, defaultValue = "0") int download) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) {
                response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                response.setContentType("text/html;charset=UTF-8");
                response.getWriter().write("<h3>401 - Vui lòng đăng nhập để xem minh chứng</h3>");
                return;
            }
            EvidenceVaultService.ResolvedVaultFile rf = vaultService.resolveVaultFileForDownload(assetUuid, fileId, caller);
            response.setContentType(rf.mimeType);
            ContentDisposition disp = (download == 1 ? ContentDisposition.attachment() : ContentDisposition.inline())
                    .filename(rf.displayFilename, StandardCharsets.UTF_8)
                    .build();
            response.setHeader(HttpHeaders.CONTENT_DISPOSITION, disp.toString());
            response.setContentLengthLong(rf.file.length());
            try (InputStream in = new FileInputStream(rf.file); OutputStream out = response.getOutputStream()) {
                in.transferTo(out);
                out.flush();
            }
        } catch (EvidenceVaultService.VaultAccessException e) {
            try {
                response.setStatus(e.getStatusCode());
                response.setContentType("text/html;charset=UTF-8");
                response.getWriter().write("<h3>" + e.getStatusCode() + " - " + e.getMessage() + "</h3>");
            } catch (Exception ignored) {}
        } catch (Exception e) {
            e.printStackTrace();
            try { response.sendError(HttpServletResponse.SC_INTERNAL_SERVER_ERROR, e.getMessage()); } catch (Exception ignored) {}
        }
    }

    // -------------------------------------------------------------------------
    // 9. SUGGEST NEXT CODE
    // -------------------------------------------------------------------------
    @GetMapping("/suggest-code")
    public ResponseEntity<String> suggestCode(
            HttpServletRequest request,
            @RequestParam("kdId") int kdId,
            @RequestParam(name = "doituongKd", required = false, defaultValue = "") String doituongKd,
            @RequestParam("frameId") int frameId,
            @RequestParam(name = "pattern", required = false, defaultValue = "AUTO") String pattern) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            return jsonOk(vaultService.suggestNextCode(kdId, doituongKd, frameId, pattern));
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 9B. VERIFY DISPLAY CODE (Format + Unique Document via asset_uuid / SHA-256)
    // -------------------------------------------------------------------------
    @GetMapping("/verify-code")
    public ResponseEntity<String> verifyCode(
            HttpServletRequest request,
            @RequestParam("kdId") int kdId,
            @RequestParam(name = "doituongKd", required = false, defaultValue = "") String doituongKd,
            @RequestParam("frameId") int frameId,
            @RequestParam("assetUuid") String assetUuid,
            @RequestParam("displayCode") String displayCode,
            @RequestParam(name = "pinFileId", required = false) Long pinFileId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            return jsonOk(vaultService.verifyDisplayCode(caller, assetUuid, kdId, doituongKd, frameId, displayCode, pinFileId));
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 10. LINK VAULT ASSET TO CYCLE
    // -------------------------------------------------------------------------
    @PostMapping("/link")
    public ResponseEntity<String> linkAsset(HttpServletRequest request, @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            String assetUuid = body.getString("asset_uuid");
            int kdId = body.getInt("kd_id");
            String doituongKd = body.getString("doituong_kd");
            int frameId = body.getInt("frame_id");
            String displayCode = body.getString("display_code");
            String displayTitle = body.optString("display_title", null);
            Long pinFileId = body.has("pinned_file_id") && !body.isNull("pinned_file_id") ? body.optLong("pinned_file_id") : null;
            String notes = body.optString("notes", null);

            JSONObject result = vaultService.linkAssetToCycle(caller, assetUuid, kdId, doituongKd, frameId, displayCode, displayTitle, pinFileId, notes);
            JSONObject out = new JSONObject();
            out.put("data", result);
            out.put("description", "Đã gán minh chứng vào tiêu chí thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi gán minh chứng: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 11. UNLINK FROM CYCLE
    // -------------------------------------------------------------------------
    @DeleteMapping("/links/{linkId}")
    public ResponseEntity<String> unlinkAsset(HttpServletRequest request, @PathVariable("linkId") long linkId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            vaultService.unlinkFromCycle(caller, linkId);
            JSONObject out = new JSONObject();
            out.put("description", "Đã gỡ liên kết minh chứng khỏi đợt kiểm định (tệp gốc trong Kho dùng chung vẫn an toàn)");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 12. PROMOTE LEGACY MOET PROOF TO VAULT
    // -------------------------------------------------------------------------
    @PostMapping("/promote-legacy/{mcId}")
    public ResponseEntity<String> promoteLegacy(
            HttpServletRequest request,
            @PathVariable("mcId") int mcId,
            @RequestBody(required = false) String sReq) {
        try {
            JSONObject body = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            String scope = body.optString("visibility_scope", EvidenceVaultAuthHelper.SCOPE_PUBLIC);
            List<Integer> tagIds = new ArrayList<>();
            JSONArray tArr = body.optJSONArray("tag_ids");
            if (tArr != null) {
                for (int i = 0; i < tArr.length(); i++) tagIds.add(tArr.getInt(i));
            }
            JSONObject detail = vaultService.promoteLegacyProof(caller, mcId, scope, tagIds);
            JSONObject out = new JSONObject();
            out.put("data", detail);
            out.put("description", "Đã đẩy minh chứng vào Kho dùng chung thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi đẩy vào Kho dùng chung: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 13. IMPORT FROM DocumentManagement
    // -------------------------------------------------------------------------
    @PostMapping("/import-document/{documentId}")
    public ResponseEntity<String> importDocument(
            HttpServletRequest request,
            @PathVariable("documentId") int documentId,
            @RequestBody(required = false) String sReq) {
        try {
            JSONObject body = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();
            String scope = body.optString("visibility_scope", null);
            JSONObject detail = vaultService.importFromDocument(caller, documentId, scope);
            JSONObject out = new JSONObject();
            out.put("data", detail);
            out.put("description", "Đã nhập văn bản vào Kho minh chứng dùng chung");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 14. LINKS MAP FOR McReport BADGES
    // -------------------------------------------------------------------------
    @GetMapping("/links-by-cycle")
    public ResponseEntity<String> linksByCycle(
            HttpServletRequest request,
            @RequestParam("kdId") int kdId,
            @RequestParam(name = "doituongKd", required = false, defaultValue = "") String doituongKd) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject map = vaultService.getLinksByCycle(kdId, doituongKd);
            JSONObject out = new JSONObject();
            out.put("links", map);
            return jsonOk(out);
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 15. LEGACY CYCLES, SEARCH, VERIFY & 1-CLICK PROMOTE-AND-LINK
    // -------------------------------------------------------------------------
    @GetMapping("/legacy/cycles")
    public ResponseEntity<String> listLegacyCycles(HttpServletRequest request) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject out = new JSONObject();
            out.put("cycles", vaultService.listLegacyCycles());
            return jsonOk(out);
        } catch (Exception e) {
            return jsonError(500, "Lỗi tải danh sách đợt kiểm định cũ: " + e.getMessage());
        }
    }

    @GetMapping("/legacy/search")
    public ResponseEntity<String> searchLegacy(
            HttpServletRequest request,
            @RequestParam(name = "keyword", required = false) String keyword,
            @RequestParam(name = "kdId", required = false) Integer kdId,
            @RequestParam(name = "onlyUnlinked", required = false, defaultValue = "true") boolean onlyUnlinked,
            @RequestParam(name = "page", required = false, defaultValue = "1") int page,
            @RequestParam(name = "pageSize", required = false, defaultValue = "20") int pageSize) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            return jsonOk(vaultService.searchLegacyProofs(caller, keyword, kdId, onlyUnlinked, page, pageSize));
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, "Lỗi tìm minh chứng đợt cũ: " + e.getMessage());
        }
    }

    @GetMapping("/legacy/verify-code")
    public ResponseEntity<String> verifyLegacyCode(
            HttpServletRequest request,
            @RequestParam("mcId") int mcId,
            @RequestParam("kdId") int kdId,
            @RequestParam(name = "doituongKd", required = false, defaultValue = "") String doituongKd,
            @RequestParam("frameId") int frameId,
            @RequestParam("displayCode") String displayCode) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            return jsonOk(vaultService.verifyDisplayCodeForLegacy(caller, mcId, kdId, doituongKd, frameId, displayCode));
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @PostMapping("/legacy/promote-and-link")
    public ResponseEntity<String> promoteAndLinkLegacy(HttpServletRequest request, @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            int mcId = body.getInt("mc_id");
            int kdId = body.getInt("kd_id");
            String doituongKd = body.getString("doituong_kd");
            int frameId = body.getInt("frame_id");
            String displayCode = body.getString("display_code");
            String displayTitle = body.optString("display_title", null);
            String notes = body.optString("notes", null);
            String visibilityScope = body.optString("visibility_scope", null);

            JSONObject result = vaultService.promoteAndLinkLegacyProof(
                caller, mcId, kdId, doituongKd, frameId, displayCode, displayTitle, notes, visibilityScope
            );
            JSONObject out = new JSONObject();
            out.put("data", result);
            out.put("description", result.optBoolean("deduplicated", false)
                ? "Đã tái sử dụng tài sản trùng SHA-256 trong Kho và gán vào tiêu chí thành công"
                : "Đã đẩy vào Kho dùng chung và gán vào tiêu chí thành công");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi đẩy và gán minh chứng cũ: " + e.getMessage());
        }
    }

    // -------------------------------------------------------------------------
    // 16. SERVER-SIDE LEGACY AUDIT (DRY-RUN) & RESUMABLE BACKFILL JOBS
    // -------------------------------------------------------------------------
    @PostMapping("/legacy/audit")
    public ResponseEntity<String> startLegacyAudit(HttpServletRequest request, @RequestBody(required = false) String sReq) {
        try {
            JSONObject body = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            List<Integer> kdIds = new ArrayList<>();
            JSONArray kdArr = body.optJSONArray("kd_ids");
            if (kdArr != null) {
                for (int i = 0; i < kdArr.length(); i++) {
                    int v = kdArr.optInt(i, -1);
                    if (v > 0) kdIds.add(v);
                }
            }
            JSONObject job = migrationService.startAuditJob(caller, kdIds);
            JSONObject out = new JSONObject();
            out.put("job", job);
            out.put("description", "Đã bắt đầu kiểm toán dữ liệu cũ (chỉ đọc) trên máy chủ");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi khởi chạy kiểm toán: " + e.getMessage());
        }
    }

    @PostMapping("/legacy/backfill")
    public ResponseEntity<String> startLegacyBackfill(HttpServletRequest request, @RequestBody(required = false) String sReq) {
        try {
            JSONObject body = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            JSONObject job = migrationService.startBackfillJob(caller, body);
            JSONObject out = new JSONObject();
            out.put("job", job);
            out.put("description", "Đã bắt đầu tác vụ nạp dữ liệu cũ (chống trùng SHA-256) trên máy chủ");
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            e.printStackTrace();
            return jsonError(500, "Lỗi khởi chạy di trú: " + e.getMessage());
        }
    }

    @GetMapping("/legacy/jobs")
    public ResponseEntity<String> listLegacyJobs(
            HttpServletRequest request,
            @RequestParam(name = "limit", required = false, defaultValue = "20") int limit) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject out = new JSONObject();
            out.put("jobs", migrationService.listJobs(caller, limit));
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, "Lỗi tải danh sách tác vụ di trú: " + e.getMessage());
        }
    }

    @GetMapping("/legacy/jobs/{jobId}")
    public ResponseEntity<String> getLegacyJobDetail(HttpServletRequest request, @PathVariable("jobId") long jobId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject out = new JSONObject();
            out.put("job", migrationService.getJobDetail(caller, jobId));
            return jsonOk(out);
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @PostMapping("/legacy/jobs/{jobId}/cancel")
    public ResponseEntity<String> cancelLegacyJob(HttpServletRequest request, @PathVariable("jobId") long jobId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            return jsonOk(migrationService.cancelJob(caller, jobId));
        } catch (EvidenceVaultService.VaultAccessException e) {
            return jsonError(e.getStatusCode(), e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    private static List<Integer> parseTagIds(String raw) {
        List<Integer> ids = new ArrayList<>();
        if (raw == null || raw.isBlank()) return ids;
        for (String part : raw.split(",")) {
            try {
                int v = Integer.parseInt(part.trim());
                if (v > 0) ids.add(v);
            } catch (NumberFormatException ignored) {}
        }
        return ids;
    }
}
