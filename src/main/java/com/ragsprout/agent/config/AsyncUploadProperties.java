package com.ragsprout.agent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 异步文档处理（大文件上传/导入/重建索引）配置。
 */
@Data
@ConfigurationProperties(prefix = "async-upload")
public class AsyncUploadProperties {
    private boolean enabled = true;
    /** 后台处理线程数（有界） */
    private int workers = 3;
    /** 队列容量，超出时拒绝新任务并提示稍后重试 */
    private int queueCapacity = 100;
    /** 单个任务超时分钟数，超时后标记失败并释放 */
    private int timeoutMinutes = 10;
    /** 超时巡检间隔（秒） */
    private int watchdogIntervalSeconds = 30;
}
