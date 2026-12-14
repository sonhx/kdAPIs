package com.org;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.text.DateFormat;
import java.text.SimpleDateFormat;
import java.util.Date;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.common.LookupCacheService;

@Service
public class OrgExtend {

	@Autowired
	private JdbcTemplate jdbcTemplate;

	@Autowired(required = false)
	private LookupCacheService lookupCacheService;

	public void fn_loop_org_all(int root_org_id, JSONArray result_arr, JSONArray result_leaves) {
		try {
			List<Map<String, Object>> rows;
			if (lookupCacheService != null) {
				rows = lookupCacheService.getActiveOrgs();
			} else {
				String sql = "SELECT ID, ParentID, OrderID, Code, Name, Url, Logo, Hotline, Email "
						+ "FROM dbo.tbl_org "
						+ "WHERE (IsDeleted IS NULL OR IsDeleted = '0') "
						+ "ORDER BY OrderID ASC";
				rows = jdbcTemplate.queryForList(sql);
			}
			Map<Integer, List<Map<String, Object>>> childrenByParent = new HashMap<>();
			for (Map<String, Object> row : rows) {
				Object rawParent = row.get("ParentID");
				int parentId = rawParent instanceof Number ? ((Number) rawParent).intValue() : 0;
				childrenByParent.computeIfAbsent(parentId, k -> new ArrayList<>()).add(row);
			}
			buildOrgTree(root_org_id, result_arr, result_leaves, childrenByParent, new HashSet<>());
		} catch (JSONException e) {
			e.printStackTrace();
		}
	}

	private void buildOrgTree(int parentId, JSONArray result_arr, JSONArray result_leaves,
			Map<Integer, List<Map<String, Object>>> childrenByParent, Set<Integer> visiting) throws JSONException {
		List<Map<String, Object>> rows = childrenByParent.getOrDefault(parentId, Collections.emptyList());
		for (Map<String, Object> row : rows) {
			int org_id = ((Number) row.get("ID")).intValue();
			if (!visiting.add(org_id)) {
				continue;
			}
			try {
				JSONObject c = new JSONObject();
				c.put("id", org_id);
				c.put("order_id", row.get("OrderID"));
				c.put("code", row.get("Code"));
				c.put("label", row.get("Name"));
				c.put("url", row.get("Url"));
				c.put("logo", row.get("Logo"));
				c.put("hotline", row.get("Hotline"));
				c.put("email", row.get("Email"));

				JSONArray sarr = new JSONArray();
				buildOrgTree(org_id, sarr, result_leaves, childrenByParent, visiting);
				c.put("children", sarr);

				if (sarr.length() == 0) {
					c.put("is_leaf", true);
					if (result_leaves != null) {
						result_leaves.put(c);
					}
				} else {
					c.put("is_leaf", false);
				}
				result_arr.put(c);
			} finally {
				visiting.remove(org_id);
			}
		}
	}

	public int addMember(Object user_id, int org_id) {
		DateFormat dateFormat = new SimpleDateFormat("yyyy/MM/dd HH:mm:ss");
		Date date = new Date();
		String sql = "insert into TBL_ORG_MEMBER (MEMBER_ID, ORG_ID, Created_Time, IsDeleted) values (?, ?, ?, 0)";
		try {
			return jdbcTemplate.update(sql, user_id.toString(), org_id, dateFormat.format(date));
		} catch (Exception e) {
			e.printStackTrace();
			return -2;
		}
	}

	public JSONObject memberOrg(Object member_id) {
		JSONObject joOrg = new JSONObject();
		String sql = "SELECT o.ID, o.Name, o.Type FROM [dbo].[TBL_ORG_MEMBER] m INNER JOIN TBL_ORG o ON o.ID = m.ORG_ID WHERE m.MEMBER_ID = ? AND (m.IsDeleted is null or m.IsDeleted =0)";
		try {
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, member_id.toString());
			if (!rows.isEmpty()) {
				Map<String, Object> row = rows.get(0);
				joOrg.put("org_id", row.get("ID"));
				joOrg.put("org_name", row.get("Name"));
				joOrg.put("type", row.get("Type"));
			}
		} catch (Exception e) {
			e.printStackTrace();
		}
		return joOrg;
	}

	public JSONArray OrgUsers(int org_id) {
		JSONArray jsaUsers = new JSONArray();
		String sql = "SELECT a.Created_Time, b.ID, p.fullname as Fullname, b.Email FROM TBL_ORG_MEMBER a INNER JOIN users b on b.ID = a.MEMBER_ID LEFT JOIN personnel p ON (p.emailCanBo = b.Email OR p.email = b.Email) AND p.isDeleted = 0 where a.ORG_ID = ? and (a.IsDeleted is null or a.IsDeleted = 0) and (b.IsDeleted is null or b.IsDeleted = 0)";
		try {
			List<Map<String, Object>> rows = jdbcTemplate.queryForList(sql, org_id);
			for (Map<String, Object> row : rows) {
				JSONObject jo = new JSONObject();
				jo.put("id", row.get("ID"));
				jo.put("created_time", row.get("Created_Time"));
				jo.put("full_name", row.get("Fullname"));
				jo.put("login_name", row.get("Fullname"));
				jo.put("email", row.get("Email"));
				jsaUsers.put(jo);
			}
		} catch (Exception e) {
			e.printStackTrace();
			return null;
		}
		return jsaUsers;
	}
}
