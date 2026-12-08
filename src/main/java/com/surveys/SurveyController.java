package com.surveys;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.multipart.MultipartFile;

import com.session.SessionService;
import com.session.struct_session;
import com.surveys.service.SurveyT107Service;
import com.user.UserService;

@CrossOrigin(originPatterns = "*", maxAge = 3600, allowCredentials = "true")
@RestController
@RequestMapping("/surveys")
public class SurveyController {

    @Autowired
    private SessionService sessionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private SurveyT107Service surveyT107Service;

    @Autowired
    private com.surveys.job.SurveyAutoIgnoreJob surveyAutoIgnoreJob;

    @Autowired
    private SurveySyncScheduler surveySyncScheduler;

    @Autowired
    private com.surveys.service.SurveyStatsService surveyStatsService;

    @Value("${slink.api-key}")
    private String slinkApiKey;

    @PostMapping(value = {"/{id}/sync", "/{id}/sync-responses"})
    public String syncSurvey(@PathVariable("id") String id) {
        JSONObject jout = new JSONObject();
        try {
            int total = surveySyncScheduler.syncSurveyDetailsById(id);
            if (total > 0) {
                jdbcTemplate.update("UPDATE dbo.surveys SET is_ignored = 0 WHERE id = ?", id);
            }
            try {
                surveyStatsService.recomputeCampaign(id, null);
            } catch (Exception ex) {
                System.out.println("Notice recomputing overall stats after sync: " + ex.getMessage());
            }
            jout.put("code", 200);
            jout.put("message", "Đồng bộ thành công " + total + " phản hồi");
            jout.put("totalSynced", total);
            return jout.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("error", "Lỗi khi đồng bộ khảo sát: " + e.getMessage());
            return jout.toString();
        }
    }
    
    @PostMapping(value = "/upload-t107", produces = MediaType.APPLICATION_JSON_VALUE)
    public String uploadT107SurveyExcel(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "period_id", required = false) String periodId,
            @RequestParam(value = "survey_title", required = false) String surveyTitle,
            @RequestParam(value = "session_id", required = false) String sessionId,
            @RequestParam(value = "department_id", required = false) String departmentId) {
        JSONObject jout = new JSONObject();
        try {
            if (file == null || file.isEmpty()) {
                jout.put("code", 400);
                jout.put("description", "Vui lòng chọn tệp Excel khảo sát (.xlsx, .xls).");
                return jout.toString();
            }

            String originalFilename = file.getOriginalFilename();
            if (originalFilename == null) originalFilename = "survey_t107.xlsx";
            
            System.out.println("Received file: " + originalFilename + ", size: " + file.getSize() + " bytes");

            JSONObject res = surveyT107Service.processT107Excel(
                file.getInputStream(),
                originalFilename,
                periodId,
                "Admin",
                departmentId
            );
            return res.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý tệp khảo sát Excel: " + e.getMessage());
            return jout.toString();
        }
    }

    @GetMapping(value = "/download-t107-template", produces = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")
    public ResponseEntity<byte[]> downloadT107Template() {
        byte[] excelBytes = surveyT107Service.generateT107ExcelTemplate();
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"));
        headers.setContentDispositionFormData("attachment", "Mau_Khao_Sat_CTDT_T107.xlsx");
        return new ResponseEntity<>(excelBytes, headers, HttpStatus.OK);
    }

    @PostMapping("/slink/list")
    public String getSlinkSurveys(@RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jReq = new JSONObject(sReq);
            String sessionId = jReq.has("session_id") ? jReq.getString("session_id") : null;
            if (sessionId == null) {
                return "{\"code\":700, \"description\":\"Thiếu session_id\"}";
            }

            struct_session sst = sessionService.getSessionInfo(sessionId);
            if (sst == null) {
                return "{\"code\":700, \"description\":\"Người sử dụng chưa đăng nhập\"}";
            }

            int page = jReq.has("page") ? jReq.getInt("page") : 1;
            int limit = jReq.has("limit") ? jReq.getInt("limit") : 20;

            JSONObject tokens = UserService.slinkTokensMap.get(sessionId);
            if (tokens == null || !tokens.has("access_token")) {
                return "{\"code\":401, \"description\":\"Không tìm thấy access token Slink cho session này\"}";
            }

            String accessToken = tokens.getString("access_token");
            String cleanApiKey = slinkApiKey != null ? slinkApiKey.replace("\"", "").trim() : "";

            RestTemplate restTemplate = new RestTemplate();
            String url = "https://gw.aisoftech.vn/ptit/slink/internal/khao-sat/page?page=" + page + "&limit=" + limit;

            HttpHeaders headers = new HttpHeaders();
            headers.set("x-api-key", cleanApiKey);
            headers.set("Authorization", "Bearer " + accessToken);

            HttpEntity<String> entity = new HttpEntity<>(headers);
            ResponseEntity<byte[]> response = restTemplate.exchange(url, HttpMethod.GET, entity, byte[].class);
            String responseBody = response.getBody() != null ? new String(response.getBody(), java.nio.charset.StandardCharsets.UTF_8) : "{}";

            // Forward the Slink response
            return responseBody;

        } catch (JSONException e) {
            e.printStackTrace();
            return "{\"code\":800, \"description\":\"JSON parse error\"}";
        } catch (Exception e) {
            e.printStackTrace();
            return "{\"code\":500, \"description\":\"Lỗi khi gọi API Slink: " + e.getMessage() + "\"}";
        }
    }

    @GetMapping("/stats")
    public String getStats() {
        try {
            Integer totalSurveys = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM surveys WHERE ISNULL(is_ignored, 0) = 0", Integer.class);
            Integer totalCampaigns = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM survey_campaigns", Integer.class);
            
            String sqlOngoing = "SELECT COUNT(*) FROM survey_campaigns WHERE is_active = 1 " +
                                "AND (start_time IS NULL OR start_time <= GETDATE()) " +
                                "AND (end_time IS NULL OR end_time >= GETDATE())";
            Integer ongoingCampaigns = jdbcTemplate.queryForObject(sqlOngoing, Integer.class);
            
            Integer totalResponses = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM survey_responses", Integer.class);
            
            JSONObject stats = new JSONObject();
            stats.put("totalSurveys", totalSurveys != null ? totalSurveys : 0);
            stats.put("totalCampaigns", totalCampaigns != null ? totalCampaigns : 0);
            stats.put("ongoingCampaigns", ongoingCampaigns != null ? ongoingCampaigns : 0);
            stats.put("totalResponses", totalResponses != null ? totalResponses : 0);
            
            return stats.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    @GetMapping("/campaigns")
    public String getCampaigns() {
        try {
            String sql = "SELECT id, survey_id, title, semester_code, semester_name, " +
                         "CONVERT(VARCHAR(24), start_time, 126) as start_time, " +
                         "CONVERT(VARCHAR(24), end_time, 126) as end_time, " +
                         "max_responses, is_active, " +
                         "CONVERT(VARCHAR(24), created_at, 126) as created_at, " +
                         "CONVERT(VARCHAR(24), updated_at, 126) as updated_at " +
                         "FROM survey_campaigns " +
                         "ORDER BY created_at DESC";
            
            List<Map<String, Object>> campaigns = jdbcTemplate.queryForList(sql);
            JSONArray arr = new JSONArray(campaigns);
            return arr.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    @GetMapping("/{id}/campaigns")
    public String getSurveyCampaigns(@PathVariable("id") String id) {
        try {
            String sql = "SELECT c.id, c.survey_id, c.title, c.semester_code, c.semester_name, " +
                         "CONVERT(VARCHAR(24), c.start_time, 126) as start_time, " +
                         "CONVERT(VARCHAR(24), c.end_time, 126) as end_time, " +
                         "CONVERT(VARCHAR(10), COALESCE(c.start_time, c.created_at), 120) as startDate, " +
                         "CONVERT(VARCHAR(10), COALESCE(c.end_time, c.start_time, c.created_at), 120) as endDate, " +
                         "c.max_responses, c.is_active, " +
                         "CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 1 ELSE 0 END as is_open, " +
                         "CASE WHEN NOT (ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE())) " +
                         "          AND COALESCE(c.end_time, c.start_time, c.created_at) < DATEADD(YEAR, -1, GETDATE()) THEN 1 ELSE 0 END as is_archived, " +
                         "COALESCE(os.total_responses, " +
                         "    (SELECT COUNT(*) FROM dbo.survey_responses sr WITH (NOLOCK) WHERE sr.survey_id = c.survey_id AND sr.campaign_id = c.id), 0) as responses, " +
                         "CONVERT(VARCHAR(24), c.created_at, 126) as created_at, " +
                         "CONVERT(VARCHAR(24), c.updated_at, 126) as updated_at " +
                         "FROM dbo.survey_campaigns c WITH (NOLOCK) " +
                         "LEFT JOIN dbo.survey_overall_stats os WITH (NOLOCK) " +
                         "  ON os.survey_id = CAST(c.survey_id AS VARCHAR(50)) AND os.campaign_id = c.id " +
                         "WHERE c.survey_id = ? " +
                         "ORDER BY CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 0 ELSE 1 END ASC, " +
                         "COALESCE(c.start_time, c.created_at) DESC, c.id DESC";

            List<Map<String, Object>> campaigns = jdbcTemplate.queryForList(sql, id);
            for (Map<String, Object> c : campaigns) {
                boolean isOpen = toBool(c.get("is_open"));
                boolean isArchived = toBool(c.get("is_archived"));
                c.put("status", isOpen ? "open" : "closed");
                c.put("isArchived", isArchived);
                c.put("campaignId", c.get("id"));
                if (c.get("title") != null) {
                    c.put("campaignName", String.valueOf(c.get("title")));
                }
                if (c.get("semester_name") != null) {
                    c.put("semesterName", String.valueOf(c.get("semester_name")));
                }
                if (c.get("semester_code") != null) {
                    c.put("semesterCode", String.valueOf(c.get("semester_code")));
                }
                if (c.get("startDate") == null) c.put("startDate", "N/A");
                if (c.get("endDate") == null) c.put("endDate", "N/A");
            }
            return new JSONArray(campaigns).toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "[]";
        }
    }

    @GetMapping("/focus")
    public String getFocusSurveys(@RequestParam(value = "ids", required = false) String idsParam) {
        try {
            List<String> requestedIds = new ArrayList<>();
            if (idsParam != null && !idsParam.trim().isEmpty()) {
                for (String raw : idsParam.split(",")) {
                    String trimmed = raw.trim();
                    if (!trimmed.isEmpty() && requestedIds.size() < 50) {
                        requestedIds.add(trimmed);
                    }
                }
            }

            StringBuilder whereClause = new StringBuilder("WHERE ISNULL(s.is_institutional_focus, 0) = 1");
            List<Object> params = new ArrayList<>();
            if (!requestedIds.isEmpty()) {
                String placeholders = String.join(",", Collections.nCopies(requestedIds.size(), "?"));
                whereClause.append(" OR s.id IN (").append(placeholders).append(")");
                params.addAll(requestedIds);
            }

            String sql = "WITH RankedCampaigns AS ( " +
                         "    SELECT s.id, s.title as name, s.survey_type as target, " +
                         "           c.id as campaign_id, c.title as campaign_name, c.semester_code, c.semester_name, " +
                         "           CASE WHEN c.id IS NOT NULL THEN " +
                         "                CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 1 ELSE 0 END " +
                         "                ELSE CASE WHEN ISNULL(s.is_active, 0) = 1 THEN 1 ELSE 0 END END as is_open, " +
                         "           ISNULL(s.is_ignored, 0) as is_ignored, " +
                         "           ISNULL(s.is_institutional_focus, 0) as is_institutional_focus, " +
                         "           COALESCE(c.start_time, c.created_at, s.created_at) as sort_start, " +
                         "           COALESCE(c.end_time, c.start_time, s.updated_at, s.created_at) as effective_end, " +
                         "           CONVERT(VARCHAR(10), COALESCE(c.start_time, s.created_at), 120) as startDate, " +
                         "           CONVERT(VARCHAR(10), COALESCE(c.end_time, s.updated_at, s.created_at), 120) as endDate, " +
                         "           ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY " +
                         "               CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 0 ELSE 1 END ASC, " +
                         "               COALESCE(c.start_time, c.created_at, s.created_at) DESC, c.id DESC) as rn, " +
                         "           COUNT(c.id) OVER (PARTITION BY s.id) as total_campaigns " +
                         "    FROM dbo.surveys s WITH (NOLOCK) " +
                         "    LEFT JOIN dbo.survey_campaigns c WITH (NOLOCK) ON s.id = c.survey_id " +
                         "    " + whereClause.toString() + " " +
                         ") " +
                         "SELECT r.id, r.name, r.target, r.campaign_id, r.campaign_name, r.semester_code, r.semester_name, " +
                         "       r.is_open as is_active, r.is_ignored, r.is_institutional_focus, r.startDate, r.endDate, " +
                         "       r.total_campaigns, " +
                         "       CASE WHEN r.is_open = 0 AND r.effective_end < DATEADD(YEAR, -1, GETDATE()) THEN 1 ELSE 0 END as is_archived, " +
                         "       COALESCE(os.total_responses, " +
                         "           (SELECT COUNT(*) FROM dbo.survey_responses sr WITH (NOLOCK) WHERE sr.survey_id = r.id AND (r.campaign_id IS NULL OR sr.campaign_id = r.campaign_id)), 0) as responses " +
                         "FROM RankedCampaigns r " +
                         "LEFT JOIN dbo.survey_overall_stats os WITH (NOLOCK) " +
                         "  ON os.survey_id = CAST(r.id AS VARCHAR(50)) " +
                         " AND ((r.campaign_id IS NULL AND os.campaign_id IS NULL) OR os.campaign_id = r.campaign_id) " +
                         "WHERE r.rn = 1 " +
                         "ORDER BY r.is_institutional_focus DESC, r.is_open DESC, r.sort_start DESC";

            List<Map<String, Object>> list = jdbcTemplate.queryForList(sql, params.toArray());
            for (Map<String, Object> map : list) {
                enrichSurveyRow(map);
            }
            return new JSONArray(list).toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "[]";
        }
    }

    @GetMapping("/list")
    public String getSurveyList(
            @RequestParam(value = "tab", required = false) String tab,
            @RequestParam(value = "page", required = false) Integer page,
            @RequestParam(value = "size", required = false) Integer size,
            @RequestParam(value = "q", required = false) String q,
            @RequestParam(value = "sortBy", required = false) String sortBy,
            @RequestParam(value = "sortDir", required = false) String sortDir) {
        // Paginated / compact mode when tab or page is requested
        if (tab != null || page != null) {
            return getCompactSurveyList(tab, page, size, q, sortBy, sortDir);
        }

        // Legacy unfiltered array response for backward compatibility
        try {
            String sql = "SELECT s.id, " +
                         "s.title as name, " +
                         "s.survey_type as target, " +
                         "c.id as campaign_id, " +
                         "c.title as campaign_name, " +
                         "c.semester_code, " +
                         "c.semester_name, " +
                         "CASE WHEN c.id IS NOT NULL THEN c.is_active ELSE s.is_active END as is_active, " +
                         "ISNULL(s.is_ignored, 0) as is_ignored, " +
                         "ISNULL(s.is_institutional_focus, 0) as is_institutional_focus, " +
                         "CONVERT(VARCHAR(10), COALESCE(c.start_time, r.min_resp, s.created_at), 120) as startDate, " +
                         "CONVERT(VARCHAR(10), COALESCE(c.end_time, r.max_resp, s.updated_at, s.created_at), 120) as endDate, " +
                         "ISNULL(r.response_count, 0) as responses " +
                         "FROM surveys s WITH (NOLOCK) " +
                         "LEFT JOIN survey_campaigns c WITH (NOLOCK) ON s.id = c.survey_id " +
                         "LEFT JOIN (" +
                         "    SELECT survey_id, COUNT(*) as response_count, " +
                         "           MIN(created_at) as min_resp, MAX(created_at) as max_resp " +
                         "    FROM survey_responses WITH (NOLOCK, INDEX(IX_responses_survey_id_covering)) " +
                         "    GROUP BY survey_id" +
                         ") r ON s.id = r.survey_id " +
                         "ORDER BY COALESCE(c.created_at, s.created_at) DESC";

            List<Map<String, Object>> list = jdbcTemplate.queryForList(sql);
            for (Map<String, Object> map : list) {
                enrichSurveyRow(map);
            }
            return new JSONArray(list).toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "[]";
        }
    }

    private String getCompactSurveyList(String tabParam, Integer pageParam, Integer sizeParam, String qParam, String sortByParam, String sortDirParam) {
        try {
            String activeTab = (tabParam == null || tabParam.trim().isEmpty()) ? "active" : tabParam.trim().toLowerCase();
            if (!"active".equals(activeTab) && !"archived".equals(activeTab) && !"ignored".equals(activeTab)) {
                activeTab = "active";
            }
            int page = (pageParam != null && pageParam > 0) ? pageParam : 1;
            int size = (sizeParam != null && sizeParam > 0) ? Math.min(sizeParam, 100) : 25;
            int offset = (page - 1) * size;
            String search = (qParam != null) ? qParam.trim() : "";
            boolean hasSearch = !search.isEmpty();

            String sortBy = (sortByParam == null || sortByParam.trim().isEmpty()) ? "default" : sortByParam.trim();
            boolean isAsc = "asc".equalsIgnoreCase(sortDirParam);

            // Base CTE: pick 1 latest campaign per survey (open first, then newest start_time) + 1-year archive flag
            String baseCte =
                "WITH RankedCampaigns AS ( " +
                "    SELECT s.id, s.title as name, s.survey_type as target, " +
                "           c.id as campaign_id, c.title as campaign_name, c.semester_code, c.semester_name, " +
                "           CASE WHEN c.id IS NOT NULL THEN " +
                "                CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 1 ELSE 0 END " +
                "                ELSE CASE WHEN ISNULL(s.is_active, 0) = 1 THEN 1 ELSE 0 END END as is_open, " +
                "           ISNULL(s.is_ignored, 0) as is_ignored, " +
                "           ISNULL(s.is_institutional_focus, 0) as is_institutional_focus, " +
                "           COALESCE(c.start_time, c.created_at, s.created_at) as sort_start, " +
                "           COALESCE(c.end_time, c.start_time, s.updated_at, s.created_at) as effective_end, " +
                "           CONVERT(VARCHAR(10), COALESCE(c.start_time, s.created_at), 120) as startDate, " +
                "           CONVERT(VARCHAR(10), COALESCE(c.end_time, s.updated_at, s.created_at), 120) as endDate, " +
                "           ROW_NUMBER() OVER (PARTITION BY s.id ORDER BY " +
                "               CASE WHEN ISNULL(c.is_active, 0) = 1 AND (c.end_time IS NULL OR c.end_time >= GETDATE()) THEN 0 ELSE 1 END ASC, " +
                "               COALESCE(c.start_time, c.created_at, s.created_at) DESC, c.id DESC) as rn, " +
                "           COUNT(c.id) OVER (PARTITION BY s.id) as total_campaigns " +
                "    FROM dbo.surveys s WITH (NOLOCK) " +
                "    LEFT JOIN dbo.survey_campaigns c WITH (NOLOCK) ON s.id = c.survey_id " +
                "), LatestPerSurvey AS ( " +
                "    SELECT id, name, target, campaign_id, campaign_name, semester_code, semester_name, " +
                "           is_open, is_ignored, is_institutional_focus, sort_start, effective_end, startDate, endDate, total_campaigns, " +
                "           CASE WHEN is_open = 0 AND effective_end < DATEADD(YEAR, -1, GETDATE()) THEN 1 ELSE 0 END as is_archived " +
                "    FROM RankedCampaigns WHERE rn = 1 " +
                ") ";

            // 1. Lightweight tab counts (no survey_responses join)
            String countsSql = baseCte +
                "SELECT " +
                "  SUM(CASE WHEN is_ignored = 0 AND is_archived = 0 THEN 1 ELSE 0 END) as active_count, " +
                "  SUM(CASE WHEN is_ignored = 0 AND is_archived = 1 THEN 1 ELSE 0 END) as archived_count, " +
                "  SUM(CASE WHEN is_ignored = 1 THEN 1 ELSE 0 END) as ignored_count " +
                "FROM LatestPerSurvey";

            Map<String, Object> countRow = jdbcTemplate.queryForMap(countsSql);
            int activeCount = toInt(countRow.get("active_count"));
            int archivedCount = toInt(countRow.get("archived_count"));
            int ignoredCount = toInt(countRow.get("ignored_count"));

            // 2. Build WHERE filter for the requested tab & optional search (search covers active + archived)
            StringBuilder where = new StringBuilder("WHERE 1=1 ");
            List<Object> filterParams = new ArrayList<>();

            if ("ignored".equals(activeTab)) {
                where.append("AND l.is_ignored = 1 ");
            } else if (hasSearch) {
                // Searching on active or archived tab spans both active & archived non-ignored surveys
                where.append("AND l.is_ignored = 0 ");
            } else if ("archived".equals(activeTab)) {
                where.append("AND l.is_ignored = 0 AND l.is_archived = 1 ");
            } else {
                where.append("AND l.is_ignored = 0 AND l.is_archived = 0 ");
            }

            if (hasSearch) {
                String pattern = "%" + search + "%";
                where.append("AND (l.name LIKE ? OR l.campaign_name LIKE ? OR l.semester_name LIKE ? OR CAST(l.semester_code AS NVARCHAR(100)) LIKE ? OR l.target LIKE ?) ");
                filterParams.add(pattern);
                filterParams.add(pattern);
                filterParams.add(pattern);
                filterParams.add(pattern);
                filterParams.add(pattern);
            }

            // 3. Total matching count
            int total;
            if (!hasSearch) {
                total = "ignored".equals(activeTab) ? ignoredCount : ("archived".equals(activeTab) ? archivedCount : activeCount);
            } else {
                String totalSql = baseCte + "SELECT COUNT(*) FROM LatestPerSurvey l " + where.toString();
                Integer cnt = jdbcTemplate.queryForObject(totalSql, Integer.class, filterParams.toArray());
                total = cnt != null ? cnt : 0;
            }

            // 4. Determine ORDER BY (whitelist only)
            String orderBy;
            boolean sortByResponses = "responses".equals(sortBy);
            switch (sortBy) {
                case "name":
                    orderBy = "l.name " + (isAsc ? "ASC" : "DESC") + ", l.is_open DESC";
                    break;
                case "campaignName":
                    orderBy = "ISNULL(l.campaign_name, N'') " + (isAsc ? "ASC" : "DESC") + ", l.is_open DESC";
                    break;
                case "target":
                    orderBy = "ISNULL(l.target, N'') " + (isAsc ? "ASC" : "DESC") + ", l.is_open DESC";
                    break;
                case "startDate":
                    orderBy = "l.sort_start " + (isAsc ? "ASC" : "DESC") + ", l.is_open DESC";
                    break;
                case "status":
                    orderBy = "l.is_open " + (isAsc ? "ASC" : "DESC") + ", l.sort_start DESC";
                    break;
                case "responses":
                    orderBy = "ISNULL(os.total_responses, 0) " + (isAsc ? "ASC" : "DESC") + ", l.is_open DESC, l.sort_start DESC";
                    break;
                default:
                    // Open campaigns always at the top, then newest start_time
                    orderBy = "l.is_open DESC, l.is_archived ASC, l.sort_start DESC, l.id DESC";
                    break;
            }

            // 5. Paginate FIRST, then resolve response counts only for the visible page rows
            String pageSql;
            if (sortByResponses) {
                pageSql = baseCte +
                    ", Paged AS ( " +
                    "    SELECT l.*, ISNULL(os.total_responses, 0) as pre_responses, " +
                    "           ROW_NUMBER() OVER (ORDER BY " + orderBy + ") as page_ord " +
                    "    FROM LatestPerSurvey l " +
                    "    LEFT JOIN dbo.survey_overall_stats os WITH (NOLOCK) " +
                    "      ON os.survey_id = CAST(l.id AS VARCHAR(50)) " +
                    "     AND ((l.campaign_id IS NULL AND os.campaign_id IS NULL) OR os.campaign_id = l.campaign_id) " +
                    "    " + where.toString() + " " +
                    "    ORDER BY " + orderBy + " " +
                    "    OFFSET ? ROWS FETCH NEXT ? ROWS ONLY " +
                    ") " +
                    "SELECT p.id, p.name, p.target, p.campaign_id, p.campaign_name, p.semester_code, p.semester_name, " +
                    "       p.is_open as is_active, p.is_ignored, p.is_institutional_focus, p.startDate, p.endDate, " +
                    "       p.total_campaigns, p.is_archived, " +
                    "       CASE WHEN p.pre_responses > 0 THEN p.pre_responses ELSE " +
                    "           ISNULL((SELECT COUNT(*) FROM dbo.survey_responses sr WITH (NOLOCK) WHERE sr.survey_id = p.id AND (p.campaign_id IS NULL OR sr.campaign_id = p.campaign_id)), 0) END as responses " +
                    "FROM Paged p " +
                    "ORDER BY p.page_ord ASC";
            } else {
                pageSql = baseCte +
                    ", Paged AS ( " +
                    "    SELECT l.*, ROW_NUMBER() OVER (ORDER BY " + orderBy + ") as page_ord " +
                    "    FROM LatestPerSurvey l " +
                    "    " + where.toString() + " " +
                    "    ORDER BY " + orderBy + " " +
                    "    OFFSET ? ROWS FETCH NEXT ? ROWS ONLY " +
                    ") " +
                    "SELECT p.id, p.name, p.target, p.campaign_id, p.campaign_name, p.semester_code, p.semester_name, " +
                    "       p.is_open as is_active, p.is_ignored, p.is_institutional_focus, p.startDate, p.endDate, " +
                    "       p.total_campaigns, p.is_archived, " +
                    "       COALESCE(os.total_responses, " +
                    "           (SELECT COUNT(*) FROM dbo.survey_responses sr WITH (NOLOCK) WHERE sr.survey_id = p.id AND (p.campaign_id IS NULL OR sr.campaign_id = p.campaign_id)), 0) as responses " +
                    "FROM Paged p " +
                    "LEFT JOIN dbo.survey_overall_stats os WITH (NOLOCK) " +
                    "  ON os.survey_id = CAST(p.id AS VARCHAR(50)) " +
                    " AND ((p.campaign_id IS NULL AND os.campaign_id IS NULL) OR os.campaign_id = p.campaign_id) " +
                    "ORDER BY p.page_ord ASC";
            }

            List<Object> pageParams = new ArrayList<>(filterParams);
            pageParams.add(offset);
            pageParams.add(size);

            List<Map<String, Object>> items = jdbcTemplate.queryForList(pageSql, pageParams.toArray());
            for (Map<String, Object> map : items) {
                enrichSurveyRow(map);
            }

            int totalPages = size > 0 ? (int) Math.ceil((double) total / size) : 1;

            JSONObject resp = new JSONObject();
            resp.put("items", new JSONArray(items));
            resp.put("page", page);
            resp.put("size", size);
            resp.put("total", total);
            resp.put("totalPages", Math.max(totalPages, 1));
            resp.put("tab", activeTab);

            JSONObject counts = new JSONObject();
            counts.put("active", activeCount);
            counts.put("archived", archivedCount);
            counts.put("ignored", ignoredCount);
            resp.put("counts", counts);

            return resp.toString();
        } catch (Exception e) {
            e.printStackTrace();
            JSONObject fallback = new JSONObject();
            fallback.put("items", new JSONArray());
            fallback.put("page", 1);
            fallback.put("size", 25);
            fallback.put("total", 0);
            fallback.put("totalPages", 1);
            fallback.put("error", e.getMessage());
            return fallback.toString();
        }
    }

    private void enrichSurveyRow(Map<String, Object> map) {
        int responses = toInt(map.get("responses"));
        int targetCount = responses > 800 ? responses + 200 : 1000;
        map.put("responses", responses);
        map.put("targetCount", targetCount);

        boolean isActive = toBool(map.get("is_active"));
        map.put("is_active", isActive);
        map.put("status", isActive ? "open" : "closed");
        map.put("is_ignored", toBool(map.get("is_ignored")));
        map.put("is_institutional_focus", toBool(map.get("is_institutional_focus")));
        map.put("isArchived", toBool(map.get("is_archived")));

        int totalCampaigns = toInt(map.get("total_campaigns"));
        map.put("totalCampaigns", totalCampaigns);
        map.put("earlierCampaignsCount", totalCampaigns > 1 ? totalCampaigns - 1 : 0);

        if (map.get("campaign_name") != null) {
            map.put("campaignName", String.valueOf(map.get("campaign_name")));
        }
        if (map.get("campaign_id") != null) {
            map.put("campaignId", map.get("campaign_id"));
        }
        if (map.get("semester_name") != null) {
            map.put("semesterName", String.valueOf(map.get("semester_name")));
        }
        if (map.get("semester_code") != null) {
            map.put("semesterCode", String.valueOf(map.get("semester_code")));
        }
        map.put("surveyId", map.get("id"));
        if (map.get("startDate") == null) map.put("startDate", "N/A");
        if (map.get("endDate") == null) map.put("endDate", "N/A");
        map.put("questions", new ArrayList<Object>());
    }

    private boolean toBool(Object obj) {
        if (obj instanceof Boolean) return (Boolean) obj;
        if (obj instanceof Number) return ((Number) obj).intValue() == 1;
        return false;
    }

    private int toInt(Object obj) {
        if (obj instanceof Number) return ((Number) obj).intValue();
        return 0;
    }

    @RequestMapping(value = {"/{id}/toggle-focus", "/{id}/focus"}, method = {org.springframework.web.bind.annotation.RequestMethod.POST, org.springframework.web.bind.annotation.RequestMethod.PUT})
    public String toggleFocusSurvey(@PathVariable("id") String id, @RequestBody(required = false) String body) {
        JSONObject jout = new JSONObject();
        try {
            try {
                jdbcTemplate.execute("IF COL_LENGTH('dbo.surveys', 'is_institutional_focus') IS NULL ALTER TABLE dbo.surveys ADD is_institutional_focus BIT NOT NULL DEFAULT 0;");
            } catch (Exception colEx) {
                // Ignore if column already exists or table cannot be altered directly
            }

            Boolean targetState = null;
            if (body != null && !body.trim().isEmpty()) {
                try {
                    JSONObject req = new JSONObject(body);
                    if (req.has("is_institutional_focus")) {
                        targetState = req.getBoolean("is_institutional_focus");
                    }
                } catch (Exception ignored) {}
            }

            if (targetState != null) {
                jdbcTemplate.update("UPDATE surveys SET is_institutional_focus = ? WHERE id = ?", targetState ? 1 : 0, id);
            } else {
                jdbcTemplate.update("UPDATE surveys SET is_institutional_focus = CASE WHEN ISNULL(is_institutional_focus, 0) = 1 THEN 0 ELSE 1 END WHERE id = ?", id);
            }

            Integer currentState = jdbcTemplate.queryForObject("SELECT ISNULL(is_institutional_focus, 0) FROM surveys WHERE id = ?", Integer.class, id);
            jout.put("code", 200);
            jout.put("message", "Cập nhật tiêu điểm trường thành công");
            jout.put("id", id);
            jout.put("is_institutional_focus", currentState != null && currentState == 1);
            return jout.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("error", "Lỗi khi cập nhật tiêu điểm trường: " + e.getMessage());
            return jout.toString();
        }
    }

    @RequestMapping(value = {"/{id}/toggle-ignore", "/{id}/ignore"}, method = {org.springframework.web.bind.annotation.RequestMethod.POST, org.springframework.web.bind.annotation.RequestMethod.PUT})
    public String toggleIgnoreSurvey(@PathVariable("id") String id, @RequestBody(required = false) String body) {
        JSONObject jout = new JSONObject();
        try {
            Boolean targetState = null;
            if (body != null && !body.trim().isEmpty()) {
                try {
                    JSONObject req = new JSONObject(body);
                    if (req.has("is_ignored")) {
                        targetState = req.getBoolean("is_ignored");
                    }
                } catch (Exception ignored) {}
            }

            if (targetState != null) {
                jdbcTemplate.update("UPDATE surveys SET is_ignored = ? WHERE id = ?", targetState ? 1 : 0, id);
            } else {
                jdbcTemplate.update("UPDATE surveys SET is_ignored = CASE WHEN ISNULL(is_ignored, 0) = 1 THEN 0 ELSE 1 END WHERE id = ?", id);
            }

            Integer currentState = jdbcTemplate.queryForObject("SELECT ISNULL(is_ignored, 0) FROM surveys WHERE id = ?", Integer.class, id);
            jout.put("code", 200);
            jout.put("message", "Cập nhật trạng thái thành công");
            jout.put("id", id);
            jout.put("is_ignored", currentState != null && currentState == 1);
            return jout.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("error", "Lỗi khi cập nhật trạng thái bỏ qua: " + e.getMessage());
            return jout.toString();
        }
    }

    @PostMapping("/run-auto-ignore")
    public String runAutoIgnoreScan() {
        JSONObject jout = new JSONObject();
        try {
            int flaggedCount = surveyAutoIgnoreJob.executeAutoIgnoreScan();
            jout.put("code", 200);
            jout.put("message", "Đã quét và tự động bỏ qua " + flaggedCount + " cuộc khảo sát rác/ít phản hồi.");
            jout.put("flagged_count", flaggedCount);
            return jout.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("error", "Lỗi khi quét tự động bỏ qua khảo sát: " + e.getMessage());
            return jout.toString();
        }
    }

    @GetMapping("/ignore-rules")
    public String getIgnoreRules() {
        try {
            surveyAutoIgnoreJob.initTableSchema();
            String sql = "SELECT id, rule_code, rule_name, rule_type, pattern_value, is_enabled, description " +
                         "FROM dbo.survey_auto_ignore_rules ORDER BY id ASC";
            List<Map<String, Object>> list = jdbcTemplate.queryForList(sql);
            JSONArray arr = new JSONArray(list);
            return arr.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "{\"error\":\"" + e.getMessage() + "\"}";
        }
    }

    @PostMapping("/ignore-rules")
    public String updateIgnoreRules(@RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            surveyAutoIgnoreJob.initTableSchema();
            JSONArray rulesArr = new JSONArray(body);
            for (int i = 0; i < rulesArr.length(); i++) {
                JSONObject r = rulesArr.getJSONObject(i);
                String ruleCode = r.optString("rule_code", "");
                boolean isEnabled = r.optBoolean("is_enabled", true);
                String patternValue = r.optString("pattern_value", "");

                if (!ruleCode.isEmpty()) {
                    jdbcTemplate.update(
                        "UPDATE dbo.survey_auto_ignore_rules SET is_enabled = ?, pattern_value = ?, updated_at = GETDATE() WHERE rule_code = ?",
                        isEnabled ? 1 : 0, patternValue, ruleCode
                    );
                }
            }

            jout.put("code", 200);
            jout.put("message", "Lưu cấu hình quy tắc thành công");
            return jout.toString();
        } catch (Exception e) {
            e.printStackTrace();
            jout.put("code", 500);
            jout.put("error", "Lỗi khi lưu cấu hình quy tắc: " + e.getMessage());
            return jout.toString();
        }
    }

    @GetMapping("/{id}/daily-traffic")
    public String getSurveyDailyTraffic(
            @PathVariable("id") String id,
            @RequestParam(value = "campaignId", required = false) String campaignId) {
        try {
            String sql;
            List<Map<String, Object>> list;
            if (campaignId != null && !campaignId.trim().isEmpty() && !"all".equalsIgnoreCase(campaignId)) {
                sql = "SELECT CONVERT(VARCHAR(10), COALESCE(created_at, started_at, updated_at), 120) as [date], COUNT(*) as [count] " +
                      "FROM survey_responses " +
                      "WHERE survey_id = CAST(? AS VARCHAR(50)) AND campaign_id = CAST(? AS VARCHAR(100)) AND (created_at IS NOT NULL OR started_at IS NOT NULL OR updated_at IS NOT NULL) " +
                      "GROUP BY CONVERT(VARCHAR(10), COALESCE(created_at, started_at, updated_at), 120) " +
                      "ORDER BY [date] ASC";
                list = jdbcTemplate.queryForList(sql, id, campaignId);
            } else {
                sql = "SELECT CONVERT(VARCHAR(10), COALESCE(created_at, started_at, updated_at), 120) as [date], COUNT(*) as [count] " +
                      "FROM survey_responses " +
                      "WHERE survey_id = CAST(? AS VARCHAR(50)) AND (created_at IS NOT NULL OR started_at IS NOT NULL OR updated_at IS NOT NULL) " +
                      "GROUP BY CONVERT(VARCHAR(10), COALESCE(created_at, started_at, updated_at), 120) " +
                      "ORDER BY [date] ASC";
                list = jdbcTemplate.queryForList(sql, id);
            }
            JSONArray arr = new JSONArray(list);
            return arr.toString();
        } catch (Exception e) {
            e.printStackTrace();
            return "[]";
        }
    }

    @GetMapping("/{id}")
    public String getSurveyDetail(@PathVariable("id") String id) {
        try {
            List<Map<String, Object>> list = jdbcTemplate.queryForList(
                "SELECT s.id, s.title as name, s.survey_type as target, s.is_active, " +
                "CONVERT(VARCHAR(10), COALESCE(c.min_start, r.min_resp, s.created_at), 120) as startDate, " +
                "CONVERT(VARCHAR(10), COALESCE(c.max_end, r.max_resp, s.updated_at, s.created_at), 120) as endDate " +
                "FROM surveys s " +
                "LEFT JOIN (" +
                "    SELECT survey_id, MIN(start_time) as min_start, MAX(end_time) as max_end " +
                "    FROM survey_campaigns " +
                "    WHERE survey_id = CAST(? AS VARCHAR(50)) " +
                "    GROUP BY survey_id" +
                ") c ON s.id = c.survey_id " +
                "LEFT JOIN (" +
                "    SELECT survey_id, MIN(created_at) as min_resp, MAX(created_at) as max_resp " +
                "    FROM survey_responses " +
                "    WHERE survey_id = CAST(? AS VARCHAR(50)) " +
                "    GROUP BY survey_id" +
                ") r ON s.id = r.survey_id " +
                "WHERE s.id = CAST(? AS VARCHAR(50))", id, id, id
            );
            
            if (list.isEmpty()) {
                JSONObject err = new JSONObject();
                err.put("code", 404);
                err.put("error", "Survey not found");
                err.put("description", "Không tìm thấy khảo sát với mã ID: " + id);
                return err.toString();
            }

            Map<String, Object> survey = list.get(0);
            
            Boolean isActive = (Boolean) survey.get("is_active");
            survey.put("status", (isActive != null && isActive) ? "open" : "closed");
            
            Integer responses = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM survey_responses WHERE survey_id = CAST(? AS VARCHAR(50))", Integer.class, id
            );
            int resCount = responses != null ? responses : 0;
            survey.put("responses", resCount);
            survey.put("targetCount", resCount > 800 ? resCount + 200 : 1000);
            
            String qSql = "SELECT q.id, q.content as text, q.question_type as type, q.linear_min as linearMin, q.linear_max as linearMax, " +
                          "b.id as blockId, b.title as blockTitle, b.description as blockDescription " +
                          "FROM survey_questions q " +
                          "JOIN survey_blocks b ON q.block_id = b.id " +
                          "WHERE b.survey_id = ?";
            List<Map<String, Object>> questions = jdbcTemplate.queryForList(qSql, id);

            Map<String, List<Map<String, Object>>> rowsByQuestion = new HashMap<>();
            String rowsSql = "SELECT mr.question_id, mr.id, mr.content as text " +
                             "FROM question_matrix_rows mr " +
                             "JOIN survey_questions q ON mr.question_id = q.id " +
                             "JOIN survey_blocks b ON q.block_id = b.id WHERE b.survey_id = ?";
            for (Map<String, Object> r : jdbcTemplate.queryForList(rowsSql, id)) {
                String qId = (String) r.get("question_id");
                rowsByQuestion.computeIfAbsent(qId, k -> new ArrayList<>()).add(r);
            }

            Map<String, List<Map<String, Object>>> optsByQuestion = new HashMap<>();
            String optsSql = "SELECT qo.question_id, qo.content as label, 0 as count " +
                             "FROM question_options qo " +
                             "JOIN survey_questions q ON qo.question_id = q.id " +
                             "JOIN survey_blocks b ON q.block_id = b.id WHERE b.survey_id = ?";
            for (Map<String, Object> o : jdbcTemplate.queryForList(optsSql, id)) {
                String qId = (String) o.get("question_id");
                optsByQuestion.computeIfAbsent(qId, k -> new ArrayList<>()).add(o);
            }

            for (Map<String, Object> q : questions) {
                String qId = (String) q.get("id");
                String qType = (String) q.get("type");
                
                if ("Text".equalsIgnoreCase(qType) || "Paragraph".equalsIgnoreCase(qType)) {
                    q.put("type", "open-ended");
                    q.put("totalComments", 0);
                    q.put("sampleComments", new ArrayList<String>());
                } else if ("NumericRange".equalsIgnoreCase(qType)) {
                    q.put("type", "likert");
                    q.put("likertScale", 5);
                    q.put("likertLabels", Arrays.asList("Rất kém", "Kém", "Trung bình", "Tốt", "Rất tốt"));
                    q.put("likertDistribution", Arrays.asList(0, 0, 0, 0, 0));
                    q.put("likertAverage", 0.0);
                } else if ("GridSingleChoice".equalsIgnoreCase(qType) || "GridMultipleChoice".equalsIgnoreCase(qType)) {
                    q.put("type", "grid");
                    q.put("rows", rowsByQuestion.getOrDefault(qId, Collections.emptyList()));
                } else {
                    q.put("type", "multiple-choice");
                    q.put("options", optsByQuestion.getOrDefault(qId, Collections.emptyList()));
                }
            }
            
            survey.put("questions", questions);
            
            JSONObject obj = new JSONObject(survey);
            return obj.toString();
        } catch (Exception e) {
            e.printStackTrace();
            JSONObject err = new JSONObject();
            err.put("code", 500);
            err.put("error", e.getMessage());
            err.put("description", "Lỗi tải chi tiết khảo sát: " + e.getMessage());
            return err.toString();
        }
    }
}
