package com.zeqi.application.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

/**
 * MyBatis Mapper配置
 * 扫描 com.zeqi.application.mapper 包下的所有 Mapper接口
 */
@Configuration
@MapperScan({
        "com.zeqi.application.mapper",
        "com.zeqi.application.scoring.mapper",
        "com.zeqi.application.notification.mapper",
        "com.zeqi.application.soe.mapper",
        "com.zeqi.application.wpin.mapper",
        "com.zeqi.application.gxrc.mapper"
})
public class DataMapperConfig {
}
