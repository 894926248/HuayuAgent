//! Minimize estimated uncached input cost plus quadratic distortion of the
//! removed fraction. Inputs are measured on finalized history only; no model
//! tokenizer, prices, or cache-hit assumptions are hardcoded here.
use huayu_agent_types::ErrorCode;

#[derive(Clone, Copy, Debug)]
pub struct RateDistortion {
    retained: f64,
}
impl RateDistortion {
    pub fn new(
        history_tokens: usize,
        cost_per_token: f64,
        cache_hit_ratio: f64,
        distortion_cost: f64,
    ) -> Result<Self, ErrorCode> {
        let cost = history_tokens as f64 * cost_per_token;
        if !cost.is_finite()
            || cost_per_token < 0.0
            || !(0.0..=1.0).contains(&cache_hit_ratio)
            || !distortion_cost.is_finite()
            || distortion_cost <= 0.0
        {
            return Err(ErrorCode::InvalidArgument);
        }
        // J(c) = cost * (1-hit) * c + distortion_cost * (1-c)^2.
        let retained = (1.0 - cost * (1.0 - cache_hit_ratio) * 0.5 / distortion_cost).max(0.0);
        Ok(Self { retained })
    }
    pub fn rd_c_star(self) -> f64 {
        self.retained
    }
}
#[derive(Clone, Copy, Debug, Default)]
pub struct Compaction {
    pub auto_sweetspot_compaction: bool,
    pub observation: Option<RateDistortion>,
}
impl Compaction {
    pub(crate) fn budget(self, available: usize, history_bytes: usize) -> Result<usize, ErrorCode> {
        if !self.auto_sweetspot_compaction {
            return Ok(available);
        }
        let c = self
            .observation
            .ok_or(ErrorCode::InvalidArgument)?
            .rd_c_star();
        Ok(available.min((history_bytes as f64 * c).ceil() as usize))
    }
}
