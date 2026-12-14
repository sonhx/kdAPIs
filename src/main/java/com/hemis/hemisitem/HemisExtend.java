package com.hemis.hemisitem;

import java.util.List;
import java.util.Map;

import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.config.Config;

@Service
public class HemisExtend {
	public static String DB = "jdbc/KD";
	public static final String host = Config.host;

	/** Core IQA database (TBL_HEMIS_ASSIGNMENT, users) */
	@Autowired
	private JdbcTemplate jdbcTemplate;

	/** Evidence kiemdinh database (TBL_KTX) */
	@Autowired
	@Qualifier("evidenceJdbcTemplate")
	private JdbcTemplate evidenceJdbcTemplate;

	public int assignFillingForm(int item_id, int org_id, int created_by) {
		String sql = "MERGE INTO TBL_HEMIS_ASSIGNMENT a "
				+ " USING (VALUES (?, ?, GETDATE(), ?)) AS source (ITEM_ID, ORG_ID, CreatedTime, CreatedBy) "
				+ " ON a.ITEM_ID = source.ITEM_ID "
				+ " WHEN MATCHED THEN "
				+ "   UPDATE SET ORG_ID = source.ORG_ID, "
				+ "              CreatedTime = source.CreatedTime, "
				+ "              CreatedBy = source.CreatedBy "
				+ " WHEN NOT MATCHED THEN "
				+ "   INSERT (ITEM_ID, ORG_ID, CreatedTime, CreatedBy) "
				+ "   VALUES (source.ITEM_ID, source.ORG_ID, source.CreatedTime, source.CreatedBy);";
		try {
			return jdbcTemplate.update(sql, item_id, org_id, created_by);
		} catch (Exception e) {
			e.printStackTrace();
			return 0;
		}
	}

	public JSONObject KTXStats(int nam) {
		JSONObject joKTX = new JSONObject();
		String sql = "SELECT tong_dien_tich, soluong_sv, sv_co_nhu_cau, sv_o_ktx, CreatedTime, CreatedBy "
				+ "FROM TBL_KTX "
				+ "WHERE nam = ? AND (IsDeleted IS NULL OR IsDeleted = 0)";
		try {
			List<Map<String, Object>> rows = evidenceJdbcTemplate.queryForList(sql, nam);
			for (Map<String, Object> row : rows) {
				joKTX.put("nam", nam);
				if (row.get("tong_dien_tich") instanceof Number n && n.intValue() > 0)
					joKTX.put("tong_dien_tich", n.intValue());
				if (row.get("soluong_sv") instanceof Number n && n.intValue() > 0)
					joKTX.put("soluong_sv", n.intValue());
				if (row.get("sv_co_nhu_cau") instanceof Number n && n.intValue() > 0)
					joKTX.put("sv_co_nhu_cau", n.intValue());
				if (row.get("sv_o_ktx") instanceof Number n && n.intValue() > 0)
					joKTX.put("sv_o_ktx", n.intValue());
				joKTX.put("created_time", row.get("CreatedTime"));
				Object createdBy = row.get("CreatedBy");
				joKTX.put("created_by", createdBy);

				String creator = "";
				if (createdBy != null) {
					try {
						List<String> names = jdbcTemplate.queryForList(
								"SELECT COALESCE(Fullname, Email, '') FROM users WHERE ID = ?",
								String.class, createdBy.toString());
						if (!names.isEmpty() && names.get(0) != null) {
							creator = names.get(0);
						}
					} catch (Exception ignored) {
					}
				}
				joKTX.put("creator", creator);
			}
		} catch (Exception e) {
			e.printStackTrace();
			return null;
		}
		return joKTX;
	}
}
