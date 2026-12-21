package com.kd;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Service;

@Service
public class StandardFrameTemplateService {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    @Qualifier("evidenceJdbcTemplate")
    private JdbcTemplate evidenceJdbcTemplate;

    public JSONArray listTemplates(Integer standardId, String targetScope) {
        StringBuilder sql = new StringBuilder(
            "SELECT t.template_id, t.template_code, t.legacy_standard_id, t.target_scope, " +
            "       t.name_vi, t.name_en, t.description, t.is_default, " +
            "       COALESCE(nc.node_count, 0) AS node_count " +
            "FROM dbo.acc_frame_templates t WITH (NOLOCK) " +
            "LEFT JOIN ( " +
            "    SELECT template_id, COUNT(*) AS node_count " +
            "    FROM dbo.acc_frame_template_nodes WITH (NOLOCK) " +
            "    WHERE is_deleted = 0 " +
            "    GROUP BY template_id " +
            ") nc ON nc.template_id = t.template_id " +
            "WHERE t.is_deleted = 0 "
        );
        List<Object> params = new ArrayList<>();
        if (standardId != null && standardId > 0) {
            sql.append(" AND t.legacy_standard_id = ? ");
            params.add(standardId);
        }
        String normScope = normalizeScopeFilter(targetScope);
        if (normScope != null && !"ALL".equals(normScope)) {
            sql.append(" AND t.target_scope IN (?, 'ALL') ");
            params.add(normScope);
            sql.append(" ORDER BY CASE WHEN t.target_scope = ? THEN 0 ELSE 1 END, t.is_default DESC, t.template_id ASC ");
            params.add(normScope);
        } else {
            sql.append(" ORDER BY t.is_default DESC, t.template_id ASC ");
        }

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
        JSONArray arr = new JSONArray();
        for (Map<String, Object> r : rows) {
            JSONObject obj = new JSONObject();
            obj.put("template_id", toInt(r.get("template_id")));
            obj.put("template_code", str(r.get("template_code")));
            obj.put("legacy_standard_id", r.get("legacy_standard_id") != null ? toInt(r.get("legacy_standard_id")) : JSONObject.NULL);
            obj.put("target_scope", str(r.get("target_scope")));
            obj.put("name_vi", str(r.get("name_vi")));
            obj.put("name_en", str(r.get("name_en")));
            obj.put("description", str(r.get("description")));
            obj.put("is_default", toBool(r.get("is_default")));
            obj.put("node_count", toInt(r.get("node_count")));
            arr.put(obj);
        }
        return arr;
    }

    public JSONObject getTemplateTree(int templateId) {
        List<Map<String, Object>> headers = jdbcTemplate.queryForList(
            "SELECT template_id, template_code, legacy_standard_id, target_scope, name_vi, name_en, description, is_default " +
            "FROM dbo.acc_frame_templates WITH (NOLOCK) WHERE template_id = ? AND is_deleted = 0",
            templateId
        );
        if (headers.isEmpty()) return null;
        Map<String, Object> h = headers.get(0);

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(
            "SELECT node_id, parent_node_id, node_type, f_index, f_f_index, name, sort_order " +
            "FROM dbo.acc_frame_template_nodes WITH (NOLOCK) " +
            "WHERE template_id = ? AND is_deleted = 0 " +
            "ORDER BY sort_order ASC, node_id ASC",
            templateId
        );

        Map<Integer, List<Map<String, Object>>> byParent = new HashMap<>();
        for (Map<String, Object> r : rows) {
            int pKey = r.get("parent_node_id") != null ? toInt(r.get("parent_node_id")) : 0;
            byParent.computeIfAbsent(pKey, k -> new ArrayList<>()).add(r);
        }

        JSONObject tpl = new JSONObject();
        tpl.put("template_id", toInt(h.get("template_id")));
        tpl.put("template_code", str(h.get("template_code")));
        tpl.put("legacy_standard_id", h.get("legacy_standard_id") != null ? toInt(h.get("legacy_standard_id")) : JSONObject.NULL);
        tpl.put("target_scope", str(h.get("target_scope")));
        tpl.put("name_vi", str(h.get("name_vi")));
        tpl.put("name_en", str(h.get("name_en")));
        tpl.put("description", str(h.get("description")));
        tpl.put("is_default", toBool(h.get("is_default")));
        tpl.put("node_count", rows.size());
        tpl.put("nodes", buildJsonChildren(0, byParent, new HashSet<>()));
        return tpl;
    }

    public Integer resolveDefaultTemplateId(int standardId, String doituongKd) {
        String scope = isInstitution(doituongKd) ? "INSTITUTION" : "PROGRAM";
        List<Integer> matched = jdbcTemplate.queryForList(
            "SELECT TOP 1 template_id FROM dbo.acc_frame_templates WITH (NOLOCK) " +
            "WHERE legacy_standard_id = ? AND is_deleted = 0 AND target_scope IN (?, 'ALL') " +
            "ORDER BY CASE WHEN target_scope = ? THEN 0 ELSE 1 END, is_default DESC, template_id ASC",
            Integer.class, standardId, scope, scope
        );
        if (!matched.isEmpty()) {
            return matched.get(0);
        }

        // Fallback by standard abbreviation in kiemdinh.dbo.TBL_Standard
        try {
            List<Map<String, Object>> stdRows = evidenceJdbcTemplate.queryForList(
                "SELECT abbr, ten FROM dbo.TBL_Standard WITH (NOLOCK) WHERE ID = ?",
                standardId
            );
            if (!stdRows.isEmpty()) {
                String combined = (str(stdRows.get(0).get("abbr")) + " " + str(stdRows.get(0).get("ten"))).toUpperCase(Locale.ROOT);
                String fallbackCode;
                if (combined.contains("AUN")) fallbackCode = "AUN_QA_V4";
                else if (combined.contains("ASIIN")) fallbackCode = "ASIIN_ESG";
                else if (combined.contains("QAA")) fallbackCode = "QAA_IPA";
                else if (combined.contains("MOET") || combined.contains("BỘ GIÁO DỤC")) {
                    fallbackCode = "INSTITUTION".equals(scope) ? "MOET_CSGD" : "MOET_CTDT";
                } else {
                    return null;
                }
                List<Integer> fbIds = jdbcTemplate.queryForList(
                    "SELECT TOP 1 template_id FROM dbo.acc_frame_templates WITH (NOLOCK) WHERE template_code = ? AND is_deleted = 0",
                    Integer.class, fallbackCode
                );
                if (!fbIds.isEmpty()) return fbIds.get(0);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Copies a template hierarchy into kiemdinh.dbo.TBL_FRAME for a newly created KD cycle.
     * Every inserted row gets status = 1 and IsDeleted = 0 so it renders immediately in McReport.
     * Root nodes receive ParentID = 0.
     */
    public int instantiateFrameForKd(int kdId, String doituongKd, Integer explicitTemplateId, int standardId, int createdBy) {
        if (explicitTemplateId != null && explicitTemplateId == 0) {
            return 0;
        }
        if (kdId <= 0 || doituongKd == null || doituongKd.isBlank()) {
            return 0;
        }
        Integer templateId = (explicitTemplateId != null && explicitTemplateId > 0)
            ? explicitTemplateId
            : resolveDefaultTemplateId(standardId, doituongKd);
        if (templateId == null || templateId <= 0) {
            return 0;
        }

        List<Map<String, Object>> nodes = jdbcTemplate.queryForList(
            "SELECT node_id, parent_node_id, node_type, f_index, f_f_index, name, sort_order " +
            "FROM dbo.acc_frame_template_nodes WITH (NOLOCK) " +
            "WHERE template_id = ? AND is_deleted = 0 " +
            "ORDER BY sort_order ASC, node_id ASC",
            templateId
        );
        if (nodes.isEmpty()) {
            return 0;
        }

        Map<Integer, List<Map<String, Object>>> byParent = new HashMap<>();
        for (Map<String, Object> n : nodes) {
            int pKey = n.get("parent_node_id") != null ? toInt(n.get("parent_node_id")) : 0;
            byParent.computeIfAbsent(pKey, k -> new ArrayList<>()).add(n);
        }

        return insertSubtree(0, 0, kdId, doituongKd.trim(), createdBy, byParent, new HashSet<>());
    }

    private int insertSubtree(
            int templateParentKey,
            int targetParentFrameId,
            int kdId,
            String doituongKd,
            int createdBy,
            Map<Integer, List<Map<String, Object>>> byParent,
            Set<Integer> visited) {
        int insertedCount = 0;
        List<Map<String, Object>> children = byParent.getOrDefault(templateParentKey, Collections.emptyList());
        for (Map<String, Object> node : children) {
            int nodeId = toInt(node.get("node_id"));
            if (!visited.add(nodeId)) continue;

            String type = truncate(str(node.get("node_type")), 50);
            String fIndex = emptyToNull(truncate(str(node.get("f_index")), 50));
            String fFIndex = emptyToNull(truncate(str(node.get("f_f_index")), 50));
            String name = truncate(str(node.get("name")), 500);

            Integer newFrameId = evidenceJdbcTemplate.queryForObject(
                "INSERT INTO dbo.TBL_FRAME " +
                "(TYPE, ParentID, F_INDEX, F_F_INDEX, NAME, CreatedBy, CreatedTime, UpdatedBy, UpdatedTime, IsDeleted, kd_id, doituong_kd, status) " +
                "OUTPUT INSERTED.ID " +
                "VALUES (?, ?, ?, ?, ?, ?, GETDATE(), ?, GETDATE(), 0, ?, ?, 1)",
                Integer.class,
                type, targetParentFrameId, fIndex, fFIndex, name, createdBy, createdBy, kdId, doituongKd
            );
            insertedCount++;

            if (newFrameId != null && newFrameId > 0) {
                insertedCount += insertSubtree(nodeId, newFrameId, kdId, doituongKd, createdBy, byParent, visited);
            }
        }
        return insertedCount;
    }

    public JSONObject createTemplate(Integer legacyStandardId, String targetScope, String nameVi, String nameEn, String description, String createdBy) {
        if (nameVi == null || nameVi.isBlank()) {
            throw new IllegalArgumentException("Tên khung mẫu không được để trống");
        }
        String normScope = normalizeScopeFilter(targetScope);
        if (normScope == null) normScope = "ALL";
        String code = "STD_" + (legacyStandardId != null ? legacyStandardId : 0) + "_" + System.currentTimeMillis();

        KeyHolder kh = new GeneratedKeyHolder();
        final String finalScope = normScope;
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.acc_frame_templates " +
                "(template_code, legacy_standard_id, target_scope, name_vi, name_en, description, is_default, created_by) " +
                "VALUES (?, ?, ?, ?, ?, ?, 1, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setString(1, code);
            if (legacyStandardId != null && legacyStandardId > 0) ps.setInt(2, legacyStandardId);
            else ps.setNull(2, java.sql.Types.INTEGER);
            ps.setString(3, finalScope);
            ps.setString(4, truncate(nameVi.trim(), 300));
            ps.setString(5, emptyToNull(truncate(nameEn, 300)));
            ps.setString(6, emptyToNull(truncate(description, 500)));
            ps.setString(7, emptyToNull(createdBy));
            return ps;
        }, kh);
        int newId = kh.getKey() != null ? kh.getKey().intValue() : 0;
        return getTemplateTree(newId);
    }

    public int addTemplateNode(int templateId, Integer parentNodeId, String nodeType, String fIndex, String fFIndex, String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tên nhánh không được để trống");
        }
        String safeType = (nodeType != null && !nodeType.isBlank()) ? nodeType.trim() : "Tiêu chí";
        Integer maxSort;
        if (parentNodeId != null && parentNodeId > 0) {
            maxSort = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(sort_order), 0) FROM dbo.acc_frame_template_nodes WHERE template_id = ? AND parent_node_id = ? AND is_deleted = 0",
                Integer.class, templateId, parentNodeId
            );
        } else {
            maxSort = jdbcTemplate.queryForObject(
                "SELECT COALESCE(MAX(sort_order), 0) FROM dbo.acc_frame_template_nodes WHERE template_id = ? AND parent_node_id IS NULL AND is_deleted = 0",
                Integer.class, templateId
            );
        }
        int nextSort = (maxSort != null ? maxSort : 0) + 1;

        KeyHolder kh = new GeneratedKeyHolder();
        jdbcTemplate.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                "INSERT INTO dbo.acc_frame_template_nodes (template_id, parent_node_id, node_type, f_index, f_f_index, name, sort_order) " +
                "VALUES (?, ?, ?, ?, ?, ?, ?)",
                Statement.RETURN_GENERATED_KEYS
            );
            ps.setInt(1, templateId);
            if (parentNodeId != null && parentNodeId > 0) ps.setInt(2, parentNodeId);
            else ps.setNull(2, java.sql.Types.INTEGER);
            ps.setString(3, truncate(safeType, 50));
            ps.setString(4, emptyToNull(truncate(fIndex, 50)));
            ps.setString(5, emptyToNull(truncate(fFIndex, 50)));
            ps.setString(6, truncate(name.trim(), 500));
            ps.setInt(7, nextSort);
            return ps;
        }, kh);
        return kh.getKey() != null ? kh.getKey().intValue() : 0;
    }

    public int updateTemplateNode(int nodeId, String nodeType, String fIndex, String fFIndex, String name) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Tên nhánh không được để trống");
        }
        String safeType = (nodeType != null && !nodeType.isBlank()) ? nodeType.trim() : "Tiêu chí";
        return jdbcTemplate.update(
            "UPDATE dbo.acc_frame_template_nodes SET node_type = ?, f_index = ?, f_f_index = ?, name = ? WHERE node_id = ? AND is_deleted = 0",
            truncate(safeType, 50), emptyToNull(truncate(fIndex, 50)), emptyToNull(truncate(fFIndex, 50)), truncate(name.trim(), 500), nodeId
        );
    }

    public int deleteTemplateNode(int nodeId) {
        return jdbcTemplate.update(
            "WITH SubTree AS ( " +
            "    SELECT node_id FROM dbo.acc_frame_template_nodes WHERE node_id = ? AND is_deleted = 0 " +
            "    UNION ALL " +
            "    SELECT n.node_id FROM dbo.acc_frame_template_nodes n INNER JOIN SubTree s ON n.parent_node_id = s.node_id " +
            "    WHERE n.is_deleted = 0 " +
            ") " +
            "UPDATE n SET n.is_deleted = 1 " +
            "FROM dbo.acc_frame_template_nodes n INNER JOIN SubTree s ON s.node_id = n.node_id",
            nodeId
        );
    }

    private JSONArray buildJsonChildren(int parentKey, Map<Integer, List<Map<String, Object>>> byParent, Set<Integer> visited) {
        JSONArray arr = new JSONArray();
        List<Map<String, Object>> children = byParent.getOrDefault(parentKey, Collections.emptyList());
        for (Map<String, Object> r : children) {
            int nodeId = toInt(r.get("node_id"));
            if (!visited.add(nodeId)) continue;
            JSONObject obj = new JSONObject();
            obj.put("node_id", nodeId);
            obj.put("parent_node_id", r.get("parent_node_id") != null ? toInt(r.get("parent_node_id")) : JSONObject.NULL);
            obj.put("node_type", str(r.get("node_type")));
            obj.put("f_index", str(r.get("f_index")));
            obj.put("f_f_index", str(r.get("f_f_index")));
            obj.put("name", str(r.get("name")));
            obj.put("sort_order", toInt(r.get("sort_order")));
            obj.put("children", buildJsonChildren(nodeId, byParent, visited));
            arr.put(obj);
        }
        return arr;
    }

    private static boolean isInstitution(String doituongKd) {
        return doituongKd != null && "cs".equalsIgnoreCase(doituongKd.trim());
    }

    private static String normalizeScopeFilter(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("INSTITUTION".equals(u) || "PROGRAM".equals(u) || "ALL".equals(u)) return u;
        return null;
    }

    private static String emptyToNull(String s) {
        return (s == null || s.trim().isEmpty()) ? null : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max);
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }

    private static int toInt(Object o) {
        return o instanceof Number ? ((Number) o).intValue() : 0;
    }

    private static boolean toBool(Object o) {
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).intValue() == 1;
        return false;
    }
}
