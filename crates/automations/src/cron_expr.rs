use crate::error::AutomationError;
use serde::{Deserialize, Serialize};
use std::fmt;
use std::str::FromStr;

const MS_PER_MINUTE: i64 = 60_000;
const MINUTES_PER_HOUR: i64 = 60;
const HOURS_PER_DAY: i64 = 24;
const MAX_SEARCH_YEARS: i64 = 400;
pub const MIN_TIMEZONE_OFFSET_MINUTES: i16 = -840;
pub const MAX_TIMEZONE_OFFSET_MINUTES: i16 = 840;

#[derive(Clone, Copy, Eq, PartialEq, Hash)]
struct FieldMask {
    bits: u64,
    wildcard: bool,
}

impl fmt::Debug for FieldMask {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_struct("FieldMask")
            .field("bits", &format_args!("{:#x}", self.bits))
            .field("wildcard", &self.wildcard)
            .finish()
    }
}

impl FieldMask {
    fn contains(self, value: u8) -> bool {
        value < 64 && (self.bits & (1u64 << value)) != 0
    }

    fn next_at_or_after(self, start: u8, max: u8) -> Option<u8> {
        if start > max {
            return None;
        }
        let shifted = self.bits >> start;
        if shifted == 0 {
            return None;
        }
        let candidate = start.checked_add(shifted.trailing_zeros() as u8)?;
        (candidate <= max).then_some(candidate)
    }
}

/// Lightweight, pure-Rust 5-field cron expression (`min hour dom month dow`).
///
/// Supported syntax per field: `*`, `*/step`, `n`, `n-m`, `n-m/step`, `n/step`,
/// and comma-separated lists. Day-of-week treats both `0` and `7` as Sunday.
#[derive(Clone, Eq, PartialEq, Hash, Serialize, Deserialize)]
#[serde(try_from = "String", into = "String")]
pub struct CronExpr {
    raw: String,
    minutes: FieldMask,
    hours: FieldMask,
    days_of_month: FieldMask,
    months: FieldMask,
    days_of_week: FieldMask,
}

impl fmt::Debug for CronExpr {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.debug_tuple("CronExpr").field(&self.raw).finish()
    }
}

impl fmt::Display for CronExpr {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.raw)
    }
}

impl From<CronExpr> for String {
    fn from(expr: CronExpr) -> Self {
        expr.raw
    }
}

impl TryFrom<String> for CronExpr {
    type Error = AutomationError;

    fn try_from(value: String) -> Result<Self, Self::Error> {
        value.parse()
    }
}

impl FromStr for CronExpr {
    type Err = AutomationError;

    fn from_str(input: &str) -> Result<Self, Self::Err> {
        let fields: Vec<&str> = input.split_whitespace().collect();
        if fields.len() != 5 {
            return Err(AutomationError::InvalidCron(
                "expected exactly 5 whitespace-separated fields",
            ));
        }

        let minutes = parse_field(fields[0], 0, 59, false)?;
        let hours = parse_field(fields[1], 0, 23, false)?;
        let days_of_month = parse_field(fields[2], 1, 31, false)?;
        let months = parse_field(fields[3], 1, 12, false)?;
        let days_of_week = parse_field(fields[4], 0, 7, true)?;
        let canonical = fields.join(" ");

        Ok(Self {
            raw: canonical,
            minutes,
            hours,
            days_of_month,
            months,
            days_of_week,
        })
    }
}

impl CronExpr {
    /// Returns the normalized 5-field expression string.
    pub fn as_str(&self) -> &str {
        &self.raw
    }

    /// Computes the next UTC trigger timestamp strictly after `after_ms`.
    pub fn next_after_ms(&self, after_ms: i64) -> Result<Option<i64>, AutomationError> {
        self.next_after_ms_with_offset(after_ms, 0)
    }

    /// Computes the next trigger timestamp strictly after `after_ms` using a fixed
    /// UTC offset in minutes (`-840..=840`).
    pub fn next_after_ms_with_offset(
        &self,
        after_ms: i64,
        timezone_offset_minutes: i16,
    ) -> Result<Option<i64>, AutomationError> {
        validate_timezone_offset(timezone_offset_minutes)?;
        let offset_ms = i64::from(timezone_offset_minutes)
            .checked_mul(MS_PER_MINUTE)
            .ok_or(AutomationError::TimestampOverflow)?;

        let local_after_ms = after_ms
            .checked_add(offset_ms)
            .ok_or(AutomationError::TimestampOverflow)?;
        let mut minute_cursor = local_after_ms
            .div_euclid(MS_PER_MINUTE)
            .checked_add(1)
            .ok_or(AutomationError::TimestampOverflow)?;

        let start_days = minute_cursor.div_euclid(MINUTES_PER_HOUR * HOURS_PER_DAY);
        let (start_year, _, _) = civil_from_days(start_days);
        let max_year = start_year
            .checked_add(MAX_SEARCH_YEARS)
            .ok_or(AutomationError::TimestampOverflow)?;

        let mut day = start_days;
        let mut rem_minutes = minute_cursor.rem_euclid(MINUTES_PER_HOUR * HOURS_PER_DAY);
        let mut hour = (rem_minutes / MINUTES_PER_HOUR) as u8;
        let mut minute = (rem_minutes % MINUTES_PER_HOUR) as u8;

        loop {
            let (year, month, dom) = civil_from_days(day);
            if year > max_year {
                return Ok(None);
            }

            if !self.months.contains(month) {
                let (next_year, next_month) = next_month_after(year, month)?;
                day = days_from_civil(next_year, next_month, 1);
                hour = 0;
                minute = 0;
                continue;
            }

            if !self.day_matches(day, dom) {
                day = day
                    .checked_add(1)
                    .ok_or(AutomationError::TimestampOverflow)?;
                hour = 0;
                minute = 0;
                continue;
            }

            match self.hours.next_at_or_after(hour, 23) {
                Some(matched_hour) => {
                    if matched_hour != hour {
                        hour = matched_hour;
                        minute = 0;
                    }
                }
                None => {
                    day = day
                        .checked_add(1)
                        .ok_or(AutomationError::TimestampOverflow)?;
                    hour = 0;
                    minute = 0;
                    continue;
                }
            }

            match self.minutes.next_at_or_after(minute, 59) {
                Some(matched_minute) => {
                    minute = matched_minute;
                    rem_minutes = i64::from(hour) * MINUTES_PER_HOUR + i64::from(minute);
                    minute_cursor = day
                        .checked_mul(MINUTES_PER_HOUR * HOURS_PER_DAY)
                        .and_then(|d| d.checked_add(rem_minutes))
                        .ok_or(AutomationError::TimestampOverflow)?;
                    let local_ts = minute_cursor
                        .checked_mul(MS_PER_MINUTE)
                        .ok_or(AutomationError::TimestampOverflow)?;
                    let utc_ts = local_ts
                        .checked_sub(offset_ms)
                        .ok_or(AutomationError::TimestampOverflow)?;
                    return Ok(Some(utc_ts));
                }
                None => {
                    if hour < 23 {
                        hour += 1;
                        minute = 0;
                    } else {
                        day = day
                            .checked_add(1)
                            .ok_or(AutomationError::TimestampOverflow)?;
                        hour = 0;
                        minute = 0;
                    }
                }
            }
        }
    }

    fn day_matches(&self, days_since_epoch: i64, dom: u8) -> bool {
        let dow = (days_since_epoch + 4).rem_euclid(7) as u8;
        let dom_ok = self.days_of_month.contains(dom);
        let dow_ok = self.days_of_week.contains(dow);
        match (self.days_of_month.wildcard, self.days_of_week.wildcard) {
            (true, true) => true,
            (false, true) => dom_ok,
            (true, false) => dow_ok,
            // POSIX/Vixie cron: when both DOM and DOW are restricted, either matches.
            (false, false) => dom_ok || dow_ok,
        }
    }
}

pub(crate) fn validate_timezone_offset(offset_minutes: i16) -> Result<(), AutomationError> {
    if (MIN_TIMEZONE_OFFSET_MINUTES..=MAX_TIMEZONE_OFFSET_MINUTES).contains(&offset_minutes) {
        Ok(())
    } else {
        Err(AutomationError::InvalidTrigger(
            "timezone offset must be between -840 and 840 minutes",
        ))
    }
}

fn parse_field(
    field: &str,
    min: u8,
    max: u8,
    fold_sunday_seven: bool,
) -> Result<FieldMask, AutomationError> {
    if field.is_empty() {
        return Err(AutomationError::InvalidCron("empty cron field"));
    }

    let wildcard = field == "*";
    let mut bits = 0u64;

    for part in field.split(',') {
        if part.is_empty() {
            return Err(AutomationError::InvalidCron("empty list item"));
        }

        let (range_part, step) = match part.split_once('/') {
            Some((base, step_str)) => {
                if step_str.contains('/') {
                    return Err(AutomationError::InvalidCron("multiple step separators"));
                }
                let parsed = parse_number(step_str)?;
                if parsed == 0 {
                    return Err(AutomationError::InvalidCron("cron step must be >= 1"));
                }
                (base, parsed)
            }
            None => (part, 1),
        };

        let (start, end) = if range_part == "*" {
            (min, max)
        } else if let Some((left, right)) = range_part.split_once('-') {
            if right.contains('-') {
                return Err(AutomationError::InvalidCron("invalid range syntax"));
            }
            let start = parse_bounded(left, min, max)?;
            let end = parse_bounded(right, min, max)?;
            if start > end {
                return Err(AutomationError::InvalidCron("range start exceeds end"));
            }
            (start, end)
        } else {
            let value = parse_bounded(range_part, min, max)?;
            if part.contains('/') {
                (value, max)
            } else {
                (value, value)
            }
        };

        let mut value = start;
        while value <= end {
            let normalized = if fold_sunday_seven && value == 7 {
                0
            } else {
                value
            };
            bits |= 1u64 << normalized;
            match value.checked_add(step) {
                Some(next) => value = next,
                None => break,
            }
        }
    }

    if bits == 0 {
        return Err(AutomationError::InvalidCron("field matches no values"));
    }

    Ok(FieldMask { bits, wildcard })
}

fn parse_number(raw: &str) -> Result<u8, AutomationError> {
    if raw.is_empty() || !raw.bytes().all(|b| b.is_ascii_digit()) {
        return Err(AutomationError::InvalidCron("expected ASCII digits"));
    }
    raw.parse::<u8>()
        .map_err(|_| AutomationError::InvalidCron("numeric value out of range"))
}

fn parse_bounded(raw: &str, min: u8, max: u8) -> Result<u8, AutomationError> {
    let value = parse_number(raw)?;
    if (min..=max).contains(&value) {
        Ok(value)
    } else {
        Err(AutomationError::InvalidCron("value outside field bounds"))
    }
}

fn next_month_after(year: i64, month: u8) -> Result<(i64, u8), AutomationError> {
    if month < 12 {
        Ok((year, month + 1))
    } else {
        let next_year = year
            .checked_add(1)
            .ok_or(AutomationError::TimestampOverflow)?;
        Ok((next_year, 1))
    }
}

// Howard Hinnant's proleptic Gregorian calendar conversion algorithms (public domain).
pub(crate) fn days_from_civil(year: i64, month: u8, day: u8) -> i64 {
    let y = year - i64::from(month <= 2);
    let era = if y >= 0 { y } else { y - 399 } / 400;
    let yoe = y - era * 400;
    let m = i64::from(month);
    let d = i64::from(day);
    let doy = (153 * (if m > 2 { m - 3 } else { m + 9 }) + 2) / 5 + d - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    era * 146_097 + doe - 719_468
}

pub(crate) fn civil_from_days(days_since_epoch: i64) -> (i64, u8, u8) {
    let z = days_since_epoch + 719_468;
    let era = if z >= 0 { z } else { z - 146_096 } / 146_097;
    let doe = z - era * 146_097;
    let yoe = (doe - doe / 1460 + doe / 36_524 - doe / 146_096) / 365;
    let mut y = yoe + era * 400;
    let doy = doe - (365 * yoe + yoe / 4 - yoe / 100);
    let mp = (5 * doy + 2) / 153;
    let d = doy - (153 * mp + 2) / 5 + 1;
    let m = if mp < 10 { mp + 3 } else { mp - 9 };
    if m <= 2 {
        y += 1;
    }
    (y, m as u8, d as u8)
}
