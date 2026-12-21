package com.evidencevault;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.jupiter.api.Test;

class EvidenceVaultLogicTest {

    @Test
    void testVisibilityScopePermissions() {
        VaultCallerContext normalUser = new VaultCallerContext(
            "100", 100, "gv@ptit.edu.vn", "Giang Vien", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );
        VaultCallerContext sameOrgPeer = new VaultCallerContext(
            "101", 101, "peer@ptit.edu.vn", "Peer", "CHUYEN_VIEN", false, "ORG_CNTT", "Khoa CNTT", false
        );
        VaultCallerContext otherOrgUser = new VaultCallerContext(
            "102", 102, "other@ptit.edu.vn", "Other", "CHUYEN_VIEN", false, "ORG_DT", "Khoa Dien tu", false
        );
        VaultCallerContext ttktUser = new VaultCallerContext(
            "200", 200, "qa@ptit.edu.vn", "Can bo TTKT", "CAN_BO_DBCL", false, "ORG_TTKT", "Trung tâm Khảo thí & ĐBCLGD", true
        );
        VaultCallerContext adminUser = new VaultCallerContext(
            "1", 1, "admin@ptit.edu.vn", "Admin", "ADMIN", true, "ORG_ADM", "Admin", true
        );

        // INSTITUTE_PUBLIC -> visible to all
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(normalUser, "INSTITUTE_PUBLIC", "ORG_DT", "102"));

        // DEPT_ONLY -> visible to owner, same org, TTKT, Admin; hidden from other org
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(normalUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(sameOrgPeer, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(otherOrgUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(ttktUser, "DEPT_ONLY", "ORG_CNTT", "100"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(adminUser, "DEPT_ONLY", "ORG_CNTT", "100"));

        // INTERNAL_TTKT -> visible ONLY to TTKT / Admin
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(normalUser, "INTERNAL_TTKT", "ORG_CNTT", "100"));
        assertFalse(EvidenceVaultAuthHelper.canViewAsset(otherOrgUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(ttktUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));
        assertTrue(EvidenceVaultAuthHelper.canViewAsset(adminUser, "INTERNAL_TTKT", "ORG_TTKT", "200"));

        // Modify rules: non-TTKT cannot modify INTERNAL_TTKT even if creator matches
        assertFalse(EvidenceVaultAuthHelper.canModifyAsset(normalUser, "100", "INTERNAL_TTKT", "ORG_CNTT"));
        assertTrue(EvidenceVaultAuthHelper.canModifyAsset(ttktUser, "100", "INTERNAL_TTKT", "ORG_CNTT"));
        assertTrue(EvidenceVaultAuthHelper.canModifyAsset(normalUser, "100", "INSTITUTE_PUBLIC", "ORG_CNTT"));
        assertFalse(EvidenceVaultAuthHelper.canModifyAsset(otherOrgUser, "100", "INSTITUTE_PUBLIC", "ORG_CNTT"));
    }

    @Test
    void testComputeIsTtktOrAdmin() {
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("ADMIN", false, "x@ptit.edu.vn", "Khoa CNTT"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CAN_BO_DBCL", false, "x@ptit.edu.vn", "Phòng Đào tạo"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", false, "x@ptit.edu.vn", "Trung tâm Khảo thí & ĐBCLGD"));
        assertTrue(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", true, "x@ptit.edu.vn", "Khoa CNTT"));
        assertFalse(EvidenceVaultAuthHelper.computeIsTtktOrAdmin("CHUYEN_VIEN", false, "gv@ptit.edu.vn", "Khoa Công nghệ thông tin"));
    }

    @Test
    void testDynamicCodeGenerator() {
        assertEquals("AUN_QA", DynamicCodeGenerator.detectPattern("AUN-QA", "AUN-QA v4.0"));
        assertEquals("ASIIN", DynamicCodeGenerator.detectPattern("", "ASIIN ESG 2024"));
        assertEquals("QAA", DynamicCodeGenerator.detectPattern("QAA-IPA", ""));
        assertEquals("MOET", DynamicCodeGenerator.detectPattern("TT04", "Thông tư 04/2025"));

        // MOET sequential
        List<String> moetExisting = Arrays.asList("H1.01.01.01", "H1.01.01.02", "H1.01.02.01");
        assertEquals("H1.01.01.03", DynamicCodeGenerator.suggestNextCode("MOET", "1.1", "01.01", moetExisting));

        // AUN-QA sequential
        List<String> aunExisting = Arrays.asList("Exhibit 1.1.1", "Exhibit 1.1.2");
        assertEquals("Exhibit 1.1.3", DynamicCodeGenerator.suggestNextCode("AUN_QA", "1.1", "01.01", aunExisting));

        // ASIIN sequential
        List<String> asiinExisting = Arrays.asList("Appendix 1", "Appendix 2");
        assertEquals("Appendix 3", DynamicCodeGenerator.suggestNextCode("ASIIN", "1.1", "01.01", asiinExisting));

        // QAA sequential
        List<String> qaaExisting = Arrays.asList("EV01", "EV02", "EV09");
        assertEquals("EV10", DynamicCodeGenerator.suggestNextCode("QAA", "1.1", "01.01", qaaExisting));

        // Empty list
        assertEquals("H2.02.03.01", DynamicCodeGenerator.suggestNextCode("MOET", "2.3", "02.03", Collections.emptyList()));
        assertEquals("Exhibit 3.2.1", DynamicCodeGenerator.suggestNextCode("AUN_QA", "3.2", "", Collections.emptyList()));
        assertEquals("EV01", DynamicCodeGenerator.suggestNextCode("QAA", "1.1", "", Collections.emptyList()));
    }
}
