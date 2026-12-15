package com.capa;

import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import com.capa.dto.CapaDto;

/**
 * CapaRequestController — REST API for Tiền CAPA / Problem Reports (/capa/requests).
 */
@RestController
@RequestMapping("/capa/requests")
public class CapaRequestController {

    @Autowired
    private CapaRequestService capaRequestService;

    @Autowired
    private CapaExtend capaExtend;

    @GetMapping("")
    public String listRequests(
            @RequestParam(name = "department", required = false) String department,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "sourceType", required = false) String sourceType,
            @RequestParam(name = "priority", required = false) String priority,
            @RequestParam(name = "keyword", required = false) String keyword) {
        JSONObject jout = new JSONObject();
        try {
            JSONArray data = capaRequestService.listRequests(department, status, sourceType, priority, keyword);
            jout.put("code", 200);
            jout.put("description", "Thành công");
            jout.put("data", data);
            jout.put("total", data.length());
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @GetMapping("/categories")
    public String listCategories() {
        JSONObject jout = new JSONObject();
        try {
            jout.put("code", 200);
            jout.put("data", capaRequestService.listCategories());
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @GetMapping("/{id}")
    public String getRequestById(@PathVariable("id") Integer id) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject data = capaRequestService.getRequestById(id);
            if (data == null) {
                jout.put("code", 404);
                jout.put("description", "Không tìm thấy yêu cầu phản ánh");
            } else {
                jout.put("code", 200);
                jout.put("data", data);
            }
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/create")
    public String createRequest(@RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            String title = jin.optString("title", "").trim();
            String description = jin.optString("description", "").trim();
            if (title.isEmpty() || description.isEmpty()) {
                jout.put("code", 400);
                jout.put("description", "Tiêu đề và mô tả không được để trống");
                return jout.toString();
            }

            JSONObject created = capaRequestService.createRequest(
                title,
                jin.optString("category_name", "Khác"),
                jin.optString("priority", "MEDIUM"),
                jin.optString("target_department", "Ban ĐBCL & TTKT"),
                description,
                jin.optString("reporter_suggestion", null),
                jin.optString("source_type", "USER_MANUAL"),
                jin.optString("source_ref", null),
                jin.optString("reporter_name", "Người dùng QA-IMS"),
                jin.optString("reporter_email", "user@ptit.edu.vn"),
                jin.optString("reporter_role", "Cán bộ / Sinh viên"),
                jin.optString("history_note", null)
            );
            jout.put("code", 201);
            jout.put("description", "Tạo phản ánh sự cố thành công");
            jout.put("data", created);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PutMapping("/{id}/acknowledge")
    public String acknowledgeRequest(@PathVariable("id") Integer id, @RequestBody(required = false) String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = (body != null && !body.isBlank()) ? new JSONObject(body) : new JSONObject();
            boolean ok = capaRequestService.acknowledgeRequest(
                id,
                jin.optString("actor_name", "Trưởng đơn vị"),
                jin.optString("actor_role", "Lãnh đạo đơn vị")
            );
            jout.put("code", ok ? 200 : 404);
            jout.put("description", ok ? "Đã xác nhận tiếp nhận" : "Không thể xác nhận tiếp nhận");
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PutMapping("/{id}/reject")
    public String rejectRequest(@PathVariable("id") Integer id, @RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            String reason = jin.optString("rejection_reason", jin.optString("reason", "")).trim();
            if (reason.isEmpty()) {
                jout.put("code", 400);
                jout.put("description", "Lý do từ chối không được để trống");
                return jout.toString();
            }
            boolean ok = capaRequestService.rejectRequest(
                id, reason,
                jin.optString("actor_name", "Trưởng đơn vị"),
                jin.optString("actor_role", "Lãnh đạo đơn vị")
            );
            jout.put("code", ok ? 200 : 404);
            jout.put("description", ok ? "Đã từ chối yêu cầu" : "Không tìm thấy yêu cầu");
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PutMapping("/{id}/forward")
    public String forwardRequest(@PathVariable("id") Integer id, @RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            String targetDept = jin.optString("target_department", jin.optString("forwarded_to_dept", "")).trim();
            if (targetDept.isEmpty()) {
                jout.put("code", 400);
                jout.put("description", "Đơn vị đích không được để trống");
                return jout.toString();
            }
            boolean ok = capaRequestService.forwardRequest(
                id, targetDept,
                jin.optString("forwarding_note", jin.optString("note", "")),
                jin.optString("actor_name", "Trưởng đơn vị"),
                jin.optString("actor_role", "Lãnh đạo đơn vị")
            );
            jout.put("code", ok ? 200 : 404);
            jout.put("description", ok ? "Đã chuyển tiếp đơn vị thành công" : "Không tìm thấy yêu cầu");
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/{id}/convert-to-capa")
    public String convertSingleToCapa(@PathVariable("id") Integer id, @RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            int capaId = capaExtend.createCapa(
                jin.optString("title", "Xử lý phản ánh sự cố"),
                jin.optString("description", ""),
                jin.optString("capa_type", "Khắc phục"),
                jin.optString("open_date", null),
                jin.optString("due_date", java.time.LocalDate.now().plusDays(15).toString()),
                jin.optString("department_name", "Ban ĐBCL & TTKT"),
                jin.optString("department_id", null),
                jin.optString("priority", "High"),
                jin.optString("source", "Yêu cầu / Báo cáo sự cố (RQ)"),
                jin.optString("source_ref", "RQ:" + id),
                jin.optString("root_cause", null),
                jin.optString("action_plan", null),
                jin.optString("assignee", null),
                jin.optString("actor_name", "system")
            );
            CapaDto created = capaExtend.getCapaById(capaId);
            String capaCode = created != null ? created.getCapaCode() : ("CAPA-" + capaId);
            List<Integer> ids = new ArrayList<>();
            ids.add(id);
            capaRequestService.linkRequestsToCapa(ids, capaId, capaCode, jin.optString("actor_name", "Đơn vị xử lý"), jin.optString("actor_role", "Lãnh đạo đơn vị"));

            jout.put("code", 201);
            jout.put("capa_id", capaId);
            jout.put("capa_code", capaCode);
            jout.put("description", "Đã nâng cấp thành hồ sơ CAPA " + capaCode);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }

    @PostMapping("/link-capa")
    public String linkToExistingCapa(@RequestBody String body) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(body);
            String capaCode = jin.optString("capa_code", "").trim();
            Integer capaId = jin.has("capa_id") && !jin.isNull("capa_id") ? jin.getInt("capa_id") : null;
            JSONArray idArr = jin.optJSONArray("request_ids");
            List<Integer> ids = new ArrayList<>();
            if (idArr != null) {
                for (int i = 0; i < idArr.length(); i++) {
                    ids.add(idArr.getInt(i));
                }
            }
            int linked = capaRequestService.linkRequestsToCapa(
                ids, capaId, capaCode,
                jin.optString("actor_name", "Đơn vị xử lý"),
                jin.optString("actor_role", "Lãnh đạo đơn vị")
            );
            jout.put("code", 200);
            jout.put("linked_count", linked);
            jout.put("description", "Đã liên kết " + linked + " yêu cầu vào CAPA " + capaCode);
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Server error: " + e.getMessage());
        }
        return jout.toString();
    }
}
