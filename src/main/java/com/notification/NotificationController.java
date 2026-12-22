package com.notification;

import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import com.session.SessionService;
import com.session.struct_session;

@RestController
@RequestMapping("/api/notifications")
public class NotificationController {

    private static final String SESSION_COOKIE_NAME = "qa_sso_session_id";

    @Autowired
    private NotificationExtend notificationExtend;

    @Autowired
    private SessionService sessionService;

    private String extractSessionId(HttpServletRequest request, JSONObject jin) {
        if (request != null) {
            String authHeader = request.getHeader("Authorization");
            if (authHeader != null && authHeader.regionMatches(true, 0, "Bearer ", 0, 7)) {
                String bearer = authHeader.substring(7).trim();
                if (!bearer.isEmpty()) return bearer;
            }
            String xSession = request.getHeader("X-Session-Id");
            if (xSession != null && !xSession.isBlank()) {
                return xSession.trim();
            }
            Cookie[] cookies = request.getCookies();
            if (cookies != null) {
                for (Cookie c : cookies) {
                    if (SESSION_COOKIE_NAME.equals(c.getName()) && c.getValue() != null && !c.getValue().isBlank()) {
                        return c.getValue().trim();
                    }
                }
            }
        }
        if (jin != null && jin.has("session_id") && !jin.isNull("session_id")) {
            String bodySid = jin.optString("session_id", "").trim();
            if (!bodySid.isEmpty()) return bodySid;
        }
        return null;
    }

    private String resolveAuthenticatedUserId(HttpServletRequest request, JSONObject jin) {
        String sessionId = extractSessionId(request, jin);
        if (sessionId == null || sessionId.isBlank()) {
            return null;
        }
        struct_session sst = sessionService.getSessionInfo(sessionId);
        if (sst != null && sst.UserID > 0) {
            return String.valueOf(sst.UserID);
        }
        return null;
    }

    private String unauthorizedResponse() {
        JSONObject jout = new JSONObject();
        jout.put("code", 401);
        jout.put("description", "Chưa đăng nhập hoặc phiên làm việc đã hết hạn");
        return jout.toString();
    }

    /**
     * Server-Sent Events (SSE) real-time push endpoint for live notification updates.
     * Authenticates via Authorization Bearer header, X-Session-Id header, or HttpOnly/SSO session cookie.
     */
    @GetMapping(value = "/subscribe", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> subscribe(HttpServletRequest request) {
        String userId = resolveAuthenticatedUserId(request, null);
        if (userId == null) {
            return ResponseEntity.status(HttpStatus.UNAUTHORIZED).build();
        }
        return ResponseEntity.ok(notificationExtend.subscribeUser(userId));
    }

    @RequestMapping(value = "/list", method = {RequestMethod.GET, RequestMethod.POST}, produces = "application/json;charset=UTF-8")
    public String getUserNotifications(
            HttpServletRequest request,
            @RequestBody(required = false) String sReq,
            @RequestParam(value = "category", required = false) String paramCategory,
            @RequestParam(value = "unread_only", required = false) Boolean paramUnreadOnly,
            @RequestParam(value = "page", required = false) Integer paramPage,
            @RequestParam(value = "page_size", required = false) Integer paramPageSize) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            if (paramCategory != null && !paramCategory.isBlank()) jin.put("category", paramCategory);
            if (paramUnreadOnly != null) jin.put("unread_only", paramUnreadOnly);
            if (paramPage != null) jin.put("page", paramPage);
            if (paramPageSize != null) jin.put("page_size", paramPageSize);

            String category = jin.has("category") ? jin.getString("category") : "ALL";
            Boolean unreadOnly = jin.has("unread_only") ? jin.getBoolean("unread_only") : false;
            int page = jin.has("page") ? jin.getInt("page") : 1;
            int pageSize = jin.has("page_size") ? jin.getInt("page_size") : 15;

            JSONObject data = notificationExtend.getUserNotifications(userId, category, unreadOnly, page, pageSize);
            return data.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    @RequestMapping(value = "/unread-count", method = {RequestMethod.GET, RequestMethod.POST}, produces = "application/json;charset=UTF-8")
    public String getUnreadCount(
            HttpServletRequest request,
            @RequestBody(required = false) String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = (sReq != null && !sReq.isBlank()) ? new JSONObject(sReq) : new JSONObject();
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            int count = notificationExtend.getUnreadCount(userId);
            jout.put("code", 200);
            jout.put("unread_count", count);
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("unread_count", 0);
            return jout.toString();
        }
    }

    @PostMapping(value = "/mark-read", produces = "application/json;charset=UTF-8")
    public String markAsRead(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            Object rawDeliveryId = jin.has("delivery_id") ? jin.get("delivery_id") : null;
            if (rawDeliveryId == null) {
                jout.put("code", 400);
                jout.put("description", "Thiếu delivery_id");
                return jout.toString();
            }
            String deliveryIdsStr = String.valueOf(rawDeliveryId);

            boolean ok = notificationExtend.markAsRead(userId, deliveryIdsStr);
            jout.put("code", ok ? 200 : 400);
            jout.put("description", ok ? "Thành công" : "Không thể cập nhật trạng thái");
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    @PostMapping(value = "/mark-all-read", produces = "application/json;charset=UTF-8")
    public String markAllAsRead(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            boolean ok = notificationExtend.markAllAsRead(userId);
            jout.put("code", ok ? 200 : 500);
            jout.put("description", ok ? "Thành công" : "Lỗi cập nhật");
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    @PostMapping(value = "/delete", produces = "application/json;charset=UTF-8")
    public String deleteNotification(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            Object rawDeliveryId = jin.has("delivery_id") ? jin.get("delivery_id") : null;
            if (rawDeliveryId == null) {
                jout.put("code", 400);
                jout.put("description", "Thiếu delivery_id");
                return jout.toString();
            }
            String deliveryIdsStr = String.valueOf(rawDeliveryId);

            boolean ok = notificationExtend.deleteNotification(userId, deliveryIdsStr);
            jout.put("code", ok ? 200 : 400);
            jout.put("description", ok ? "Thành công" : "Không thể xóa thông báo");
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    @PostMapping(value = "/get-preferences", produces = "application/json;charset=UTF-8")
    public String getUserPreferences(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            JSONObject prefs = notificationExtend.getUserPreferences(userId);
            return prefs.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    @PostMapping(value = "/save-preferences", produces = "application/json;charset=UTF-8")
    public String saveUserPreferences(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String userId = resolveAuthenticatedUserId(request, jin);
            if (userId == null) {
                return unauthorizedResponse();
            }

            boolean ok = notificationExtend.saveUserPreferences(userId, jin);
            jout.put("code", ok ? 200 : 500);
            jout.put("description", ok ? "Lưu cài đặt thông báo cá nhân thành công!" : "Lỗi khi lưu cài đặt");
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi xử lý: " + e.getMessage());
            return jout.toString();
        }
    }

    /**
     * Test endpoint: Triggers real-time notifications to test Notification Center.
     */
    @PostMapping(value = "/test-trigger", produces = "application/json;charset=UTF-8")
    public String triggerTestNotification(HttpServletRequest request, @RequestBody String sReq) {
        JSONObject jout = new JSONObject();
        try {
            JSONObject jin = new JSONObject(sReq);
            String currentUserId = resolveAuthenticatedUserId(request, jin);
            if (currentUserId == null) {
                return unauthorizedResponse();
            }

            String customTitle = jin.has("title") ? jin.getString("title") : "Thông báo thử nghiệm E-IQA";
            String customMsg = jin.has("message") ? jin.getString("message") : "Đây là thông báo thử nghiệm thời gian thực từ hệ thống E-IQA.";
            String targetRole = jin.has("role") ? jin.getString("role") : "ALL";

            Long nId = notificationExtend.dispatchNotification(
                "TEST_EVENT_" + System.currentTimeMillis(),
                jin.has("category") ? jin.getString("category") : "KPI",
                jin.has("severity") ? jin.getString("severity") : "danger",
                customTitle,
                customMsg,
                targetRole,
                null,
                "KPI_DATA",
                "TEST_01",
                "/dashboard",
                currentUserId,
                java.util.Collections.singletonList(currentUserId)
            );

            jout.put("code", 200);
            jout.put("description", "Đã bắn thông báo thử nghiệm thành công!");
            jout.put("notification_id", nId);
            return jout.toString();
        } catch (Exception e) {
            jout.put("code", 500);
            jout.put("description", "Lỗi bắn thử nghiệm: " + e.getMessage());
            return jout.toString();
        }
    }
}
