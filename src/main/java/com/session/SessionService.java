package com.session;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

@Service
public class SessionService {
	
	@Autowired
	private JdbcTemplate jdbcTemplate;

	@org.springframework.beans.factory.annotation.Value("${app.auth.demo-session.enabled:false}")
	private boolean demoSessionEnabled;

	private final Cache<String, struct_session> sessionCache = Caffeine.newBuilder()
			.expireAfterWrite(60, TimeUnit.SECONDS)
			.maximumSize(10_000)
			.build();

	public int fn_get_root_org(int org_id) {
		if (org_id <= 0) {
			return 0;
		}
		String sql = "WITH org_chain AS ( "
				+ "    SELECT ID, ParentID, 0 AS depth, CAST(',' + CAST(ID AS VARCHAR(20)) + ',' AS VARCHAR(MAX)) AS path "
				+ "    FROM tbl_org "
				+ "    WHERE ID = ? "
				+ "    UNION ALL "
				+ "    SELECT p.ID, p.ParentID, c.depth + 1, c.path + CAST(p.ID AS VARCHAR(20)) + ',' "
				+ "    FROM tbl_org p "
				+ "    INNER JOIN org_chain c ON p.ID = c.ParentID "
				+ "    WHERE c.ParentID IS NOT NULL "
				+ "      AND c.ParentID > 0 "
				+ "      AND c.ParentID <> c.ID "
				+ "      AND CHARINDEX(',' + CAST(p.ID AS VARCHAR(20)) + ',', c.path) = 0 "
				+ ") "
				+ "SELECT TOP 1 ID, ParentID, path "
				+ "FROM org_chain "
				+ "ORDER BY depth DESC "
				+ "OPTION (MAXRECURSION 100)";

		List<java.util.Map<String, Object>> rows = jdbcTemplate.queryForList(sql, org_id);
		if (rows.isEmpty()) {
			return -1;
		}
		java.util.Map<String, Object> top = rows.get(0);
		int id = ((Number) top.get("ID")).intValue();
		Object rawParent = top.get("ParentID");
		int parentId = rawParent instanceof Number ? ((Number) rawParent).intValue() : 0;
		String path = top.get("path") != null ? top.get("path").toString() : "";

		if (parentId <= 0 || parentId == id) {
			return id;
		}
		if (path.contains("," + parentId + ",")) {
			// Cycle detected — stop at the last node before repeating
			return id;
		}
		// ParentID > 0 was not found in tbl_org
		return -1;
	}

	public String createSession(int user_id){
		return createSession((Object) user_id);
	}

	public String createSession(Object user_id){
		String uuid = UUID.randomUUID().toString();
		String userIdStr = user_id != null ? user_id.toString() : "";
		
		if(!userIdStr.isEmpty()){
			// Invalidate existing sessions in DB and cache
			invalidateSessionsForUser(userIdStr);
			try {
				jdbcTemplate.update("update tbl_session set isdeleted = 1 where userid = ? and isdeleted = 0", userIdStr);
			} catch (Exception e) {
				// Notice updating sessions
			}
		}

		jdbcTemplate.update("insert into tbl_session (userid, isdeleted, createtime, sessionid) values (?, 0, GETDATE(), ?)", 
				userIdStr, uuid);
		
		return uuid;
	}

	public void invalidateSession(String session_id) {
		if (session_id != null && !session_id.isBlank()) {
			sessionCache.invalidate(session_id);
		}
	}

	public void invalidateSessionsForUser(String userId) {
		if (userId == null || userId.isBlank()) {
			return;
		}
		sessionCache.asMap().entrySet().removeIf(entry -> userId.equals(entry.getValue().sUserId));
	}

	public void clearSessionCache() {
		sessionCache.invalidateAll();
	}

	public struct_session getSessionInfo(String session_id){	
		if (session_id == null || session_id.isBlank()) {
			return null;
		}
		if (demoSessionEnabled && ("demo-session".equalsIgnoreCase(session_id) || "demo".equalsIgnoreCase(session_id))) {
			struct_session ss = new struct_session();
			ss.sUserId = "1";
			ss.UserID = 1;
			ss.State = 0;
			ss.UserType = 1;
			return ss;
		}

		struct_session cached = sessionCache.getIfPresent(session_id);
		if (cached != null) {
			return copySession(cached);
		}

		struct_session loaded;
		try {
			loaded = querySessionFromDb(session_id);
		} catch (Exception e) {
			System.err.println("Notice: Database connection retry in getSessionInfo: " + e.getMessage());
			try {
				loaded = querySessionFromDb(session_id);
			} catch (Exception ex) {
				System.err.println("Error fetching session info after retry: " + ex.getMessage());
				return null;
			}
		}

		if (loaded != null) {
			sessionCache.put(session_id, loaded);
			return copySession(loaded);
		}
		return null;
	}

	private struct_session querySessionFromDb(String session_id) {
		List<struct_session> sessions = jdbcTemplate.query(
				"SELECT UserID, IsDeleted FROM dbo.tbl_session WITH (NOLOCK) WHERE sessionid = ? AND (isdeleted = 0 OR isdeleted IS NULL)",
				(rs1, rowNum) -> {
					struct_session ss = new struct_session();
					Object rawUserId = rs1.getObject("UserID");
					String userIdStr = rawUserId != null ? rawUserId.toString() : "";
					ss.sUserId = userIdStr;
					ss.UserID = rawUserId != null ? (rawUserId instanceof Number ? ((Number) rawUserId).intValue() : 1) : 0;
					ss.State = rs1.getInt("IsDeleted");

					if (!userIdStr.isEmpty()) {
						ss.OrgID = 0;
						ss.RootOrgID = 0;
					} else {
						ss.UserType = 0;
					}
					return ss;
				}, session_id);
		return sessions.isEmpty() ? null : sessions.get(0);
	}

	private static struct_session copySession(struct_session src) {
		struct_session copy = new struct_session();
		copy.UserType = src.UserType;
		copy.UserID = src.UserID;
		copy.sUserId = src.sUserId;
		copy.State = src.State;
		copy.UrbanID = src.UrbanID;
		copy.DistrictID = src.DistrictID;
		copy.ProvinceID = src.ProvinceID;
		copy.VillageID = src.VillageID;
		copy.OrgID = src.OrgID;
		copy.RootOrgID = src.RootOrgID;
		copy.JobID = src.JobID;
		copy.SessionID = src.SessionID;
		return copy;
	}
}
