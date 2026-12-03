package com.khcn.openalex;

import com.session.SessionService;
import com.session.struct_session;
import com.user.UserExtend;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping({"/khcn/openalex", "/khcn/ptit-stats"})
public class OpenAlexController {

    @Autowired
    private OpenAlexService openAlexService;

    @Autowired
    private ScimagoIngestionService scimagoIngestionService;

    @Autowired
    private ScopusWosIngestionService scopusWosIngestionService;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserExtend userExtend;

    private ResponseEntity<String> requireAdmin(String sessionIdHeader, String sessionIdParam, String requestBody) {
        String sessionId = (sessionIdHeader != null && !sessionIdHeader.isBlank()) ? sessionIdHeader.trim() : null;
        if (sessionId == null && sessionIdParam != null && !sessionIdParam.isBlank()) {
            sessionId = sessionIdParam.trim();
        }
        if (sessionId == null && requestBody != null && !requestBody.isBlank()) {
            try {
                JSONObject body = new JSONObject(requestBody);
                String bodySession = body.optString("session_id", "").trim();
                if (!bodySession.isEmpty()) {
                    sessionId = bodySession;
                }
            } catch (Exception ignored) {
            }
        }

        if (sessionId == null || sessionId.isEmpty()) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("code", 700);
            err.put("message", "Người sử dụng chưa đăng nhập");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(err.toString());
        }

        struct_session sst = sessionService.getSessionInfo(sessionId);
        if (sst == null) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("code", 700);
            err.put("message", "Người sử dụng chưa đăng nhập");
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(err.toString());
        }

        if (!userExtend.typeExisted("ADMIN", sst.UserID)) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("code", 709);
            err.put("message", "Người dùng không có quyền thực hiện tác vụ này (chỉ ADMIN)");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(err.toString());
        }

        return null;
    }

    /**
     * Get PTIT overall institution research statistics and annual citation breakdown.
     */
    @RequestMapping(value = "/stats", method = {RequestMethod.GET, RequestMethod.POST}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getInstitutionStats() {
        JSONObject stats = openAlexService.getInstitutionStats();
        return ResponseEntity.ok(stats.toString());
    }

    /**
     * Get statistics by research areas (Field, Subfield, Topic) matching Thong_ke_PTIT_Server.xlsx.
     */
    @RequestMapping(value = {"/area-stats", "/areas"}, method = {RequestMethod.GET, RequestMethod.POST}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getAreaStats() {
        JSONObject areaStats = openAlexService.getAreaStats();
        return ResponseEntity.ok(areaStats.toString());
    }

    /**
     * Get detailed list of cited papers with authors from PTIT matching Danh_sach_chi_tiet_tung_bai_bao.xlsx.
     * Params:
     * - page: page number (default: 1)
     * - size: page size (default: 50)
     * - year: filter by publication year
     * - search: search by title, authors, or journal
     * - sort: sort by 'citations' (default), 'year', or 'title'
     */
    @RequestMapping(value = "/works", method = {RequestMethod.GET, RequestMethod.POST}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getWorks(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "size", defaultValue = "50") int size,
            @RequestParam(value = "year", required = false) Integer year,
            @RequestParam(value = "search", required = false) String search,
            @RequestParam(value = "sort", defaultValue = "citations") String sort) {
        JSONObject works = openAlexService.getWorks(page, size, year, search, sort);
        return ResponseEntity.ok(works.toString());
    }

    /**
     * Get statistics on authors of PTIT.
     */
    @RequestMapping(value = "/authors", method = {RequestMethod.GET, RequestMethod.POST}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getAuthorStats(
            @RequestParam(value = "limit", defaultValue = "50") int limit,
            @RequestParam(value = "search", required = false) String search,
            @RequestParam(value = "sort", defaultValue = "cited_by_count") String sort) {
        JSONObject authors = openAlexService.getAuthorStats(limit, search, sort);
        return ResponseEntity.ok(authors.toString());
    }

    /**
     * Get top research topics and subfields of PTIT.
     */
    @RequestMapping(value = "/topics", method = {RequestMethod.GET, RequestMethod.POST}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getTopicStats() {
        JSONObject topics = openAlexService.getTopicStats();
        return ResponseEntity.ok(topics.toString());
    }

    /**
     * Sync Lite: Pulls list of new works or current year works only. (POST + ADMIN only)
     */
    @PostMapping(value = {"/sync-works-lite", "/sync-lite"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> triggerWorksLiteSync(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam,
            @RequestBody(required = false) String requestBody) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, requestBody);
        if (authError != null) return authError;

        JSONObject syncResult = openAlexService.syncOpenAlexWorks(false);
        return ResponseEntity.ok(syncResult.toString());
    }

    /**
     * Sync Full: Heavy operation that pulls ALL works from OpenAlex API. (POST + ADMIN only)
     */
    @PostMapping(value = {"/sync-works-full", "/sync-full"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> triggerWorksFullSync(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam,
            @RequestBody(required = false) String requestBody) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, requestBody);
        if (authError != null) return authError;

        JSONObject syncResult = openAlexService.syncOpenAlexWorks(true);
        return ResponseEntity.ok(syncResult.toString());
    }

    /**
     * Sync Institutional Metadata: Updates institution and author summary stats. (POST + ADMIN only)
     */
    @PostMapping(value = "/sync", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> triggerSync(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam,
            @RequestBody(required = false) String requestBody) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, requestBody);
        if (authError != null) return authError;

        JSONObject syncResult = openAlexService.syncOpenAlexData();
        return ResponseEntity.ok(syncResult.toString());
    }

    /**
     * Get current SCImago dataset status, freshness, and download/upload guidance.
     */
    @GetMapping(value = "/scimago/status", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> getScimagoStatus() {
        JSONObject status = scimagoIngestionService.getScimagoStatus();
        return ResponseEntity.ok(status.toString());
    }

    /**
     * Upload official SCImago CSV file to update scimago_rankings. (POST + ADMIN only)
     */
    @PostMapping(value = "/scimago/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> uploadScimagoCsv(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "year", required = false) Integer year,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, null);
        if (authError != null) return authError;

        if (file == null || file.isEmpty()) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Vui lòng chọn tệp CSV SCImago trước khi tải lên.");
            return ResponseEntity.badRequest().body(err.toString());
        }

        String originalName = file.getOriginalFilename() != null ? file.getOriginalFilename() : "scimagojr.csv";
        if (!originalName.toLowerCase().endsWith(".csv")) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Định dạng tệp không hợp lệ. Vui lòng tải lên tệp .csv tải trực tiếp từ scimagojr.com.");
            return ResponseEntity.badRequest().body(err.toString());
        }

        try {
            JSONObject res = scimagoIngestionService.ingestUploadedCsv(file.getInputStream(), originalName, year);
            if ("ERROR".equals(res.optString("status"))) {
                return ResponseEntity.badRequest().body(res.toString());
            }
            return ResponseEntity.ok(res.toString());
        } catch (Exception e) {
            JSONObject err = new JSONObject();
            err.put("status", "ERROR");
            err.put("message", "Không thể đọc tệp tải lên: " + e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(err.toString());
        }
    }

    /**
     * Deprecated: Automated SCImago scraping was removed to comply with SCImago Terms of Use.
     */
    @PostMapping(value = "/sync-scimago", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> triggerScimagoSync(
            @RequestParam(value = "year", required = false) Integer year,
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam,
            @RequestBody(required = false) String requestBody) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, requestBody);
        if (authError != null) return authError;

        JSONObject result = new JSONObject();
        result.put("status", "ERROR");
        result.put("message", "Tính năng tự động thu thập SCImago đã được thay thế bằng tải lên tệp CSV thủ công để tuân thủ điều khoản của SCImago. Vui lòng tải tệp CSV từ https://www.scimagojr.com/journalrank.php và tải lên qua POST /khcn/openalex/scimago/upload.");
        return ResponseEntity.badRequest().body(result.toString());
    }

    /**
     * Manually trigger Scopus and Web of Science (WoS) journal dataset synchronization. (POST + ADMIN only)
     */
    @PostMapping(value = {"/sync-scopus-wos", "/sync-wos"}, produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<String> triggerScopusWosSync(
            @RequestHeader(value = "X-Session-Id", required = false) String sessionIdHeader,
            @RequestParam(value = "session_id", required = false) String sessionIdParam,
            @RequestBody(required = false) String requestBody) {
        ResponseEntity<String> authError = requireAdmin(sessionIdHeader, sessionIdParam, requestBody);
        if (authError != null) return authError;

        String message = scopusWosIngestionService.syncDatasetsFromDatabase();
        JSONObject result = new JSONObject();
        result.put("status", message.toLowerCase().contains("failed") ? "ERROR" : "SUCCESS");
        result.put("message", message);
        return ResponseEntity.ok(result.toString());
    }
}
