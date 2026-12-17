package com.srm.config;

import cn.dev33.satoken.dao.SaTokenDao;
import cn.dev33.satoken.dao.SaTokenDaoForRedisson;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Sa-Token 配置。
 *
 * 登录态从 JWT 迁移到 Sa-Token，并将会话持久化到项目已有的 Redisson 实例，
 * 避免另起一套 Redis 连接。
 */
@Configuration
public class SaTokenConfig {

    /**
     * 使用已有 RedissonClient 作为 Sa-Token 的持久化层。
     */
    @Bean
    public SaTokenDao saTokenDao(RedissonClient redissonClient) {
        return new SaTokenDaoForRedisson(redissonClient);
    }
}
