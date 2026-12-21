package com.evidencevault;

import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import com.session.SessionService;
import com.session.struct_session;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;

@Component
public class EvidenceVaultAuthHelper {

    public static final String SCOPE_PUBLIC = "INSTITUTE_PUBLIC";
    public static final String SCOPE_DEPT = "DEPT_ONLY";
    public static final String SCOPE_TTKT = "INTERNAL_TTKT";

    @Autowired
    private SessionService sessionService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    public String extractSessionId(HttpServletRequest request, String explicitSessionId) {
        if (explicitSessionId != null && !explicitSessionId.isBlank()) {
            return explicitSessionId.trim();
        }
        if (request == null) {
            return null;
        }
        String headerSession = request.getHeader("X-Session-Id");
        if (headerSession != null && !headerSession.isBlank()) {
            return headerSession.trim();
        }
        String authHeader = request.getHeader("Authorization");
        if (authHeader != null && authHeader.toLowerCase(Locale.ROOT).startsWith("bearer ")) {
            String token = authHeader.substring(7).trim();
            if (!token.isEmpty()) {
                return token;
            }
        }
        String paramSession = request.getParameter("session_id");
        if (paramSession != null && !paramSession.isBlank()) {
            return paramSession.trim();
        }
        Cookie[] cookies = request.getCookies();
        if (cookies != null) {
            for (Cookie c : cookies) {
                if ("qa_sso_session_id".equals(c.getName()) || "kd_session_id".equals(c.getName())) {
                    if (c.getValue() != null && !c.getValue().isBlank()) {
                        return c.getValue().trim();
                    }
                }
            }
        }
        return null;
    }

    public VaultCallerContext resolveCaller(HttpServletRequest request, String explicitSessionId) {
        String sessionId = extractSessionId(request, explicitSessionId);
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        struct_session sst = sessionService.getSessionInfo(sessionId);
        if (sst == null) {
            return null;
        }
        String userIdStr = (sst.sUserId != null && !sst.sUserId.isBlank())
                ? sst.sUserId.trim()
                : String.valueOf(sst.UserID);

        String email = "";
        String fullname = "";
        String roleCode = "";
        boolean isAdmin = false;
        String orgId = "";
        String orgName = "";

        try {
            List<Map<String, Object>> userRows = jdbcTemplate.queryForList(
                "SELECT TOP 1 CAST(ID AS VARCHAR(100)) AS id, Email, role_code, IsAdmin " +
                "FROM dbo.users WITH (NOLOCK) " +
                "WHERE CAST(ID AS VARCHAR(100)) = ? AND (IsDeleted IS NULL OR IsDeleted = 0)",
                userIdStr
            );
            if (!userRows.isEmpty()) {
                Map<String, Object> u = userRows.get(0);
                email = str(u.get("Email"));
                roleCode = str(u.get("role_code")).toUpperCase(Locale.ROOT);
                Object rawAdmin = u.get("IsAdmin");
                isAdmin = rawAdmin instanceof Number && ((Number) rawAdmin).intValue() == 1;
            }
        } catch (Exception ignored) {}

        try {
            List<Map<String, Object>> pRows;
            if (!email.isBlank()) {
                pRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 p.fullname, p.emailCanBo, p.email, " +
                    "       COALESCE(NULLIF(LTRIM(RTRIM(p.donViL3Id)), ''), p.donViChinhId) AS org_id, " +
                    "       o.ten AS org_name " +
                    "FROM dbo.personnel p WITH (NOLOCK) " +
                    "LEFT JOIN dbo.orgs o WITH (NOLOCK) ON CAST(o.id AS VARCHAR(100)) = COALESCE(NULLIF(LTRIM(RTRIM(p.donViL3Id)), ''), p.donViChinhId) " +
                    "WHERE (p.isDeleted IS NULL OR p.isDeleted = 0) " +
                    "  AND (CAST(p.id AS VARCHAR(100)) = ? OR LOWER(p.emailCanBo) = LOWER(?) OR LOWER(p.email) = LOWER(?))",
                    userIdStr, email, email
                );
            } else {
                pRows = jdbcTemplate.queryForList(
                    "SELECT TOP 1 p.fullname, p.emailCanBo, p.email, " +
                    "       COALESCE(NULLIF(LTRIM(RTRIM(p.donViL3Id)), ''), p.donViChinhId) AS org_id, " +
                    "       o.ten AS org_name " +
                    "FROM dbo.personnel p WITH (NOLOCK) " +
                    "LEFT JOIN dbo.orgs o WITH (NOLOCK) ON CAST(o.id AS VARCHAR(100)) = COALESCE(NULLIF(LTRIM(RTRIM(p.donViL3Id)), ''), p.donViChinhId) " +
                    "WHERE (p.isDeleted IS NULL OR p.isDeleted = 0) AND CAST(p.id AS VARCHAR(100)) = ?",
                    userIdStr
                );
            }
            if (!pRows.isEmpty()) {
                Map<String, Object> p = pRows.get(0);
                fullname = str(p.get("fullname"));
                if (email.isBlank()) {
                    email = !str(p.get("emailCanBo")).isBlank() ? str(p.get("emailCanBo")) : str(p.get("email"));
                }
                orgId = str(p.get("org_id"));
                orgName = str(p.get("org_name"));
            }
        } catch (Exception ignored) {}

        boolean ttktOrAdmin = computeIsTtktOrAdmin(roleCode, isAdmin, email, orgName);
        return new VaultCallerContext(
            userIdStr,
            sst.UserID,
            email,
            fullname,
            roleCode,
            isAdmin,
            orgId,
            orgName,
            ttktOrAdmin
        );
    }

    public static boolean computeIsTtktOrAdmin(String roleCode, boolean isAdminFlag, String email, String orgName) {
        if (isAdminFlag) return true;
        String rc = roleCode != null ? roleCode.trim().toUpperCase(Locale.ROOT) : "";
        if ("ADMIN".equals(rc) || "CAN_BO_DBCL".equals(rc) || "LANH_DAO_HV".equals(rc)) {
            return true;
        }
        String em = email != null ? email.trim().toLowerCase(Locale.ROOT) : "";
        if ("admin@ptit.edu.vn".equals(em) || "sonhx@ptit.edu.vn".equals(em)) {
            return true;
        }
        String org = orgName != null ? orgName.toLowerCase(Locale.ROOT) : "";
        return org.contains("khảo thí") || org.contains("khao thi") || org.contains("ttkt") || org.contains("đbcl") || org.contains("đảm bảo chất lượng");
    }

    public static boolean canViewAsset(VaultCallerContext caller, String visibilityScope, String ownerOrgId, String createdBy) {
        if (caller == null) return false;
        String scope = normalizeScope(visibilityScope);
        if (SCOPE_TTKT.equals(scope)) {
            return caller.isTtktOrAdmin();
        }
        if (SCOPE_DEPT.equals(scope)) {
            if (caller.isTtktOrAdmin()) return true;
            if (createdBy != null && !createdBy.isBlank() && createdBy.equalsIgnoreCase(caller.getUserId())) {
                return true;
            }
            if (createdBy != null && !createdBy.isBlank() && !caller.getEmail().isBlank() && createdBy.equalsIgnoreCase(caller.getEmail())) {
                return true;
            }
            return ownerOrgId != null && !ownerOrgId.isBlank() && !caller.getOrgId().isBlank()
                    && ownerOrgId.trim().equalsIgnoreCase(caller.getOrgId().trim());
        }
        return true;
    }

    public static boolean canModifyAsset(VaultCallerContext caller, String createdBy, String currentVisibilityScope, String ownerOrgId) {
        if (caller == null) return false;
        if (caller.isTtktOrAdmin()) return true;
        if (SCOPE_TTKT.equals(normalizeScope(currentVisibilityScope))) {
            return false;
        }
        if (createdBy != null && !createdBy.isBlank()) {
            if (createdBy.equalsIgnoreCase(caller.getUserId())) return true;
            if (!caller.getEmail().isBlank() && createdBy.equalsIgnoreCase(caller.getEmail())) return true;
        }
        return false;
    }

    public static String normalizeScope(String raw) {
        if (raw == null || raw.isBlank()) return SCOPE_PUBLIC;
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if (SCOPE_TTKT.equals(s)) return SCOPE_TTKT;
        if (SCOPE_DEPT.equals(s)) return SCOPE_DEPT;
        return SCOPE_PUBLIC;
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString().trim();
    }
}
