package com.srm.modules.user.controller;

import cn.dev33.satoken.stp.StpUtil;
import cn.dev33.satoken.stp.parameter.SaLoginParameter;
import com.srm.common.Result;
import com.srm.common.exception.BusinessException;
import com.srm.modules.user.dto.LoginDTO;
import com.srm.modules.user.entity.User;
import com.srm.modules.user.service.UserService;
import com.srm.modules.user.vo.LoginVO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import at.favre.lib.crypto.bcrypt.BCrypt;
import org.springframework.beans.BeanUtils;
import org.springframework.web.bind.annotation.*;

@Tag(name = "登录认证")
@RestController
@RequestMapping("/api/auth")
@RequiredArgsConstructor
public class AuthController {

    private final UserService userService;

    @Operation(summary = "用户登录")
    @PostMapping("/login")
    public Result<LoginVO> login(@Valid @RequestBody LoginDTO dto) {
        // 1. 查用户
        User user = userService.getByUsername(dto.getUsername());
        if (user == null) {
            throw new BusinessException(401, "用户名或密码错误");
        }

        // 2. 验密码（BCrypt）
        BCrypt.Result result = BCrypt.verifyer().verify(dto.getPassword().toCharArray(), user.getPassword());
        if (!result.verified) {
            throw new BusinessException(401, "用户名或密码错误");
        }

        // 3. 验状态
        if (user.getStatus() == 0) {
            throw new BusinessException(403, "账号已被禁用，请联系管理员");
        }

        // 4. Sa-Token 登录（isConcurrent=false：新登录挤掉旧登录，实现单设备登录）
        StpUtil.login(user.getId(), new SaLoginParameter()
                .setIsConcurrent(false)
                .setIsShare(false));

        // 5. 将业务字段写入 Account-Session，后续从 StpUtil.getSession() 读取
        StpUtil.getSession().set("username", user.getUsername());
        StpUtil.getSession().set("isAdmin", user.getIsAdmin());

        // 6. 构造响应（token 保持裸 token，前端仍按 Bearer 前缀拼接请求头）
        LoginVO vo = new LoginVO();
        BeanUtils.copyProperties(user, vo);
        vo.setToken(StpUtil.getTokenInfo().getTokenValue());
        vo.setUserId(user.getId());

        return Result.ok("登录成功", vo);
    }

    @Operation(summary = "用户退出")
    @PostMapping("/logout")
    public Result<String> logout() {
        if (StpUtil.isLogin()) {
            StpUtil.logout();
        }
        return Result.ok("已退出");
    }
}
