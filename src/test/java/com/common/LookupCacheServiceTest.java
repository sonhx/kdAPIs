package com.common;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LookupCacheServiceTest {

    @Mock
    private JdbcTemplate jdbcTemplate;

    private LookupCacheService cacheService;

    @BeforeEach
    void setUp() {
        cacheService = new LookupCacheService();
        ReflectionTestUtils.setField(cacheService, "jdbcTemplate", jdbcTemplate);
    }

    @Test
    void cachesActiveOrgsAndEvictsOnDemand() {
        List<Map<String, Object>> firstLoad = List.of(Map.of("ID", 1, "Name", "PTIT"));
        List<Map<String, Object>> secondLoad = List.of(Map.of("ID", 1, "Name", "PTIT Updated"));
        when(jdbcTemplate.queryForList(contains("FROM dbo.tbl_org")))
                .thenReturn(firstLoad)
                .thenReturn(secondLoad);

        assertEquals("PTIT", cacheService.getActiveOrgs().get(0).get("Name"));
        assertEquals("PTIT", cacheService.getActiveOrgs().get(0).get("Name"));
        verify(jdbcTemplate, times(1)).queryForList(contains("FROM dbo.tbl_org"));

        cacheService.evictOrgs();
        assertEquals("PTIT Updated", cacheService.getActiveOrgs().get(0).get("Name"));
        verify(jdbcTemplate, times(2)).queryForList(contains("FROM dbo.tbl_org"));
    }

    @Test
    void cachesPersonnelNamesAndFiltersRequestedIdsInMemory() {
        when(jdbcTemplate.queryForList(contains("FROM personnel")))
                .thenReturn(List.of(
                        Map.of("id", 10, "fullname", "Alice"),
                        Map.of("id", 20, "fullname", "Bob")
                ));

        Map<String, String> res1 = cacheService.getPersonnelNames(Set.of("10", "999"));
        Map<String, String> res2 = cacheService.getPersonnelNames(Set.of(" 20 "));

        assertEquals(Map.of("10", "Alice"), res1);
        assertEquals(Map.of("20", "Bob"), res2);
        verify(jdbcTemplate, times(1)).queryForList(contains("FROM personnel"));
    }

    @Test
    void skipsDbQueryWhenPersonnelIdsEmpty() {
        assertTrue(cacheService.getPersonnelNames(Set.of()).isEmpty());
        assertTrue(cacheService.getPersonnelNames(null).isEmpty());
        verifyNoInteractions(jdbcTemplate);
    }

    @Test
    void cachesCampusDefinitionsSeparately() {
        when(jdbcTemplate.queryForList(contains("DEF_CAMPUS_AREA_ASSET_TYPE")))
                .thenReturn(List.of(Map.of("id", 1, "name", "PC", "value", 1)));
        when(jdbcTemplate.queryForList(contains("DEF_CAMPUS_AREA_OWNERTYPE")))
                .thenReturn(List.of(Map.of("id", 1, "name", "School")));

        assertEquals(1, cacheService.getCampusAreaAssetTypes().size());
        assertEquals(1, cacheService.getCampusAreaAssetTypes().size());
        assertEquals(1, cacheService.getCampusAreaOwnerTypes().size());
        assertEquals(1, cacheService.getCampusAreaOwnerTypes().size());

        verify(jdbcTemplate, times(1)).queryForList(contains("DEF_CAMPUS_AREA_ASSET_TYPE"));
        verify(jdbcTemplate, times(1)).queryForList(contains("DEF_CAMPUS_AREA_OWNERTYPE"));

        cacheService.evictDefinitions();
        cacheService.getCampusAreaAssetTypes();
        verify(jdbcTemplate, times(2)).queryForList(contains("DEF_CAMPUS_AREA_ASSET_TYPE"));
    }
}
