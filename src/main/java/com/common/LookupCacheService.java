package com.common;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;

/**
 * Shared Caffeine-backed cache for static and slow-changing lookup tables
 * (tbl_org, DEF_CAMPUS_AREA_* definitions, and personnel id -> fullname).
 */
@Service
public class LookupCacheService {

    private static final String KEY_ACTIVE_ORGS = "active_orgs";
    private static final String KEY_PERSONNEL_NAMES = "personnel_names";
    private static final String KEY_ASSET_TYPES = "campus_asset_types";
    private static final String KEY_OWNER_TYPES = "campus_owner_types";

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final Cache<String, List<Map<String, Object>>> orgCache = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(10)
            .build();

    private final Cache<String, Map<String, String>> personnelNameCache = Caffeine.newBuilder()
            .expireAfterWrite(5, TimeUnit.MINUTES)
            .maximumSize(10)
            .build();

    private final Cache<String, List<Map<String, Object>>> definitionCache = Caffeine.newBuilder()
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .maximumSize(20)
            .build();

    /**
     * Returns all active rows from dbo.tbl_org ordered by OrderID ASC.
     */
    public List<Map<String, Object>> getActiveOrgs() {
        List<Map<String, Object>> cached = orgCache.getIfPresent(KEY_ACTIVE_ORGS);
        if (cached != null) {
            return cached;
        }
        String sql = "SELECT ID, ParentID, OrderID, Code, Name, Description, IsCsdt, Url, Logo, Hotline, Email "
                + "FROM dbo.tbl_org "
                + "WHERE (IsDeleted IS NULL OR IsDeleted = '0') "
                + "ORDER BY OrderID ASC";
        List<Map<String, Object>> rows = Collections.unmodifiableList(jdbcTemplate.queryForList(sql));
        orgCache.put(KEY_ACTIVE_ORGS, rows);
        return rows;
    }

    public void evictOrgs() {
        orgCache.invalidateAll();
    }

    /**
     * Returns active personnel fullname lookup for the requested IDs, backed by a 5-minute cache
     * of active personnel rows (avoiding repeated non-SARGable CAST(id AS VARCHAR) IN (...) scans).
     */
    public Map<String, String> getPersonnelNames(Set<String> ids) {
        Map<String, String> result = new HashMap<>();
        if (ids == null || ids.isEmpty()) {
            return result;
        }
        Map<String, String> allNames = getAllPersonnelNames();
        for (String id : ids) {
            if (id != null) {
                String trimmed = id.trim();
                String name = allNames.get(trimmed);
                if (name != null) {
                    result.put(trimmed, name);
                }
            }
        }
        return result;
    }

    private Map<String, String> getAllPersonnelNames() {
        Map<String, String> cached = personnelNameCache.getIfPresent(KEY_PERSONNEL_NAMES);
        if (cached != null) {
            return cached;
        }
        Map<String, String> loaded = new HashMap<>();
        try {
            List<Map<String, Object>> rows = jdbcTemplate.queryForList(
                    "SELECT id, fullname FROM personnel WHERE isDeleted = 0");
            for (Map<String, Object> r : rows) {
                if (r.get("id") != null && r.get("fullname") != null) {
                    loaded.put(r.get("id").toString().trim(), r.get("fullname").toString());
                }
            }
            Map<String, String> unmodifiable = Collections.unmodifiableMap(loaded);
            personnelNameCache.put(KEY_PERSONNEL_NAMES, unmodifiable);
            return unmodifiable;
        } catch (Exception e) {
            e.printStackTrace();
            return Collections.emptyMap();
        }
    }

    public void evictPersonnelNames() {
        personnelNameCache.invalidateAll();
    }

    /**
     * Returns active rows from DEF_CAMPUS_AREA_ASSET_TYPE (ID, Value, Name).
     */
    public List<Map<String, Object>> getCampusAreaAssetTypes() {
        List<Map<String, Object>> cached = definitionCache.getIfPresent(KEY_ASSET_TYPES);
        if (cached != null) {
            return cached;
        }
        List<Map<String, Object>> rows = Collections.unmodifiableList(jdbcTemplate.queryForList(
                "SELECT ID AS id, Name AS name, Value AS value "
                + "FROM DEF_CAMPUS_AREA_ASSET_TYPE "
                + "WHERE (IsDeleted = 0 OR IsDeleted IS NULL)"));
        definitionCache.put(KEY_ASSET_TYPES, rows);
        return rows;
    }

    /**
     * Returns active rows from DEF_CAMPUS_AREA_OWNERTYPE (id, name).
     */
    public List<Map<String, Object>> getCampusAreaOwnerTypes() {
        List<Map<String, Object>> cached = definitionCache.getIfPresent(KEY_OWNER_TYPES);
        if (cached != null) {
            return cached;
        }
        List<Map<String, Object>> rows = Collections.unmodifiableList(jdbcTemplate.queryForList(
                "SELECT ID AS id, Name AS name "
                + "FROM DEF_CAMPUS_AREA_OWNERTYPE "
                + "WHERE (IsDeleted IS NULL OR IsDeleted = '0')"));
        definitionCache.put(KEY_OWNER_TYPES, rows);
        return rows;
    }

    public void evictDefinitions() {
        definitionCache.invalidateAll();
    }
}
