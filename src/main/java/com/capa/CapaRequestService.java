package com.capa;

import java.sql.Types;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.SqlParameterValue;
import org.springframework.stereotype.Service;
import com.notification.NotificationExtend;

/**
 * CapaRequestService — SQL Server persistence for Tiền CAPA (dbo.capa_requests),
 * supporting manual problem reports and automated system triggers (SYSTEM_KPI,
 * SYSTEM_SURVEY, SYSTEM_COURSE_RISK, SYSTEM_AI_COMMENT).
 */
@Service
public class CapaRequestService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private NotificationExtend notificationExtend;

    private static Object nv(String val) {
        return val == null ? null : new SqlParameterValue(Types.NVARCHAR, val);
    }

    public JSONArray listRequests(String targetDepartment, String status, String sourceType, String priority, String keyword) {
        StringBuilder sql = new StringBuilder(
            "SELECT r.request_id, r.request_code, r.title, r.category_id, r.category_name, " +
            "       r.priority, r.target_department, r.target_department_id, " +
            "       r.description, r.reporter_suggestion, r.source_type, " +
            "       r.created_by_user_id, r.reporter_name, r.reporter_email, r.reporter_role, " +
            "       r.status, r.rejection_reason, r.forwarded_to_dept, r.forwarding_note, " +
            "       r.capa_id, r.capa_code, " +
            "       CONVERT(VARCHAR(10), r.converted_at, 103) AS converted_at, r.converted_by, " +
            "       CONVERT(VARCHAR(10), r.created_at, 103) AS created_at, " +
            "       CONVERT(VARCHAR(19), r.created_at, 120) AS created_at_iso, " +
            "       CONVERT(VARCHAR(19), r.updated_at, 120) AS updated_at " +
            "FROM dbo.capa_requests r " +
            "WHERE 1 = 1 "
        );

        List<Object> params = new ArrayList<>();
        if (targetDepartment != null && !targetDepartment.isBlank() && !"all".equalsIgnoreCase(targetDepartment)) {
            sql.append("AND r.target_department = ? ");
            params.add(nv(targetDepartment.trim()));
        }
        if (status != null && !status.isBlank() && !"all".equalsIgnoreCase(status)) {
            sql.append("AND r.status = ? ");
            params.add(status.trim());
        }
        if (sourceType != null && !sourceType.isBlank() && !"all".equalsIgnoreCase(sourceType)) {
            sql.append("AND r.source_type = ? ");
            params.add(sourceType.trim());
        }
        if (priority != null && !priority.isBlank() && !"all".equalsIgnoreCase(priority)) {
            sql.append("AND r.priority = ? ");
            params.add(priority.trim());
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append("AND (r.title LIKE ? OR r.request_code LIKE ? OR r.description LIKE ? OR r.reporter_name LIKE ?) ");
            String kw = "%" + keyword.trim() + "%";
            params.add(nv(kw));
            params.add(nv(kw));
            params.add(nv(kw));
            params.add(nv(kw));
        }
        sql.append("ORDER BY r.created_at DESC, r.request_id DESC");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
        JSONArray result = new JSONArray();
        for (Map<String, Object> row : rows) {
            JSONObject obj = mapRowToJson(row);
            int reqId = ((Number) row.get("request_id")).intValue();
            obj.put("history", getRequestHistory(reqId));
            obj.put("attachments", getRequestAttachments(reqId));
            result.put(obj);
        }
        return result;
    }

    public JSONObject getRequestById(int requestId) {
        String sql =
            "SELECT r.request_id, r.request_code, r.title, r.category_id, r.category_name, " +
            "       r.priority, r.target_department, r.target_department_id, " +
            "       r.description, r.reporter_suggestion, r.source_type, " +
            "       r.created_by_user_id, r.reporter_name, r.reporter_email, r.reporter_role, " +
            "       r.status, r.rejection_reason, r.forwarded_to_dept, r.forwarding_note, " +
            "       r.capa_id, r.capa_code, " +
            "       CONVERT(VARCHAR(10), r.converted_at, 103) AS converted_at, r.converted_by, " +
            "       CONVERT(VARCHAR(10), r.created_at, 103) AS created_at, " +
            "       CONVERT(VARCHAR(19), r.created_at, 120) AS created_at_iso, " +
            "       CONVERT(VARCHAR(19), r.updated_at, 120) AS updated_at " +
            "FROM dbo.capa_requests r WHERE r.request_id = ?";
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, requestId);
        if (rows.isEmpty()) return null;
        JSONObject obj = mapRowToJson(rows.get(0));
        obj.put("history", getRequestHistory(requestId));
        obj.put("attachments", getRequestAttachments(requestId));
        return obj;
    }

    public String findOpenRequestCodeBySourceRef(String sourceRef) {
        if (sourceRef == null || sourceRef.isBlank()) return null;
        try {
            List<String> list = jdbcTemplate.queryForList(
                "SELECT TOP 1 request_code FROM dbo.capa_requests " +
                "WHERE source_ref = ? AND status IN ('SUBMITTED', 'IN_REVIEW', 'FORWARDED') " +
                "ORDER BY created_at DESC",
                String.class, nv(sourceRef.trim())
            );
            return list.isEmpty() ? null : list.get(0);
        } catch (Exception e) {
            return null;
        }
    }

    public JSONObject createRequest(
            String title,
            String categoryName,
            String priority,
            String targetDepartment,
            String description,
            String reporterSuggestion,
            String sourceType,
            String sourceRef,
            String reporterName,
            String reporterEmail,
            String reporterRole,
            String historyNote
    ) {
        String requestCode = generateRequestCode();
        String finalPriority = (priority != null && !priority.isBlank()) ? priority.trim().toUpperCase() : "MEDIUM";
        String finalSourceType = (sourceType != null && !sourceType.isBlank()) ? sourceType.trim().toUpperCase() : "USER_MANUAL";
        String finalDept = (targetDepartment != null && !targetDepartment.isBlank()) ? targetDepartment.trim() : "Ban ĐBCL & TTKT";
        String finalCategory = (categoryName != null && !categoryName.isBlank()) ? categoryName.trim() : "Đào tạo & Giảng dạy";
        String finalReporter = (reporterName != null && !reporterName.isBlank()) ? reporterName.trim() : "Hệ thống ĐBCL Tự động (QA-IMS Engine)";

        Integer newId;
        try {
            String sql =
                "INSERT INTO dbo.capa_requests " +
                "(request_code, title, category_name, priority, target_department, description, reporter_suggestion, " +
                " source_type, source_ref, reporter_name, reporter_email, reporter_role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SUBMITTED', GETDATE(), GETDATE()); " +
                "SELECT CAST(SCOPE_IDENTITY() AS INT);";

            newId = jdbcTemplate.queryForObject(
                sql,
                Integer.class,
                requestCode,
                nv(title),
                nv(finalCategory),
                finalPriority,
                nv(finalDept),
                nv(description),
                nv(reporterSuggestion),
                finalSourceType,
                nv(sourceRef),
                nv(finalReporter),
                reporterEmail != null ? reporterEmail : "system@ptit.edu.vn",
                nv(reporterRole != null ? reporterRole : "Hệ thống tự động")
            );
        } catch (Exception ex) {
            // Fallback if source_ref column has not been added yet
            String sqlNoRef =
                "INSERT INTO dbo.capa_requests " +
                "(request_code, title, category_name, priority, target_department, description, reporter_suggestion, " +
                " source_type, reporter_name, reporter_email, reporter_role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'SUBMITTED', GETDATE(), GETDATE()); " +
                "SELECT CAST(SCOPE_IDENTITY() AS INT);";
            newId = jdbcTemplate.queryForObject(
                sqlNoRef,
                Integer.class,
                requestCode,
                nv(title),
                nv(finalCategory),
                finalPriority,
                nv(finalDept),
                nv(description),
                nv(reporterSuggestion),
                finalSourceType,
                nv(finalReporter),
                reporterEmail != null ? reporterEmail : "system@ptit.edu.vn",
                nv(reporterRole != null ? reporterRole : "Hệ thống tự động")
            );
        }

        if (newId != null && newId > 0) {
            String actionLabel = "USER_MANUAL".equalsIgnoreCase(finalSourceType)
                    ? "Gửi báo cáo sự cố"
                    : "Tự động kích hoạt phản ánh";
            addHistory(newId, "SUBMIT", actionLabel, null, finalDept, finalReporter,
                    reporterRole != null ? reporterRole : "Hệ thống",
                    historyNote != null ? historyNote : ("Gửi phản ánh tới " + finalDept));

            try {
                if (notificationExtend != null) {
                    String severity = ("CRITICAL".equals(finalPriority) || "HIGH".equals(finalPriority)) ? "danger" : "warning";
                    notificationExtend.dispatchNotification(
                        "CAPA_REQUEST_CREATED",
                        "CAPA",
                        severity,
                        "Tiền CAPA mới (" + requestCode + "): " + title,
                        "Đơn vị " + finalDept + " vừa tiếp nhận phản ánh " + requestCode + " (Mức độ: " + finalPriority + ").",
                        "TRUONG_DON_VI",
                        null,
                        "CAPA_REQUEST",
                        requestCode,
                        "/capa?tab=dept_inbox&rq=" + requestCode,
                        finalReporter,
                        null
                    );
                }
            } catch (Exception ignored) {}

            return getRequestById(newId);
        }
        return null;
    }

    public boolean acknowledgeRequest(int requestId, String actorName, String actorRole) {
        int rows = jdbcTemplate.update(
            "UPDATE dbo.capa_requests SET status = 'IN_REVIEW', updated_at = GETDATE() " +
            "WHERE request_id = ? AND status = 'SUBMITTED'",
            requestId
        );
        if (rows > 0) {
            addHistory(requestId, "ACKNOWLEDGE", "Xác nhận tiếp nhận", null, null,
                    actorName != null ? actorName : "Trưởng đơn vị",
                    actorRole != null ? actorRole : "Lãnh đạo đơn vị",
                    "Đơn vị xác nhận đã tiếp nhận và đang xem xét phản ánh.");
        }
        return rows > 0;
    }

    public boolean rejectRequest(int requestId, String reason, String actorName, String actorRole) {
        int rows = jdbcTemplate.update(
            "UPDATE dbo.capa_requests SET status = 'REJECTED', rejection_reason = ?, updated_at = GETDATE() " +
            "WHERE request_id = ?",
            nv(reason), requestId
        );
        if (rows > 0) {
            addHistory(requestId, "REJECT", "Từ chối tiếp nhận", null, null,
                    actorName != null ? actorName : "Trưởng đơn vị",
                    actorRole != null ? actorRole : "Lãnh đạo đơn vị",
                    reason);
        }
        return rows > 0;
    }

    public boolean forwardRequest(int requestId, String targetDept, String note, String actorName, String actorRole) {
        JSONObject existing = getRequestById(requestId);
        if (existing == null) return false;
        String oldDept = existing.optString("target_department", "");

        int rows = jdbcTemplate.update(
            "UPDATE dbo.capa_requests SET status = 'SUBMITTED', target_department = ?, forwarded_to_dept = ?, forwarding_note = ?, updated_at = GETDATE() " +
            "WHERE request_id = ?",
            nv(targetDept), nv(targetDept), nv(note), requestId
        );
        if (rows > 0) {
            addHistory(requestId, "FORWARD", "Chuyển tiếp đơn vị", oldDept, targetDept,
                    actorName != null ? actorName : "Trưởng đơn vị",
                    actorRole != null ? actorRole : "Lãnh đạo đơn vị",
                    "Chuyển từ " + oldDept + " sang " + targetDept + (note != null && !note.isBlank() ? ". Ghi chú: " + note : ""));
        }
        return rows > 0;
    }

    public int linkRequestsToCapa(List<Integer> requestIds, Integer capaId, String capaCode, String actorName, String actorRole) {
        int updated = 0;
        for (Integer reqId : requestIds) {
            if (reqId == null || reqId <= 0) continue;
            int rows = jdbcTemplate.update(
                "UPDATE dbo.capa_requests SET status = 'CONVERTED_TO_CAPA', capa_id = ?, capa_code = ?, " +
                "converted_at = GETDATE(), converted_by = ?, updated_at = GETDATE() WHERE request_id = ?",
                capaId, capaCode, nv(actorName != null ? actorName : "Đơn vị xử lý"), reqId
            );
            if (rows > 0) {
                updated++;
                try {
                    jdbcTemplate.update(
                        "IF NOT EXISTS (SELECT 1 FROM dbo.capa_request_links WHERE capa_code = ? AND request_id = ?) " +
                        "INSERT INTO dbo.capa_request_links (capa_id, capa_code, request_id, linked_by) VALUES (?, ?, ?, ?)",
                        capaCode, reqId, capaId, capaCode, reqId, nv(actorName)
                    );
                } catch (Exception ignored) {}
                addHistory(reqId, "CONVERT_CAPA", "Nâng cấp thành CAPA", null, null,
                        actorName != null ? actorName : "Đơn vị xử lý",
                        actorRole != null ? actorRole : "Lãnh đạo đơn vị",
                        "Liên kết / chuyển đổi sang hồ sơ CAPA mã " + capaCode);
            }
        }
        return updated;
    }

    public JSONArray listCategories() {
        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT category_id, category_code, category_name, description, icon, sort_order " +
            "FROM dbo.capa_request_categories WHERE is_active = 1 ORDER BY sort_order ASC"
        );
        JSONArray arr = new JSONArray();
        for (Map<String, Object> r : rows) {
            JSONObject obj = new JSONObject();
            obj.put("id", r.get("category_code"));
            obj.put("category_id", r.get("category_id"));
            obj.put("category_code", r.get("category_code"));
            obj.put("name", r.get("category_name"));
            obj.put("desc", r.get("description") != null ? r.get("description") : "");
            obj.put("icon", r.get("icon") != null ? r.get("icon") : "tag");
            arr.put(obj);
        }
        return arr;
    }

    private void addHistory(int requestId, String actionType, String actionLabel,
                            String fromDept, String toDept, String actorName, String actorRole, String note) {
        try {
            jdbcTemplate.update(
                "INSERT INTO dbo.capa_request_history (request_id, action_type, action_label, from_dept, to_dept, actor_name, actor_role, note, created_at) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?, ?, GETDATE())",
                requestId, actionType, nv(actionLabel), nv(fromDept), nv(toDept), nv(actorName), nv(actorRole), nv(note)
            );
        } catch (Exception ignored) {}
    }

    private JSONArray getRequestHistory(int requestId) {
        JSONArray arr = new JSONArray();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT history_id, action_type, action_label, from_dept, to_dept, actor_name, actor_role, note, " +
                "       CONVERT(VARCHAR(10), created_at, 103) + ' ' + CONVERT(VARCHAR(5), created_at, 108) AS date_str " +
                "FROM dbo.capa_request_history WHERE request_id = ? ORDER BY created_at ASC, history_id ASC",
                requestId
            );
            for (Map<String, Object> r : rows) {
                JSONObject h = new JSONObject();
                h.put("id", "rh-" + r.get("history_id"));
                h.put("action_type", r.get("action_type"));
                h.put("action_label", r.get("action_label"));
                h.put("from_dept", r.get("from_dept") != null ? r.get("from_dept") : JSONObject.NULL);
                h.put("to_dept", r.get("to_dept") != null ? r.get("to_dept") : JSONObject.NULL);
                h.put("actor_name", r.get("actor_name"));
                h.put("actor_role", r.get("actor_role") != null ? r.get("actor_role") : "");
                h.put("date", r.get("date_str"));
                h.put("note", r.get("note") != null ? r.get("note") : "");
                arr.put(h);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private JSONArray getRequestAttachments(int requestId) {
        JSONArray arr = new JSONArray();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                "SELECT attachment_id, file_name, file_path, file_size, file_type " +
                "FROM dbo.capa_request_attachments WHERE request_id = ?",
                requestId
            );
            for (Map<String, Object> r : rows) {
                JSONObject a = new JSONObject();
                a.put("id", r.get("attachment_id"));
                a.put("name", r.get("file_name"));
                a.put("url", r.get("file_path"));
                long bytes = r.get("file_size") != null ? ((Number) r.get("file_size")).longValue() : 0L;
                a.put("size", String.format("%.2f MB", bytes / (1024.0 * 1024.0)));
                a.put("type", r.get("file_type") != null ? r.get("file_type") : "");
                arr.put(a);
            }
        } catch (Exception ignored) {}
        return arr;
    }

    private JSONObject mapRowToJson(Map<String, Object> row) {
        JSONObject obj = new JSONObject();
        obj.put("id", row.get("request_id"));
        obj.put("request_id", row.get("request_id"));
        obj.put("request_code", row.get("request_code"));
        obj.put("title", row.get("title"));
        obj.put("category_id", row.get("category_id") != null ? row.get("category_id") : JSONObject.NULL);
        obj.put("category_name", row.get("category_name") != null ? row.get("category_name") : "Khác");
        obj.put("priority", row.get("priority") != null ? row.get("priority") : "MEDIUM");
        obj.put("target_department", row.get("target_department") != null ? row.get("target_department") : "");
        obj.put("description", row.get("description") != null ? row.get("description") : "");
        obj.put("reporter_suggestion", row.get("reporter_suggestion") != null ? row.get("reporter_suggestion") : JSONObject.NULL);
        obj.put("source_type", row.get("source_type") != null ? row.get("source_type") : "USER_MANUAL");
        obj.put("reporter_name", row.get("reporter_name") != null ? row.get("reporter_name") : "");
        obj.put("reporter_email", row.get("reporter_email") != null ? row.get("reporter_email") : "");
        obj.put("reporter_role", row.get("reporter_role") != null ? row.get("reporter_role") : "");
        obj.put("status", row.get("status") != null ? row.get("status") : "SUBMITTED");
        obj.put("rejection_reason", row.get("rejection_reason") != null ? row.get("rejection_reason") : JSONObject.NULL);
        obj.put("forwarded_to_dept", row.get("forwarded_to_dept") != null ? row.get("forwarded_to_dept") : JSONObject.NULL);
        obj.put("forwarding_note", row.get("forwarding_note") != null ? row.get("forwarding_note") : JSONObject.NULL);
        obj.put("capa_id", row.get("capa_id") != null ? row.get("capa_id") : JSONObject.NULL);
        obj.put("capa_code", row.get("capa_code") != null ? row.get("capa_code") : JSONObject.NULL);
        obj.put("converted_at", row.get("converted_at") != null ? row.get("converted_at") : JSONObject.NULL);
        obj.put("converted_by", row.get("converted_by") != null ? row.get("converted_by") : JSONObject.NULL);
        obj.put("created_at", row.get("created_at") != null ? row.get("created_at") : "");
        obj.put("received_at", row.get("created_at") != null ? row.get("created_at") : "");
        obj.put("is_acknowledged", !"SUBMITTED".equalsIgnoreCase(String.valueOf(row.get("status"))));
        obj.put("forwarding_chain", new JSONArray());
        return obj;
    }

    private String generateRequestCode() {
        String yy = LocalDate.now().format(DateTimeFormatter.ofPattern("yy"));
        String prefix = "RQ-" + yy + "-";
        Integer maxSeq = 0;
        try {
            maxSeq = jdbcTemplate.queryForObject(
                "SELECT ISNULL(MAX(TRY_CAST(RIGHT(request_code, 4) AS INT)), 0) FROM dbo.capa_requests WHERE request_code LIKE ?",
                Integer.class, prefix + "%"
            );
        } catch (Exception e) {
            maxSeq = 0;
        }
        int next = (maxSeq != null ? maxSeq : 0) + 1;
        return String.format("%s%04d", prefix, next);
    }
}
