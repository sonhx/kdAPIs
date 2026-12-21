package com.kd;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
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

import com.evidencevault.EvidenceVaultAuthHelper;
import com.evidencevault.VaultCallerContext;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/kd/frame-templates")
@CrossOrigin(originPatterns = "*", maxAge = 3600, allowCredentials = "true")
public class StandardFrameTemplateController {

    @Autowired
    private EvidenceVaultAuthHelper authHelper;

    @Autowired
    private StandardFrameTemplateService templateService;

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

    private ResponseEntity<String> unauthorized() {
        return jsonError(401, "Chưa đăng nhập hoặc phiên làm việc đã hết hạn");
    }

    @GetMapping
    public ResponseEntity<String> listTemplates(
            HttpServletRequest request,
            @RequestParam(name = "standardId", required = false) Integer standardId,
            @RequestParam(name = "targetScope", required = false) String targetScope) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONArray templates = templateService.listTemplates(standardId, targetScope);
            JSONObject out = new JSONObject();
            out.put("templates", templates);
            return jsonOk(out);
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @GetMapping("/{templateId}")
    public ResponseEntity<String> getTemplateDetail(
            HttpServletRequest request,
            @PathVariable("templateId") int templateId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            JSONObject tpl = templateService.getTemplateTree(templateId);
            if (tpl == null) return jsonError(404, "Không tìm thấy khung mẫu tiêu chuẩn");
            JSONObject out = new JSONObject();
            out.put("template", tpl);
            return jsonOk(out);
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @PostMapping
    public ResponseEntity<String> createTemplate(HttpServletRequest request, @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            Integer stdId = body.has("legacy_standard_id") && !body.isNull("legacy_standard_id")
                ? body.getInt("legacy_standard_id") : null;
            String scope = body.optString("target_scope", "ALL");
            String nameVi = body.optString("name_vi", "");
            String nameEn = body.optString("name_en", null);
            String desc = body.optString("description", null);

            JSONObject created = templateService.createTemplate(stdId, scope, nameVi, nameEn, desc, caller.getUserId());
            JSONObject out = new JSONObject();
            out.put("template", created);
            out.put("description", "Tạo khung mẫu thành công");
            return jsonOk(out);
        } catch (IllegalArgumentException e) {
            return jsonError(400, e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @PostMapping("/{templateId}/nodes")
    public ResponseEntity<String> addNode(
            HttpServletRequest request,
            @PathVariable("templateId") int templateId,
            @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            Integer parentId = body.has("parent_node_id") && !body.isNull("parent_node_id")
                ? body.getInt("parent_node_id") : null;
            String nodeType = body.optString("node_type", "Tiêu chí");
            String fIndex = body.optString("f_index", null);
            String fFIndex = body.optString("f_f_index", null);
            String name = body.optString("name", "");

            int newNodeId = templateService.addTemplateNode(templateId, parentId, nodeType, fIndex, fFIndex, name);
            JSONObject out = new JSONObject();
            out.put("node_id", newNodeId);
            out.put("description", "Đã thêm nhánh mới");
            return jsonOk(out);
        } catch (IllegalArgumentException e) {
            return jsonError(400, e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @PutMapping("/nodes/{nodeId}")
    public ResponseEntity<String> updateNode(
            HttpServletRequest request,
            @PathVariable("nodeId") int nodeId,
            @RequestBody String sReq) {
        try {
            JSONObject body = new JSONObject(sReq);
            VaultCallerContext caller = authHelper.resolveCaller(request, body.optString("session_id", null));
            if (caller == null) return unauthorized();

            String nodeType = body.optString("node_type", "Tiêu chí");
            String fIndex = body.optString("f_index", null);
            String fFIndex = body.optString("f_f_index", null);
            String name = body.optString("name", "");

            int updated = templateService.updateTemplateNode(nodeId, nodeType, fIndex, fFIndex, name);
            if (updated == 0) return jsonError(404, "Không tìm thấy nhánh cần sửa");
            JSONObject out = new JSONObject();
            out.put("description", "Đã cập nhật nhánh");
            return jsonOk(out);
        } catch (IllegalArgumentException e) {
            return jsonError(400, e.getMessage());
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }

    @DeleteMapping("/nodes/{nodeId}")
    public ResponseEntity<String> deleteNode(HttpServletRequest request, @PathVariable("nodeId") int nodeId) {
        try {
            VaultCallerContext caller = authHelper.resolveCaller(request, null);
            if (caller == null) return unauthorized();
            int deleted = templateService.deleteTemplateNode(nodeId);
            JSONObject out = new JSONObject();
            out.put("deleted_count", deleted);
            out.put("description", "Đã xóa nhánh và các nhánh con");
            return jsonOk(out);
        } catch (Exception e) {
            return jsonError(500, e.getMessage());
        }
    }
}
