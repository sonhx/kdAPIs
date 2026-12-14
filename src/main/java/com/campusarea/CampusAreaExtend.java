package com.campusarea;

import java.text.DecimalFormat;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.common.LookupCacheService;

@Service
public class CampusAreaExtend {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired(required = false)
    private LookupCacheService lookupCacheService;

    public JSONArray getCampusAreaTree(int rootId) {
        String sql = "SELECT a.ID, a.ParentID, a.Ten, a.ma, a.MaQuanLy, a.Loai, a.ObjectID, a.ImageUrl, "
                + "a.Dai, a.Rong, a.DienTich, a.SoTang, a.CapNha, a.NamXayDung, a.NamCaiTao, "
                + "a.ActivedYear, a.Url, a.Logo, a.QrCode, a.IpCameraUrl, a.OwnerType, "
                + "a.DonViQuanLy, a.DonViSuDung, a.IsBookEnabled, "
                + "t.Name AS loai_name, "
                + "ot.Name AS owner_type_name, "
                + "oq.Name AS don_vi_quan_ly_name, "
                + "os.Name AS don_vi_su_dung_name "
                + "FROM TBL_CAMPUS_AREA a "
                + "LEFT JOIN DEF_CAMPUS_AREA_TYPE t ON t.ID = a.Loai "
                + "LEFT JOIN DEF_CAMPUS_AREA_OWNERTYPE ot ON ot.ID = a.OwnerType "
                + "LEFT JOIN TBL_ORG oq ON oq.ID = a.DonViQuanLy "
                + "LEFT JOIN TBL_ORG os ON os.ID = a.DonViSuDung "
                + "WHERE (a.IsDeleted IS NULL OR a.IsDeleted = '0')";

        List<Map<String, Object>> allRows = jdbcTemplate.queryForList(sql);
        Map<Integer, List<Map<String, Object>>> childrenByParent = new HashMap<>();
        for (Map<String, Object> row : allRows) {
            int parentId = toInt(row.get("ParentID"), 0);
            childrenByParent.computeIfAbsent(parentId, k -> new ArrayList<>()).add(row);
        }

        return buildCampusAreaTree(rootId, childrenByParent, new HashSet<>());
    }

    private JSONArray buildCampusAreaTree(int parentId, Map<Integer, List<Map<String, Object>>> childrenByParent, Set<Integer> visiting) {
        JSONArray jar = new JSONArray();
        List<Map<String, Object>> rows = childrenByParent.getOrDefault(parentId, Collections.emptyList());
        for (Map<String, Object> row : rows) {
            int areaId = toInt(row.get("ID"), 0);
            if (!visiting.add(areaId)) {
                continue;
            }
            try {
                JSONObject c = new JSONObject();
                c.put("id", areaId);
                c.put("label", row.get("Ten"));
                c.put("name", row.get("Ten"));
                c.put("ma_noi_bo", row.get("ma"));
                c.put("ma_quan_ly", row.get("MaQuanLy"));

                int loai = toInt(row.get("Loai"), 0);
                c.put("loai", loai);
                c.put("ten_loai", row.get("loai_name") != null ? row.get("loai_name").toString() : "unknown");

                c.put("object_id", row.get("ObjectID"));
                c.put("image_url", row.get("ImageUrl"));
                c.put("dai", row.get("Dai"));
                c.put("rong", row.get("Rong"));
                c.put("dien_tich", row.get("DienTich"));
                c.put("so_tang", row.get("SoTang"));
                c.put("cap_nha", row.get("CapNha"));
                c.put("nam_xay_dung", row.get("NamXayDung"));
                c.put("nam_cai_tao", row.get("NamCaiTao"));
                c.put("nam_khai_thac", row.get("ActivedYear"));
                c.put("url", row.get("Url"));
                c.put("logo", row.get("Logo"));
                c.put("qr_code", row.get("QrCode"));
                c.put("ip_camera_url", row.get("IpCameraUrl"));
                c.put("owner_type", row.get("OwnerType"));
                c.put("owner_type_name", row.get("owner_type_name") != null ? row.get("owner_type_name").toString() : "unknown");
                c.put("don_vi_quan_ly", row.get("don_vi_quan_ly_name") != null ? row.get("don_vi_quan_ly_name").toString() : "");
                c.put("don_vi_su_dung", row.get("don_vi_su_dung_name") != null ? row.get("don_vi_su_dung_name").toString() : "");
                c.put("is_booking_enabled", row.get("IsBookEnabled"));

                c.put("children", buildCampusAreaTree(areaId, childrenByParent, visiting));
                jar.put(c);
            } finally {
                visiting.remove(areaId);
            }
        }
        return jar;
    }

    public void deleteCampusArea(int id) {
        String sql = "WITH area_tree AS ( "
                + "    SELECT ID FROM TBL_CAMPUS_AREA WHERE ID = ? "
                + "    UNION ALL "
                + "    SELECT c.ID FROM TBL_CAMPUS_AREA c "
                + "    INNER JOIN area_tree t ON c.ParentID = t.ID "
                + "    WHERE c.ID <> t.ID "
                + ") "
                + "UPDATE TBL_CAMPUS_AREA SET IsDeleted = 1 WHERE ID IN (SELECT ID FROM area_tree) "
                + "OPTION (MAXRECURSION 100)";
        jdbcTemplate.update(sql, id);
    }

    @org.springframework.transaction.annotation.Transactional(rollbackFor = Exception.class)
    public void updateCampusArea(JSONObject jo) throws Exception {
        int id = jo.getInt("campus_area_id");
        List<String> setClauses = new ArrayList<>();
        List<Object> params = new ArrayList<>();

        if (jo.has("qr_code")) {
            String qr = jo.getString("qr_code");
            Integer exists = jdbcTemplate.queryForObject(
                    "SELECT COUNT(*) FROM tbl_campus_area WHERE QrCode = ? AND ID != ? AND (IsDeleted = 0 OR IsDeleted IS NULL)",
                    Integer.class, qr, id);
            if (exists != null && exists > 0) {
                throw new Exception("QR code exists");
            }
            setClauses.add("QrCode = ?");
            params.add(qr);
        }
        if (jo.has("campus_area_name")) {
            setClauses.add("Ten = ?");
            params.add(jo.getString("campus_area_name"));
        }
        if (jo.has("campus_area_code")) {
            setClauses.add("Code = ?");
            params.add(jo.getString("campus_area_code"));
        }
        if (jo.has("campus_area_objectid")) {
            setClauses.add("ObjectID = ?");
            params.add(jo.getString("campus_area_objectid"));
        }
        if (jo.has("campus_area_ownertype")) {
            setClauses.add("OwnerType = ?");
            params.add(jo.getInt("campus_area_ownertype"));
        }
        if (jo.has("campus_area_booking_enable")) {
            setClauses.add("IsBookEnabled = ?");
            params.add(jo.getInt("campus_area_booking_enable"));
        }

        if (!setClauses.isEmpty()) {
            params.add(id);
            String sql = "UPDATE tbl_campus_area SET " + String.join(", ", setClauses) + " WHERE ID = ?";
            jdbcTemplate.update(sql, params.toArray());
        }
    }

    public JSONArray getAssetStatList(int rootId) {
        JSONArray jar = new JSONArray();
        List<Map<String, Object>> types = (lookupCacheService != null)
                ? lookupCacheService.getCampusAreaAssetTypes()
                : jdbcTemplate.queryForList(
                        "SELECT Value, Name FROM DEF_CAMPUS_AREA_ASSET_TYPE WHERE (IsDeleted = 0 OR IsDeleted IS NULL)");
        int currentYear = java.util.Calendar.getInstance().get(java.util.Calendar.YEAR);

        String aggSql = "WITH area_tree AS ( "
                + "    SELECT ? AS ID "
                + "    UNION ALL "
                + "    SELECT c.ID FROM TBL_CAMPUS_AREA c "
                + "    INNER JOIN area_tree t ON c.ParentID = t.ID "
                + "    WHERE (c.IsDeleted = 0 OR c.IsDeleted IS NULL) AND c.ID <> t.ID "
                + ") "
                + "SELECT a.Loai, "
                + "       ISNULL(a.DonViSuDung, 0) AS org_id, "
                + "       o.Name AS org_name, "
                + "       o.Code AS org_code, "
                + "       COUNT(*) AS total_cnt, "
                + "       SUM(CASE WHEN (? - ISNULL(a.NamSuDung, ?)) > 5 THEN 1 ELSE 0 END) AS upper5_cnt, "
                + "       SUM(CASE WHEN (? - ISNULL(a.NamSuDung, ?)) <= 5 THEN 1 ELSE 0 END) AS under5_cnt "
                + "FROM TBL_CAMPUS_AREA_ASSET a "
                + "LEFT JOIN TBL_ORG o ON o.ID = a.DonViSuDung "
                + "WHERE (a.IsDeleted IS NULL OR a.IsDeleted = '0') "
                + "  AND a.CampusAreaID IN (SELECT DISTINCT ID FROM area_tree) "
                + "GROUP BY a.Loai, ISNULL(a.DonViSuDung, 0), o.Name, o.Code "
                + "OPTION (MAXRECURSION 100)";

        List<Map<String, Object>> aggRows = jdbcTemplate.queryForList(
                aggSql, rootId, currentYear, currentYear, currentYear, currentYear);

        Map<Integer, int[]> typeTotals = new HashMap<>(); // [total, under5, upper5]
        Map<Integer, List<JSONObject>> orgListByType = new HashMap<>();

        for (Map<String, Object> row : aggRows) {
            int typeVal = toInt(row.get("Loai"), 0);
            int totalCnt = toInt(row.get("total_cnt"), 0);
            int under5Cnt = toInt(row.get("under5_cnt"), 0);
            int upper5Cnt = toInt(row.get("upper5_cnt"), 0);

            int[] totals = typeTotals.computeIfAbsent(typeVal, k -> new int[3]);
            totals[0] += totalCnt;
            totals[1] += under5Cnt;
            totals[2] += upper5Cnt;

            int orgId = toInt(row.get("org_id"), 0);
            if (orgId > 0) {
                JSONObject o = new JSONObject();
                o.put("org_id", orgId);
                o.put("org_name", row.get("org_name") != null ? row.get("org_name").toString() : "");
                o.put("org_code", row.get("org_code") != null ? row.get("org_code").toString() : "UKN");
                o.put("counter", totalCnt);
                o.put("under5_counter", under5Cnt);
                o.put("upper5_counter", upper5Cnt);
                orgListByType.computeIfAbsent(typeVal, k -> new ArrayList<>()).add(o);
            }
        }

        for (Map<String, Object> type : types) {
            Object rawVal = type.containsKey("Value") ? type.get("Value") : type.get("value");
            Object rawName = type.containsKey("Name") ? type.get("Name") : type.get("name");
            int typeVal = toInt(rawVal, 0);
            int[] totals = typeTotals.getOrDefault(typeVal, new int[3]);
            JSONObject obj = new JSONObject();
            obj.put("asset_type_id", typeVal);
            obj.put("asset_type_name", rawName);
            obj.put("counter", totals[0]);
            obj.put("under5_counter", totals[1]);
            obj.put("upper5_counter", totals[2]);

            JSONArray orgList = new JSONArray();
            for (JSONObject o : orgListByType.getOrDefault(typeVal, Collections.emptyList())) {
                orgList.put(o);
            }
            obj.put("org_list", orgList);
            jar.put(obj);
        }
        return jar;
    }

    public JSONArray getFeedbackList(int areaId, String start, String end) {
        JSONArray jar = new JSONArray();
        StringBuilder sql = new StringBuilder(
                "SELECT f.ID, f.CampusAreaID, f.CreatedBy, f.FeedbackTypeValue, "
                + "f.Comment, f.ImageUrl, f.CreatedTime, "
                + "a.Ten AS campus_area_name, "
                + "u.Fullname AS created_by_name, "
                + "ft.Name AS type_name "
                + "FROM TBL_CAMPUS_AREA_FEEDBACK f "
                + "LEFT JOIN TBL_CAMPUS_AREA a ON a.ID = f.CampusAreaID "
                + "LEFT JOIN users u ON u.ID = f.CreatedBy "
                + "LEFT JOIN DEF_CAMPUS_AREA_FEEDBACK_TYPE ft ON ft.Value = f.FeedbackTypeValue "
                + "WHERE (f.isDeleted IS NULL OR f.IsDeleted = 0)");
        List<Object> params = new ArrayList<>();
        if (areaId > 0) { sql.append(" AND f.CampusAreaID = ?"); params.add(areaId); }
        if (start != null && !start.isEmpty()) { sql.append(" AND f.CreatedTime >= ?"); params.add(start); }
        if (end != null && !end.isEmpty()) { sql.append(" AND f.CreatedTime <= ?"); params.add(end); }
        sql.append(" ORDER BY f.CreatedTime DESC");

        List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql.toString(), params.toArray());
        for (Map<String, Object> row : rows) {
            JSONObject obj = new JSONObject();
            obj.put("id", row.get("ID"));
            obj.put("campus_area_id", row.get("CampusAreaID"));
            obj.put("campus_area_name", row.get("campus_area_name") != null ? row.get("campus_area_name").toString() : "unknown");
            obj.put("created_by_name", row.get("created_by_name") != null ? row.get("created_by_name").toString() : "unknown");
            obj.put("type_name", row.get("type_name") != null ? row.get("type_name").toString() : "n/a");
            obj.put("comment", row.get("Comment"));
            obj.put("image_url", row.get("ImageUrl"));
            obj.put("created_time", row.get("CreatedTime"));
            jar.put(obj);
        }
        return jar;
    }

    private int toInt(Object val, int defaultVal) {
        if (val instanceof Number) {
            return ((Number) val).intValue();
        }
        if (val != null) {
            try {
                return Integer.parseInt(val.toString().trim());
            } catch (NumberFormatException ignored) {
                return defaultVal;
            }
        }
        return defaultVal;
    }
}
