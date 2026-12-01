package com.pab.ficc.ibp.modelgate.server.domain.entity;

import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/** 单个指标端点一轮的采样状态和规范化指标。时间统一为 Unix 毫秒。 */
@Data
@TableName("mg_model_metric_sample")
public class ModelMetricSampleEntity {
    private String deploymentId;
    private String endpointId;
    private long sampledAt;
    private String status;
    private Integer waiting;
    private Integer running;
    private Double firstTokenP95Ms;
    private String firstTokenBuckets;
}
