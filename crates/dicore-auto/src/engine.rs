//! 自动化规则总调度引擎与写特征安全白名单门禁。

use dicore_protocol::{
    classify_feature_code, AutoAction, BydFeatureId, DiCoreError, FeatureSafetyClass, VehicleState,
};

use crate::cabin_assist::CabinAssistProcessor;
use crate::clock::Clock;
use crate::rule::AutomationConfig;
use crate::turn_signal::TurnSignalBlindSpotFsm;

/// 校验目标特征编码是否属于允许写入的舒适域安全白名单。
///
/// 任何底盘制动、转向力矩、动力系统及只读遥测特征均会被 100% 拒绝写入。
pub fn validate_whitelisted_write(feature_code: u32) -> Result<BydFeatureId, DiCoreError> {
    match (
        BydFeatureId::from_code(feature_code),
        classify_feature_code(feature_code),
    ) {
        (Some(feature), FeatureSafetyClass::ComfortWhitelistedWrite) => Ok(feature),
        (Some(_), FeatureSafetyClass::TelemetryReadOnly) => {
            Err(DiCoreError::UnsafeFeatureBlocked {
                feature_code,
                reason: "该特征属于只读车况遥测信号，禁止反向写入".to_string(),
            })
        }
        _ => Err(DiCoreError::UnsafeFeatureBlocked {
            feature_code,
            reason: "非白名单或底盘行车安全敏感域特征，已被硬件防火墙 100% 拦截".to_string(),
        }),
    }
}

/// DiCore 零 GC 条件联动总调度引擎。
#[derive(Debug, Default, Clone)]
pub struct AutomationEngine {
    /// 联动规则阈值配置。
    config: AutomationConfig,
    /// 低速转向灯防抖与 360 侧视盲区状态机。
    turn_fsm: TurnSignalBlindSpotFsm,
    /// 座舱降音、座椅通风与 STR 待机联动处理器。
    cabin_assist: CabinAssistProcessor,
}

impl AutomationEngine {
    /// 使用默认安全规则参数创建联动引擎。
    pub fn new() -> Self {
        Self::default()
    }

    /// 使用自定义配置创建联动引擎。
    pub fn with_config(config: AutomationConfig) -> Self {
        Self {
            config,
            turn_fsm: TurnSignalBlindSpotFsm::new(),
            cabin_assist: CabinAssistProcessor::new(),
        }
    }

    /// 读取当前引擎配置只读引用。
    pub fn config(&self) -> &AutomationConfig {
        &self.config
    }

    /// 使用注入的 [`Clock`] 评估当前车况快照，返回本周期产生的所有联动动作。
    pub fn evaluate_with_clock(
        &mut self,
        state: &VehicleState,
        clock: &dyn Clock,
    ) -> Vec<AutoAction> {
        self.evaluate_at(state, clock.now_ms())
    }

    /// 在指定逻辑时间戳（ms）评估当前车况快照，返回确定性联动动作列表。
    pub fn evaluate_at(&mut self, state: &VehicleState, now_ms: u64) -> Vec<AutoAction> {
        let mut actions = Vec::new();
        self.turn_fsm
            .evaluate(state, now_ms, &self.config, &mut actions);
        self.cabin_assist
            .evaluate(state, &self.config, &mut actions);
        actions
    }
}

#[cfg(test)]
#[path = "auto_tests.rs"]
mod tests;
