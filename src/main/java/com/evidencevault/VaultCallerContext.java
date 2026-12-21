package com.evidencevault;

public class VaultCallerContext {
    private final String userId;
    private final int numericUserId;
    private final String email;
    private final String fullname;
    private final String roleCode;
    private final boolean adminFlag;
    private final String orgId;
    private final String orgName;
    private final boolean ttktOrAdmin;

    public VaultCallerContext(
            String userId,
            int numericUserId,
            String email,
            String fullname,
            String roleCode,
            boolean adminFlag,
            String orgId,
            String orgName,
            boolean ttktOrAdmin) {
        this.userId = userId != null ? userId : "";
        this.numericUserId = numericUserId;
        this.email = email != null ? email : "";
        this.fullname = fullname != null ? fullname : "";
        this.roleCode = roleCode != null ? roleCode : "";
        this.adminFlag = adminFlag;
        this.orgId = orgId != null ? orgId : "";
        this.orgName = orgName != null ? orgName : "";
        this.ttktOrAdmin = ttktOrAdmin;
    }

    public String getUserId() { return userId; }
    public int getNumericUserId() { return numericUserId; }
    public String getEmail() { return email; }
    public String getFullname() { return fullname; }
    public String getRoleCode() { return roleCode; }
    public boolean isAdminFlag() { return adminFlag; }
    public String getOrgId() { return orgId; }
    public String getOrgName() { return orgName; }
    public boolean isTtktOrAdmin() { return ttktOrAdmin; }

    public String getDisplayName() {
        if (!fullname.isBlank()) return fullname;
        if (!email.isBlank()) return email;
        return userId;
    }
}
