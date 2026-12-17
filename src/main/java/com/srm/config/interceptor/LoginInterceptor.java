package com.srm.config.interceptor;

import cn.dev33.satoken.exception.NotLoginException;
import cn.dev33.satoken.stp.StpUtil;
import com.srm.common.util.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;


@Component
public class LoginInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(LoginInterceptor.class);

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws Exception {
        // 清理线程池复用可能残留的上一次上下文，避免串号
        UserContext.clear();

        // OPTIONS 预检请求直接放行
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        // 1. Sa-Token 登录校验（token 已过期 / 无效 / 被顶下线等都会抛出 NotLoginException）
        try {
            StpUtil.checkLogin();
        } catch (NotLoginException e) {
            log.warn("登录校验失败: type={}, message={}", e.getType(), e.getMessage());
            writeJson(response, 401, buildNotLoginMessage(e));
            return false;
        }

        // 2. 从 Sa-Token 读取当前登录用户信息
        Long userId = StpUtil.getLoginIdAsLong();
        Object isAdminObj = StpUtil.getSession().get("isAdmin");
        Integer isAdmin = isAdminObj == null ? null : Integer.valueOf(isAdminObj.toString());

        // 3. 写入当前登录用户上下文（供 Service 层取当前用户 / 归属校验）
        UserContext.set(userId, isAdmin);

        // 4. 管理员权限校验（知识库等管理功能）
        if (isAdminRequired(request.getRequestURI())) {
            if (isAdmin == null || isAdmin != 1) {
                log.warn("用户 {} 无管理员权限，拒绝访问: {}", userId, request.getRequestURI());
                writeJson(response, 403, "无权限，仅管理员可操作");
                return false;
            }
        }

        return true;
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler, Exception ex) {
        UserContext.clear();
    }

    /** 需要管理员权限的路径（知识库管理） */
    private boolean isAdminRequired(String uri) {
        return uri != null && uri.startsWith("/api/rag/");
    }

    private String buildNotLoginMessage(NotLoginException e) {
        String type = e.getType();
        if (NotLoginException.NOT_TOKEN.equals(type)) {
            return "未登录，请先登录";
        }
        if (NotLoginException.INVALID_TOKEN.equals(type)) {
            return "Token无效或已过期，请重新登录";
        }
        if (NotLoginException.TOKEN_TIMEOUT.equals(type) || NotLoginException.TOKEN_FREEZE.equals(type)) {
            return "登录已过期，请重新登录";
        }
        if (NotLoginException.BE_REPLACED.equals(type) || NotLoginException.KICK_OUT.equals(type)) {
            return "账号已在其他设备登录，请重新登录";
        }
        if (NotLoginException.NO_PREFIX.equals(type)) {
            return "请求头缺少 Bearer 前缀";
        }
        return "未登录或登录已过期，请重新登录";
    }

    private void writeJson(HttpServletResponse response, int status, String message) throws Exception {
        response.setContentType("application/json;charset=UTF-8");
        response.setStatus(status);
        response.getWriter().write("{\"code\":" + status + ",\"message\":\"" + message + "\"}");
        response.getWriter().flush();
    }
}
