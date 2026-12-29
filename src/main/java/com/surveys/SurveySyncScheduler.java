package com.surveys;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.security.MessageDigest;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class SurveySyncScheduler {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private RestTemplate restTemplate;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private com.system.monitor.CronJobMonitorService cronJobMonitorService;

    @Value("${slink.api-key}")
    private String slinkApiKey;

    /** Skip scheduler execution if it fires within this many ms after app startup. */
    private static final long STARTUP_GRACE_MS = 30 * 60 * 1000L; // 30 minutes grace period

    /** Recorded once when the bean is instantiated (i.e. at app start). */
    private final long appStartTime = System.currentTimeMillis();

    @Value("${slink.survey.details-sync.enabled:false}")
    private boolean detailsSyncEnabled;

    @Value("${slink.survey.sync.enabled:true}")
    private boolean surveySyncEnabled;

    @Value("${slink.survey.details-sync.page-size:200}")
    private int detailsSyncPageSize = 200;

    @Value("${slink.survey.details-sync.ended-lookback-days:7}")
    private int endedLookbackDays = 7;

    @Value("${slink.survey.details-sync.no-campaign-lookback-days:14}")
    private int noCampaignLookbackDays = 14;

    @Value("${slink.survey.details-sync.page-delay-ms:50}")
    private long detailsSyncPageDelayMs = 50L;

    private static final int DB_BATCH_SIZE = 100;

    // Helper method to generate globally unique IDs for shared blocks/questions
    private String generateUniqueId(String surveyId, String originalId) {
        if (originalId == null) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] hash = md.digest((surveyId + "_" + originalId).getBytes("UTF-8"));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hash) {
                String hex = Integer.toHexString(0xff & b);
                if (hex.length() == 1) hexString.append('0');
                hexString.append(hex);
            }
            return hexString.toString().substring(0, 24); // MongoDB ObjectId is 24 chars
        } catch (Exception e) {
            return originalId;
        }
    }

    // Daily survey list metadata sync at 1:00 AM (customizable via property)
    @Scheduled(cron = "${slink.survey.sync.cron:0 0 1 * * *}")
    public void syncSurveys() {
        syncSurveys(false);
    }

    public void syncSurveys(boolean force) {
        if (!force) {
            if (!surveySyncEnabled) {
                System.out.println("Skipping Slink Survey Sync - disabled by configuration (slink.survey.sync.enabled=false).");
                return;
            }
            if (System.currentTimeMillis() - appStartTime < STARTUP_GRACE_MS) {
                System.out.println("Skipping Slink Survey Sync - still within startup grace period (" + (STARTUP_GRACE_MS / 60000) + " min).");
                return;
            }
        }

        if (cronJobMonitorService != null) {
            cronJobMonitorService.executeMonitoredJob(
                "SLINK_SURVEY_SYNC",
                "Đồng bộ danh sách khảo sát S-Link",
                "SLINK",
                this::doSyncSurveysInternal
            );
        } else {
            try {
                doSyncSurveysInternal();
            } catch (Exception e) {
                System.out.println("Error in syncSurveys: " + e.getMessage());
                e.printStackTrace();
            }
        }
    }

    private void doSyncSurveysInternal() throws Exception {
        System.out.println("Starting Slink Survey Sync...");
        int page = 1;
        int limit = 200;
        boolean hasMore = true;
        
        String cleanApiKey = slinkApiKey != null ? slinkApiKey.replace("\"", "").trim() : "";
        HttpHeaders headers = new HttpHeaders();
        headers.set("x-api-key", cleanApiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);

        while (hasMore) {
            String url = "https://gw.aisoftech.vn/ptit/slink/internal/khao-sat/page?page=" + page + "&limit=" + limit;
            ResponseEntity<byte[]> response = restTemplate.exchange(url, HttpMethod.GET, entity, byte[].class);
            String responseBody = response.getBody() != null ? new String(response.getBody(), java.nio.charset.StandardCharsets.UTF_8) : "{}";
            
            JSONObject jRes = new JSONObject(responseBody);
            if (jRes.has("success") && jRes.getBoolean("success")) {
                JSONObject data = jRes.getJSONObject("data");
                JSONArray items = data.getJSONArray("result");
                
                if (items.length() == 0) {
                    hasMore = false;
                    break;
                }
                
                for (int i = 0; i < items.length(); i++) {
                    JSONObject survey = items.getJSONObject(i);
                    updateSurveyMetadata(survey);
                }
                
                int total = data.getInt("total");
                if (page * limit >= total) {
                    hasMore = false;
                } else {
                    page++;
                }
            } else {
                hasMore = false;
            }
        }
        System.out.println("Slink Survey Sync Completed successfully.");
    }

    private void updateSurveyMetadata(JSONObject survey) {
        try {
            String id = survey.getString("_id");
            String parentId = survey.optString("khaoSatChaId", null);
            String loai = survey.optString("loai", "");
            String tieuDe = survey.optString("tieuDe", "");
            String moTa = survey.optString("moTa", null);
            boolean kichHoat = survey.optBoolean("kichHoat", true);
            String courseSemesterCode = survey.optString("maHocPhanHocKy", null);
            int maxResponses = survey.optInt("soLuotTraLoiToiDa", 1);
            boolean coCamKet = survey.optBoolean("coCamKet", false);
            
            String createdBy = null;
            if (survey.has("thongTinNguoiTao") && !survey.isNull("thongTinNguoiTao")) {
                createdBy = survey.getJSONObject("thongTinNguoiTao").optString("_id", null);
            }
            
            Timestamp createdAt = parseDate(survey.optString("createdAt"));
            Timestamp updatedAt = parseDate(survey.optString("updatedAt"));

            final String finalId = id;
            final String finalParentId = parentId;
            final String finalLoai = loai;
            final String finalTieuDe = tieuDe;
            final String finalMoTa = moTa;
            final boolean finalKichHoat = kichHoat;
            final String finalCourseSemesterCode = courseSemesterCode;
            final int finalMaxResponses = maxResponses;
            final boolean finalCoCamKet = coCamKet;
            final String finalCreatedBy = createdBy;
            final Timestamp finalCreatedAt = createdAt;
            final Timestamp finalUpdatedAt = updatedAt;

            TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
            transactionTemplate.executeWithoutResult(status -> {
                boolean exists = false;
                try {
                    jdbcTemplate.queryForObject("SELECT 1 FROM surveys WHERE id = ?", Integer.class, finalId);
                    exists = true;
                } catch (EmptyResultDataAccessException e) {}

                if (exists) {
                    String updateSql = "UPDATE surveys SET parent_id=?, survey_type=?, title=?, description=?, is_active=?, course_semester_code=?, max_responses=?, has_commitment=?, updated_at=? WHERE id=?";
                    jdbcTemplate.update(connection -> {
                        java.sql.PreparedStatement ps = connection.prepareStatement(updateSql);
                        ps.setString(1, finalParentId);
                        ps.setNString(2, finalLoai);
                        ps.setNString(3, finalTieuDe);
                        ps.setNString(4, finalMoTa);
                        ps.setBoolean(5, finalKichHoat);
                        ps.setString(6, finalCourseSemesterCode);
                        ps.setInt(7, finalMaxResponses);
                        ps.setBoolean(8, finalCoCamKet);
                        ps.setTimestamp(9, finalUpdatedAt);
                        ps.setString(10, finalId);
                        return ps;
                    });
                } else {
                    String insertSql = "INSERT INTO surveys (id, parent_id, survey_type, title, description, is_active, course_semester_code, max_responses, has_commitment, created_by, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                    jdbcTemplate.update(connection -> {
                        java.sql.PreparedStatement ps = connection.prepareStatement(insertSql);
                        ps.setString(1, finalId);
                        ps.setString(2, finalParentId);
                        ps.setNString(3, finalLoai);
                        ps.setNString(4, finalTieuDe);
                        ps.setNString(5, finalMoTa);
                        ps.setBoolean(6, finalKichHoat);
                        ps.setString(7, finalCourseSemesterCode);
                        ps.setInt(8, finalMaxResponses);
                        ps.setBoolean(9, finalCoCamKet);
                        ps.setString(10, finalCreatedBy);
                        ps.setTimestamp(11, finalCreatedAt);
                        ps.setTimestamp(12, finalUpdatedAt);
                        return ps;
                    });
                    
                    // Insert blocks
                    if (survey.has("danhSachKhoi")) {
                        JSONArray blocks = survey.getJSONArray("danhSachKhoi");
                        for (int i = 0; i < blocks.length(); i++) {
                            insertBlock(finalId, blocks.getJSONObject(i));
                        }
                    }
                }
            });
            
            // Sync campaigns for this survey (outside transaction)
            try {
                updateSurveyCampaigns(id);
            } catch (Exception ex) {
                System.out.println("Error syncing campaigns for survey " + id + ": " + ex.getMessage());
            }
        } catch (Exception e) {
            System.out.println("Error updating survey metadata " + survey.optString("_id") + ": " + e.getMessage());
            e.printStackTrace();
            if (e instanceof org.springframework.transaction.CannotCreateTransactionException || 
                e instanceof org.springframework.jdbc.CannotGetJdbcConnectionException ||
                (e.getCause() != null && e.getCause().getMessage() != null && e.getCause().getMessage().contains("closed"))) {
                throw new RuntimeException("Fatal database connection error during survey sync", e);
            }
        }
    }

    private void insertBlock(String surveyId, JSONObject block) {
        String originalId = block.getString("_id");
        String id = generateUniqueId(surveyId, originalId); // Use unique ID
        
        String tieuDe = block.optString("tieuDe", "");
        String moTa = block.optString("moTa", null);
        boolean show = block.optBoolean("show", true);
        boolean isDanhGia = block.optBoolean("isDanhGiaChuanDauRa", false);
        
        String configType = null;
        Integer configMin = null;
        Integer configMax = null;
        
        if (block.has("cauHinh") && !block.isNull("cauHinh")) {
            JSONObject cauHinh = block.getJSONObject("cauHinh");
            configType = cauHinh.optString("loai", null);
            if (cauHinh.has("gioiHanDuoiTuyenTinh")) configMin = cauHinh.getInt("gioiHanDuoiTuyenTinh");
            if (cauHinh.has("gioiHanTrenTuyenTinh")) configMax = cauHinh.getInt("gioiHanTrenTuyenTinh");
        }
        
        // Upsert logic for safety
        boolean exists = false;
        try {
            jdbcTemplate.queryForObject("SELECT 1 FROM survey_blocks WHERE id = ?", Integer.class, id);
            exists = true;
        } catch (EmptyResultDataAccessException e) {}
        final String finalId = id;
        final String finalSurveyId = surveyId;
        final String finalTieuDe = tieuDe;
        final String finalMoTa = moTa;
        final boolean finalShow = show;
        final boolean finalIsDanhGia = isDanhGia;
        final String finalConfigType = configType;
        final Integer finalConfigMin = configMin;
        final Integer finalConfigMax = configMax;

        if (!exists) {
            String sql = "INSERT INTO survey_blocks (id, survey_id, title, description, is_visible, is_clo_evaluation, config_type, config_min, config_max) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)";
            jdbcTemplate.update(connection -> {
                java.sql.PreparedStatement ps = connection.prepareStatement(sql);
                ps.setString(1, finalId);
                ps.setString(2, finalSurveyId);
                ps.setNString(3, finalTieuDe);
                ps.setNString(4, finalMoTa);
                ps.setBoolean(5, finalShow);
                ps.setBoolean(6, finalIsDanhGia);
                ps.setString(7, finalConfigType);
                if (finalConfigMin != null) ps.setInt(8, finalConfigMin); else ps.setNull(8, java.sql.Types.INTEGER);
                if (finalConfigMax != null) ps.setInt(9, finalConfigMax); else ps.setNull(9, java.sql.Types.INTEGER);
                return ps;
            });
        }
        
        if (block.has("danhSachCauHoi")) {
            JSONArray questions = block.getJSONArray("danhSachCauHoi");
            for (int i = 0; i < questions.length(); i++) {
                insertQuestion(surveyId, id, questions.getJSONObject(i)); // Pass surveyId for uniqueness
            }
        }
    }

    private void insertQuestion(String surveyId, String blockId, JSONObject q) {
        String originalId = q.getString("_id");
        String id = generateUniqueId(surveyId, originalId); // Use unique ID
        
        String loai = q.optString("loai", "");
        boolean batBuoc = q.optBoolean("batBuoc", false);
        String noiDung = q.optString("noiDungCauHoi", "");
        boolean cauTraLoiKhac = q.optBoolean("cauTraLoiKhac", false);
        boolean isLayTuDanhMuc = q.optBoolean("isLayTuDanhMuc", false);
        
        Integer minLinear = q.has("gioiHanDuoiTuyenTinh") && !q.isNull("gioiHanDuoiTuyenTinh") ? q.getInt("gioiHanDuoiTuyenTinh") : null;
        Integer maxLinear = q.has("gioiHanTrenTuyenTinh") && !q.isNull("gioiHanTrenTuyenTinh") ? q.getInt("gioiHanTrenTuyenTinh") : null;
        
        double diemMacDinh = q.optDouble("diemMacDinh", 0);
        double diem = q.optDouble("diem", 0);
        
        String createdBy = null;
        if (q.has("thongTinNguoiTao") && !q.isNull("thongTinNguoiTao")) {
            createdBy = q.getJSONObject("thongTinNguoiTao").optString("id", null);
        }
        
        boolean exists = false;
        try {
            jdbcTemplate.queryForObject("SELECT 1 FROM survey_questions WHERE id = ?", Integer.class, id);
            exists = true;
        } catch (EmptyResultDataAccessException e) {}
        final String finalId = id;
        final String finalBlockId = blockId;
        final String finalLoai = loai;
        final boolean finalBatBuoc = batBuoc;
        final String finalNoiDung = noiDung;
        final boolean finalCauTraLoiKhac = cauTraLoiKhac;
        final boolean finalIsLayTuDanhMuc = isLayTuDanhMuc;
        final Integer finalMinLinear = minLinear;
        final Integer finalMaxLinear = maxLinear;
        final double finalDiemMacDinh = diemMacDinh;
        final double finalDiem = diem;
        final String finalCreatedBy = createdBy;

        if (!exists) {
            String sql = "INSERT INTO survey_questions (id, block_id, question_type, is_required, content, has_other_option, is_from_category, linear_min, linear_max, default_score, score, created_by) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
            jdbcTemplate.update(connection -> {
                java.sql.PreparedStatement ps = connection.prepareStatement(sql);
                ps.setString(1, finalId);
                ps.setString(2, finalBlockId);
                ps.setString(3, finalLoai);
                ps.setBoolean(4, finalBatBuoc);
                ps.setNString(5, finalNoiDung);
                ps.setBoolean(6, finalCauTraLoiKhac);
                ps.setBoolean(7, finalIsLayTuDanhMuc);
                if (finalMinLinear != null) ps.setInt(8, finalMinLinear); else ps.setNull(8, java.sql.Types.INTEGER);
                if (finalMaxLinear != null) ps.setInt(9, finalMaxLinear); else ps.setNull(9, java.sql.Types.INTEGER);
                ps.setDouble(10, finalDiemMacDinh);
                ps.setDouble(11, finalDiem);
                ps.setString(12, finalCreatedBy);
                return ps;
            });
            
            if (q.has("luaChonHang") && !q.isNull("luaChonHang")) {
                JSONArray rows = q.getJSONArray("luaChonHang");
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject r = rows.getJSONObject(i);
                    String rowId = generateUniqueId(surveyId, r.getString("_id"));
                    String text = r.getString("noiDung");
                    final String finalRowId = rowId;
                    final String finalRowText = text;
                    jdbcTemplate.update(connection -> {
                        java.sql.PreparedStatement ps = connection.prepareStatement("INSERT INTO question_matrix_rows (id, question_id, content) VALUES (?, ?, ?)");
                        ps.setString(1, finalRowId);
                        ps.setString(2, finalId);
                        ps.setNString(3, finalRowText);
                        return ps;
                    });
                }
            }
            if (q.has("luaChonCot") && !q.isNull("luaChonCot")) {
                JSONArray cols = q.getJSONArray("luaChonCot");
                for (int i = 0; i < cols.length(); i++) {
                    JSONObject c = cols.getJSONObject(i);
                    String colId = generateUniqueId(surveyId, c.getString("_id"));
                    String text = c.getString("noiDung");
                    final String finalColId = colId;
                    final String finalColText = text;
                    jdbcTemplate.update(connection -> {
                        java.sql.PreparedStatement ps = connection.prepareStatement("INSERT INTO question_matrix_cols (id, question_id, content) VALUES (?, ?, ?)");
                        ps.setString(1, finalColId);
                        ps.setString(2, finalId);
                        ps.setNString(3, finalColText);
                        return ps;
                    });
                }
            }
            if (q.has("luaChon") && !q.isNull("luaChon")) {
                JSONArray opts = q.getJSONArray("luaChon");
                for (int i = 0; i < opts.length(); i++) {
                    JSONObject o = opts.getJSONObject(i);
                    String optId = generateUniqueId(surveyId, o.getString("_id"));
                    String text = o.getString("noiDung");
                    final String finalOptId = optId;
                    final String finalOptText = text;
                    jdbcTemplate.update(connection -> {
                        java.sql.PreparedStatement ps = connection.prepareStatement("INSERT INTO question_options (id, question_id, content) VALUES (?, ?, ?)");
                        ps.setString(1, finalOptId);
                        ps.setString(2, finalId);
                        ps.setNString(3, finalOptText);
                        return ps;
                    });
                }
            }
        }
    }

    // Daily detailed responses sync - disabled by default ("-"), customizable via property
    @Scheduled(cron = "${slink.survey.details-sync.cron:-}")
    public void syncOngoingSurveyDetails() {
        syncOngoingSurveyDetails(false);
    }

    public void syncOngoingSurveyDetails(boolean force) {
        if (!force) {
            if (!detailsSyncEnabled) {
                System.out.println("Skipping Slink Survey Details Sync - disabled by configuration (slink.survey.details-sync.enabled=false).");
                return;
            }
            if (System.currentTimeMillis() - appStartTime < STARTUP_GRACE_MS) {
                System.out.println("Skipping Slink Survey Details Sync - still within startup grace period (" + (STARTUP_GRACE_MS / 60000) + " min).");
                return;
            }
        }

        if (cronJobMonitorService != null) {
            cronJobMonitorService.executeMonitoredJob(
                "SLINK_SURVEY_DETAILS_SYNC",
                "Đồng bộ chi tiết câu hỏi & kết quả khảo sát S-Link",
                "SLINK",
                this::doSyncOngoingSurveyDetailsInternal
            );
        } else {
            try {
                doSyncOngoingSurveyDetailsInternal();
            } catch (Exception e) {
                System.out.println("Error in syncOngoingSurveyDetails: " + e.getMessage());
                e.printStackTrace();
            }
        }
    }

    private void doSyncOngoingSurveyDetailsInternal() throws Exception {
        System.out.println("Starting Slink Survey Details Sync...");
        int safeEndedLookback = Math.max(1, endedLookbackDays);
        int safeNoCampaignLookback = Math.max(1, noCampaignLookbackDays);

        String eligibleSql =
            "SELECT s.id, " +
            "       MAX(CASE " +
            "           WHEN sc.id IS NOT NULL " +
            "                AND sc.is_active = 1 " +
            "                AND (sc.start_time IS NULL OR sc.start_time <= GETDATE()) " +
            "                AND (sc.end_time IS NULL OR sc.end_time >= GETDATE()) " +
            "           THEN 1 ELSE 0 " +
            "       END) AS has_open_campaign, " +
            "       MAX(CASE WHEN sc.id IS NOT NULL THEN 1 ELSE 0 END) AS has_campaigns " +
            "FROM dbo.surveys s " +
            "LEFT JOIN dbo.survey_campaigns sc ON sc.survey_id = s.id " +
            "WHERE ISNULL(s.input_method, '') NOT IN ('MANUAL_EXCEL', 'EXCEL', 'EXCEL_SUMMARY') " +
            "  AND ( " +
            "      (sc.id IS NOT NULL " +
            "       AND (sc.start_time IS NULL OR sc.start_time <= GETDATE()) " +
            "       AND ( " +
            "           (sc.is_active = 1 AND (sc.end_time IS NULL OR sc.end_time >= DATEADD(DAY, -?, GETDATE()))) " +
            "           OR (sc.end_time IS NOT NULL AND sc.end_time >= DATEADD(DAY, -?, GETDATE()) AND sc.end_time <= GETDATE()) " +
            "       )) " +
            "      OR (sc.id IS NULL " +
            "          AND s.is_active = 1 " +
            "          AND (s.updated_at IS NULL OR s.updated_at >= DATEADD(DAY, -?, GETDATE()))) " +
            "  ) " +
            "GROUP BY s.id";

        List<Map<String, Object>> eligibleSurveys = jdbcTemplate.queryForList(
            eligibleSql, safeEndedLookback, safeEndedLookback, safeNoCampaignLookback
        );
        System.out.println("Found " + eligibleSurveys.size() + " eligible S-Link survey(s) to sync.");

        for (Map<String, Object> row : eligibleSurveys) {
            String surveyId = (String) row.get("id");
            if (surveyId == null || surveyId.isBlank()) continue;
            boolean hasCampaigns = row.get("has_campaigns") instanceof Number
                && ((Number) row.get("has_campaigns")).intValue() == 1;
            boolean hasOpenCampaign = row.get("has_open_campaign") instanceof Number
                && ((Number) row.get("has_open_campaign")).intValue() == 1;
            boolean allowClosedFastSkip = hasCampaigns && !hasOpenCampaign;
            syncSurveyDetailsById(surveyId, allowClosedFastSkip);
        }
        System.out.println("Slink Survey Details Sync Completed successfully.");
    }

    public int syncSurveyDetailsById(String surveyId) {
        return syncSurveyDetailsById(surveyId, false);
    }

    public int syncSurveyDetailsById(String surveyId, boolean allowClosedFastSkip) {
        System.out.println("Starting Slink Survey Details Sync for survey " + surveyId + "...");
        int totalSeen = 0;
        int insertedCount = 0;
        int updatedCount = 0;
        int skippedCount = 0;
        int remoteTotal = 0;
        boolean earlyStopped = false;

        try {
            String cleanApiKey = slinkApiKey != null ? slinkApiKey.replace("\"", "").trim() : "";
            HttpHeaders headers = new HttpHeaders();
            headers.set("x-api-key", cleanApiKey);
            HttpEntity<String> entity = new HttpEntity<>(headers);

            int page = 1;
            int limit = Math.max(1, detailsSyncPageSize);
            boolean hasMore = true;

            Map<String, Timestamp> existingUpdatedAt = null;
            Map<String, String> questionTypes = null;

            while (hasMore) {
                String url = "https://gw.aisoftech.vn/ptit/slink/internal/cau-tra-loi-khao-sat/khao-sat/" + surveyId + "/page?page=" + page + "&limit=" + limit;
                try {
                    ResponseEntity<byte[]> response = restTemplate.exchange(url, HttpMethod.GET, entity, byte[].class);
                    String responseBody = response.getBody() != null ? new String(response.getBody(), java.nio.charset.StandardCharsets.UTF_8) : "{}";
                    JSONObject jRes = new JSONObject(responseBody);
                    if (!jRes.has("success") || !jRes.getBoolean("success")) {
                        hasMore = false;
                        break;
                    }

                    JSONObject data = jRes.getJSONObject("data");
                    JSONArray items = data.getJSONArray("result");
                    int total = data.optInt("total", items.length());
                    if (page == 1) {
                        remoteTotal = total;
                    }

                    if (page == 1 && (total == 0 || items.length() == 0)) {
                        System.out.println("Slink Survey Details Sync for survey " + surveyId + ": remote total=0, skipping DB queries.");
                        return 0;
                    }

                    if (items.length() == 0) {
                        hasMore = false;
                        break;
                    }

                    if (existingUpdatedAt == null) {
                        existingUpdatedAt = loadExistingResponseUpdatedAt(surveyId);
                    }

                    List<ParsedSurveyResponse> toInsert = new ArrayList<>();
                    List<ParsedSurveyResponse> toUpdate = new ArrayList<>();
                    Set<String> seenIdsOnPage = new HashSet<>();

                    for (int i = 0; i < items.length(); i++) {
                        ParsedSurveyResponse parsed = parseSurveyResponse(items.getJSONObject(i));
                        totalSeen++;
                        if (!seenIdsOnPage.add(parsed.id)) {
                            skippedCount++;
                            continue;
                        }
                        if (!existingUpdatedAt.containsKey(parsed.id)) {
                            toInsert.add(parsed);
                        } else {
                            Timestamp dbUpdatedAt = existingUpdatedAt.get(parsed.id);
                            if (dbUpdatedAt == null || (parsed.updatedAt != null && parsed.updatedAt.after(dbUpdatedAt))) {
                                toUpdate.add(parsed);
                            } else {
                                skippedCount++;
                            }
                        }
                    }

                    if (page == 1 && allowClosedFastSkip && toInsert.isEmpty() && toUpdate.isEmpty()
                            && remoteTotal > 0 && existingUpdatedAt.size() == remoteTotal) {
                        System.out.println("Slink Survey Details Sync for closed survey " + surveyId + ": already fully synced (" + remoteTotal + " responses), stopping at page 1.");
                        earlyStopped = true;
                        hasMore = false;
                        break;
                    }

                    if (!toInsert.isEmpty() || !toUpdate.isEmpty()) {
                        if (questionTypes == null) {
                            questionTypes = loadQuestionTypes(surveyId);
                        }

                        final Map<String, String> finalQuestionTypes = questionTypes;
                        TransactionTemplate transactionTemplate = new TransactionTemplate(transactionManager);
                        transactionTemplate.executeWithoutResult(status -> {
                            batchInsertResponses(toInsert);
                            batchUpdateResponses(toUpdate);
                            batchDeleteAnswersForResponses(toUpdate);

                            List<Object[]> allAnswers = new ArrayList<>();
                            for (ParsedSurveyResponse r : toInsert) {
                                collectAnswerParams(surveyId, r.id, r.answers, finalQuestionTypes, allAnswers);
                            }
                            for (ParsedSurveyResponse r : toUpdate) {
                                collectAnswerParams(surveyId, r.id, r.answers, finalQuestionTypes, allAnswers);
                            }
                            batchInsertAnswers(allAnswers);
                        });

                        for (ParsedSurveyResponse r : toInsert) {
                            existingUpdatedAt.put(r.id, r.updatedAt);
                        }
                        for (ParsedSurveyResponse r : toUpdate) {
                            existingUpdatedAt.put(r.id, r.updatedAt);
                        }
                        insertedCount += toInsert.size();
                        updatedCount += toUpdate.size();
                    }

                    if (page * limit >= total) {
                        hasMore = false;
                    } else {
                        page++;
                        if (detailsSyncPageDelayMs > 0) {
                            try {
                                Thread.sleep(detailsSyncPageDelayMs);
                            } catch (InterruptedException ie) {
                                Thread.currentThread().interrupt();
                                hasMore = false;
                            }
                        }
                    }
                } catch (Exception ex) {
                    if (isFatalDbConnectionError(ex)) {
                        throw new RuntimeException("Fatal database connection error during survey sync", ex);
                    }
                    System.out.println("Error syncing details for survey " + surveyId + ": " + ex.getMessage());
                    hasMore = false;
                }
            }

            int resultCount = earlyStopped ? remoteTotal : totalSeen;
            System.out.println("Slink Survey Details Sync for survey " + surveyId + " completed. "
                + "fetched=" + totalSeen + ", inserted=" + insertedCount + ", updated=" + updatedCount
                + ", skipped=" + skippedCount + ", earlyStopped=" + earlyStopped);
            return resultCount;
        } catch (Exception e) {
            if (isFatalDbConnectionError(e)) {
                throw (e instanceof RuntimeException) ? (RuntimeException) e : new RuntimeException("Fatal database connection error during survey sync", e);
            }
            System.out.println("Error in syncSurveyDetailsById: " + e.getMessage());
            e.printStackTrace();
            return earlyStopped ? remoteTotal : totalSeen;
        }
    }

    private boolean isFatalDbConnectionError(Throwable ex) {
        if (ex == null) return false;
        if (ex instanceof org.springframework.transaction.CannotCreateTransactionException
                || ex instanceof org.springframework.jdbc.CannotGetJdbcConnectionException) {
            return true;
        }
        String msg = ex.getMessage();
        if (msg != null && msg.contains("Fatal database connection error")) {
            return true;
        }
        Throwable cause = ex.getCause();
        while (cause != null) {
            if (cause instanceof org.springframework.transaction.CannotCreateTransactionException
                    || cause instanceof org.springframework.jdbc.CannotGetJdbcConnectionException) {
                return true;
            }
            String causeMsg = cause.getMessage();
            if (causeMsg != null && causeMsg.contains("closed")) {
                return true;
            }
            cause = cause.getCause();
        }
        return false;
    }

    private static final class ParsedSurveyResponse {
        final String id;
        final String surveyId;
        final String userCode;
        final String fullName;
        final String role;
        final String classCode;
        final String campaignId;
        final boolean answered;
        final Timestamp startedAt;
        final Timestamp createdAt;
        final Timestamp updatedAt;
        final JSONArray answers;

        ParsedSurveyResponse(String id, String surveyId, String userCode, String fullName, String role,
                             String classCode, String campaignId, boolean answered,
                             Timestamp startedAt, Timestamp createdAt, Timestamp updatedAt, JSONArray answers) {
            this.id = id;
            this.surveyId = surveyId;
            this.userCode = userCode;
            this.fullName = fullName;
            this.role = role;
            this.classCode = classCode;
            this.campaignId = campaignId;
            this.answered = answered;
            this.startedAt = startedAt;
            this.createdAt = createdAt;
            this.updatedAt = updatedAt;
            this.answers = answers;
        }
    }

    private ParsedSurveyResponse parseSurveyResponse(JSONObject res) {
        String id = res.getString("_id");
        String surveyId = res.getString("idKhaoSat");
        String hoTen = res.optString("hoTen", null);
        String userCode = res.optString("userCode", null);
        if (userCode == null || userCode.trim().isEmpty()) {
            userCode = res.optString("userId", null);
        }
        String role = res.optString("vaiTro", null);
        String classCode = res.optString("maLop", null);
        String campaignId = res.optString("idDot", null);

        boolean answered = res.optBoolean("answered", false);
        JSONArray answers = res.optJSONArray("danhSachTraLoi");
        if (!answered) {
            if (res.optBoolean("saved", false)) {
                answered = true;
            } else if (answers != null && answers.length() > 0) {
                answered = true;
            }
        }

        Timestamp startedAt = parseDate(res.optString("startedAt"));
        Timestamp createdAt = parseDate(res.optString("createdAt"));
        Timestamp updatedAt = parseDate(res.optString("updatedAt"));

        return new ParsedSurveyResponse(id, surveyId, userCode, hoTen, role, classCode, campaignId,
                answered, startedAt, createdAt, updatedAt, answers);
    }

    private Map<String, Timestamp> loadExistingResponseUpdatedAt(String surveyId) {
        Map<String, Timestamp> map = new HashMap<>();
        jdbcTemplate.query(
            "SELECT id, updated_at FROM dbo.survey_responses WHERE survey_id = ?",
            rs -> {
                map.put(rs.getString("id"), rs.getTimestamp("updated_at"));
            },
            surveyId
        );
        return map;
    }

    private Map<String, String> loadQuestionTypes(String surveyId) {
        Map<String, String> qTypes = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT q.id, q.question_type FROM survey_questions q JOIN survey_blocks b ON q.block_id = b.id WHERE b.survey_id = ?",
                surveyId
            );
            for (Map<String, Object> r : rows) {
                qTypes.put((String) r.get("id"), (String) r.get("question_type"));
            }
        } catch (Exception ignored) {}
        return qTypes;
    }

    private void batchInsertResponses(List<ParsedSurveyResponse> toInsert) {
        if (toInsert.isEmpty()) return;
        String insertSql = "INSERT INTO survey_responses (id, survey_id, user_code, full_name, role, class_code, is_answered, started_at, created_at, updated_at, campaign_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        for (int start = 0; start < toInsert.size(); start += DB_BATCH_SIZE) {
            int end = Math.min(start + DB_BATCH_SIZE, toInsert.size());
            List<ParsedSurveyResponse> chunk = toInsert.subList(start, end);
            jdbcTemplate.batchUpdate(insertSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    ParsedSurveyResponse r = chunk.get(i);
                    ps.setString(1, r.id);
                    ps.setString(2, r.surveyId);
                    ps.setString(3, r.userCode);
                    ps.setNString(4, r.fullName);
                    ps.setNString(5, r.role);
                    ps.setString(6, r.classCode);
                    ps.setBoolean(7, r.answered);
                    ps.setTimestamp(8, r.startedAt);
                    ps.setTimestamp(9, r.createdAt);
                    ps.setTimestamp(10, r.updatedAt);
                    ps.setString(11, r.campaignId);
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            });
        }
    }

    private void batchUpdateResponses(List<ParsedSurveyResponse> toUpdate) {
        if (toUpdate.isEmpty()) return;
        String updateSql = "UPDATE survey_responses SET is_answered=?, updated_at=?, campaign_id=COALESCE(?, campaign_id) WHERE id=CAST(? AS VARCHAR(100))";
        for (int start = 0; start < toUpdate.size(); start += DB_BATCH_SIZE) {
            int end = Math.min(start + DB_BATCH_SIZE, toUpdate.size());
            List<ParsedSurveyResponse> chunk = toUpdate.subList(start, end);
            jdbcTemplate.batchUpdate(updateSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    ParsedSurveyResponse r = chunk.get(i);
                    ps.setBoolean(1, r.answered);
                    ps.setTimestamp(2, r.updatedAt);
                    ps.setString(3, r.campaignId);
                    ps.setString(4, r.id);
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            });
        }
    }

    private void batchDeleteAnswersForResponses(List<ParsedSurveyResponse> toUpdate) {
        if (toUpdate.isEmpty()) return;
        String deleteSql = "DELETE FROM survey_response_answers WHERE response_id = CAST(? AS VARCHAR(100))";
        for (int start = 0; start < toUpdate.size(); start += DB_BATCH_SIZE) {
            int end = Math.min(start + DB_BATCH_SIZE, toUpdate.size());
            List<ParsedSurveyResponse> chunk = toUpdate.subList(start, end);
            jdbcTemplate.batchUpdate(deleteSql, new BatchPreparedStatementSetter() {
                @Override
                public void setValues(PreparedStatement ps, int i) throws SQLException {
                    ps.setString(1, chunk.get(i).id);
                }

                @Override
                public int getBatchSize() {
                    return chunk.size();
                }
            });
        }
    }

    private void collectAnswerParams(String surveyId, String responseId, JSONArray answers,
                                     Map<String, String> qTypes, List<Object[]> batchParams) {
        if (answers == null || answers.length() == 0) return;

        for (int i = 0; i < answers.length(); i++) {
            JSONObject ans = answers.getJSONObject(i);
            String ansId = ans.optString("_id", java.util.UUID.randomUUID().toString());
            String originalQId = ans.getString("idCauHoi");
            String qId = generateUniqueId(surveyId, originalQId);
            String traLoiKhac = ans.optString("traLoiKhac", null);
            String traLoiText = ans.optString("traLoiText", null);

            JSONArray listLuaChon = ans.optJSONArray("listLuaChon");
            JSONArray listLuaChonBang = ans.optJSONArray("listLuaChonBang");

            String qType = qTypes.get(qId);
            boolean isTextType = "Text".equalsIgnoreCase(qType) || "Paragraph".equalsIgnoreCase(qType);

            String choicesStr = null;
            if (listLuaChon != null && listLuaChon.length() > 0) {
                choicesStr = listLuaChon.toString();
            } else if (listLuaChonBang != null && listLuaChonBang.length() > 0) {
                choicesStr = listLuaChonBang.toString();
            } else if (!isTextType && traLoiText != null && !traLoiText.trim().isEmpty()) {
                choicesStr = new JSONArray().put(traLoiText.trim()).toString();
            }

            if (traLoiKhac == null && traLoiText != null && !traLoiText.trim().isEmpty()) {
                traLoiKhac = traLoiText.trim();
            }

            batchParams.add(new Object[]{ansId, responseId, qId, choicesStr, traLoiKhac});
        }
    }

    private void batchInsertAnswers(List<Object[]> batchParams) {
        if (batchParams.isEmpty()) return;
        String sql = "INSERT INTO survey_response_answers (id, response_id, question_id, choices, other_answer) VALUES (?, ?, ?, ?, ?)";
        for (int start = 0; start < batchParams.size(); start += DB_BATCH_SIZE) {
            int end = Math.min(start + DB_BATCH_SIZE, batchParams.size());
            jdbcTemplate.batchUpdate(sql, batchParams.subList(start, end));
        }
    }

    private void updateSurveyCampaigns(String surveyId) {
        try {
            String cleanApiKey = slinkApiKey != null ? slinkApiKey.replace("\"", "").trim() : "";
            HttpHeaders headers = new HttpHeaders();
            headers.set("x-api-key", cleanApiKey);
            HttpEntity<String> entity = new HttpEntity<>(headers);

            int page = 1;
            int limit = 100;
            boolean hasMore = true;

            while (hasMore) {
                String url = "https://gw.aisoftech.vn/ptit/slink/internal/dot-khao-sat/khao-sat/" + surveyId + "/page?page=" + page + "&limit=" + limit;
                ResponseEntity<byte[]> response = restTemplate.exchange(url, HttpMethod.GET, entity, byte[].class);
                String responseBody = response.getBody() != null ? new String(response.getBody(), java.nio.charset.StandardCharsets.UTF_8) : "{}";
                
                JSONObject jRes = new JSONObject(responseBody);
                if (jRes.has("success") && jRes.getBoolean("success")) {
                    JSONObject data = jRes.getJSONObject("data");
                    JSONArray items = data.getJSONArray("result");
                    
                    if (items.length() == 0) {
                        hasMore = false;
                        break;
                    }
                    
                    for (int i = 0; i < items.length(); i++) {
                        JSONObject campaign = items.getJSONObject(i);
                        saveOrUpdateCampaign(surveyId, campaign);
                    }
                    
                    int total = data.getInt("total");
                    if (page * limit >= total) {
                        hasMore = false;
                    } else {
                        page++;
                    }
                } else {
                    hasMore = false;
                }
            }
        } catch (Exception e) {
            System.out.println("Error in updateSurveyCampaigns for survey " + surveyId + ": " + e.getMessage());
            e.printStackTrace();
        }
    }

    private void saveOrUpdateCampaign(String surveyId, JSONObject campaign) {
        try {
            String id = campaign.getString("_id");
            String title = campaign.optString("ten", null);
            String semesterCode = campaign.optString("maHocKy", null);
            String semesterName = campaign.optString("tenHocKy", null);
            
            Timestamp startTime = parseDate(campaign.optString("thoiGianBatDau"));
            Timestamp endTime = parseDate(campaign.optString("thoiGianKetThuc"));
            
            int maxResponses = campaign.optInt("soLanTraLoiToiDa", 1);
            boolean isActive = campaign.optBoolean("kichHoat", false);
            
            Timestamp createdAt = parseDate(campaign.optString("createdAt"));
            Timestamp updatedAt = parseDate(campaign.optString("updatedAt"));
            
            boolean exists = false;
            try {
                jdbcTemplate.queryForObject("SELECT 1 FROM survey_campaigns WHERE id = ?", Integer.class, id);
                exists = true;
            } catch (EmptyResultDataAccessException e) {}
            
            final String finalId = id;
            final String finalSurveyId = surveyId;
            final String finalTitle = title;
            final String finalSemesterCode = semesterCode;
            final String finalSemesterName = semesterName;
            final Timestamp finalStartTime = startTime;
            final Timestamp finalEndTime = endTime;
            final int finalMaxResponses = maxResponses;
            final boolean finalIsActive = isActive;
            final Timestamp finalCreatedAt = createdAt;
            final Timestamp finalUpdatedAt = updatedAt;

            if (exists) {
                String updateSql = "UPDATE survey_campaigns SET survey_id=?, title=?, semester_code=?, semester_name=?, start_time=?, end_time=?, max_responses=?, is_active=?, updated_at=? WHERE id=?";
                jdbcTemplate.update(connection -> {
                    java.sql.PreparedStatement ps = connection.prepareStatement(updateSql);
                    ps.setString(1, finalSurveyId);
                    ps.setNString(2, finalTitle);
                    ps.setString(3, finalSemesterCode);
                    ps.setNString(4, finalSemesterName);
                    ps.setTimestamp(5, finalStartTime);
                    ps.setTimestamp(6, finalEndTime);
                    ps.setInt(7, finalMaxResponses);
                    ps.setBoolean(8, finalIsActive);
                    ps.setTimestamp(9, finalUpdatedAt);
                    ps.setString(10, finalId);
                    return ps;
                });
            } else {
                String insertSql = "INSERT INTO survey_campaigns (id, survey_id, title, semester_code, semester_name, start_time, end_time, max_responses, is_active, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
                jdbcTemplate.update(connection -> {
                    java.sql.PreparedStatement ps = connection.prepareStatement(insertSql);
                    ps.setString(1, finalId);
                    ps.setString(2, finalSurveyId);
                    ps.setNString(3, finalTitle);
                    ps.setString(4, finalSemesterCode);
                    ps.setNString(5, finalSemesterName);
                    ps.setTimestamp(6, finalStartTime);
                    ps.setTimestamp(7, finalEndTime);
                    ps.setInt(8, finalMaxResponses);
                    ps.setBoolean(9, finalIsActive);
                    ps.setTimestamp(10, finalCreatedAt);
                    ps.setTimestamp(11, finalUpdatedAt);
                    return ps;
                });
            }
        } catch (Exception e) {
            System.out.println("Error saving/updating campaign: " + e.getMessage());
            e.printStackTrace();
        }
    }

    private Timestamp parseDate(String dateStr) {
        if (dateStr == null || dateStr.isEmpty() || dateStr.equals("null")) return null;
        try {
            Instant instant = Instant.parse(dateStr);
            return Timestamp.from(instant);
        } catch (Exception e) {
            return null;
        }
    }
}
